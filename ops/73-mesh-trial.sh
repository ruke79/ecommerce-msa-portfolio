#!/usr/bin/env bash
# 運用アクション 73 — サービスメッシュ(Linkerd) 実習比較(docs/113 P1 · P2): 実習クラスタにだけ載せて, 測って, 取り外す
#
# なぜ: 本番にはメッシュがない — mTLS · 身元 · 再試行 · ポリシーをアプリと Kubernetes で作ってある. サイドカーのコスト(遅延 · CPU · メモリ)と
#     アプリ TLS のまま載せたときの問題を実習で先に測る. アプリ TLS をメッシュに渡す P3 は P2 の結果を見てから(2026-12-06 ユーザー決定).
#
#   ./ops/73-mesh-trial.sh check              # 実習か · linkerd CLI 版 = LINKERD_VERSION · linkerd check --pre (書き込まない)
#   ./ops/73-mesh-trial.sh install            # 制御プレーン(CRD → 本体) → linkerd check → 印 ConfigMap mesh-trial
#   ./ops/73-mesh-trial.sh inject             # 実習ポリシー(ops/mesh) → 名前空間注入 · 飛ばすポート → 全 Deployment 再起動 · 待機
#   ./ops/73-mesh-trial.sh verify             # プロキシ付きポッド数 · linkerd check --proxy · 次に回す点検(ops/06 · 37 · 35)
#   ./ops/73-mesh-trial.sh snapshot <名前>    # kubectl top でアプリ · プロキシ · 制御プレーンの CPU · メモリ合計 → $OUT_DIR/<名前>.tsv (P0 · P2 表)
#   ./ops/73-mesh-trial.sh uninject           # 注入 · 飛ばすポートの注釈を外して再起動 → 実習ポリシー削除
#   ./ops/73-mesh-trial.sh uninstall          # プロキシが残っていれば拒否 → 制御プレーン削除 → 印削除
#
# 守ること
#   · 本番なら拒否 — このクラスタの APP_PUBLIC_URL(ecommerce-config)が本番アドレスか空なら止まる(ops/53 と同じ判定)
#   · 版固定 — LINKERD_VERSION(例: edge-25.x.y)が空か CLI 版と違えば拒否. 版 · ライセンスは docs/113 §2 に記す
#   · クラスタ内 TCP インフラ · サーバーが先に話すポートはプロキシを飛ばす(SKIP_OUTBOUND — PostgreSQL · Redis · Kafka · Mongo · ES ·
#     メール · ノード収集器). アプリのサービス間 HTTPS はそのまま — プロキシは TLS を開けない TCP として扱う(docs/113 §3-1)
#   · inject は install の印があるときだけ, uninstall はプロキシが 0 のときだけ
#
# 環境変数: APP_NS=ecommerce · KUBECTL=kubectl · LINKERD=linkerd · LINKERD_VERSION · OUT_DIR=~/loadtest/mesh · ROLLOUT_TIMEOUT=600s
#            SKIP_OUTBOUND(既定は下の値)
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
ACTION="${1:-}"
APP_NS="${APP_NS:-ecommerce}"
KUBECTL="${KUBECTL:-kubectl}"
LINKERD="${LINKERD:-linkerd}"
OUT_DIR="${OUT_DIR:-$HOME/loadtest/mesh}"
ROLLOUT_TIMEOUT="${ROLLOUT_TIMEOUT:-600s}"
POLICY="$REPO/ops/mesh/linkerd-lab-policy.yaml"
# 5432 PostgreSQL · 6379 Redis · 9092 · 9093 Kafka · 27017 Mongo · 9200 ES · 25 · 465 · 587 メール(サーバーが先に話す) · 4317 · 4318 OTel
SKIP_OUTBOUND="${SKIP_OUTBOUND:-5432,6379,9092,9093,27017,9200,25,465,587,4317,4318}"
MARKER=mesh-trial

die()  { printf '⛔ %s\n' "$*" >&2; exit 1; }
ok()   { printf '  ✅ %s\n' "$*"; }
step() { printf '\n>>> %s\n' "$*"; }
usage() { sed -n '9,15p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }

k() { "$KUBECTL" "$@"; }

# 実習クラスタか — 本番アドレスなら拒否(ops/53 lab_cluster_or_die と同じ判定)
lab_cluster_or_die() {
    command -v "$KUBECTL" >/dev/null 2>&1 || die "kubectl が必要だ"
    local url
    url="$(k -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
        || die "ecommerce-config を読めなかった — kubectl のコンテキストが実習クラスタか"
    case "$url" in
        *ysyproject.com*) die "本番クラスタだ(APP_PUBLIC_URL=$url) — メッシュ実験は実習でのみ(docs/113)" ;;
        "") die "APP_PUBLIC_URL が空だ — 実習クラスタか確認できない" ;;
    esac
    ok "実習クラスタ(APP_PUBLIC_URL=$url)"
}

# linkerd CLI 版 = LINKERD_VERSION
version_or_die() {
    command -v "$LINKERD" >/dev/null 2>&1 || die "linkerd CLI が必要だ(版を固定してインストール — docs/113 §2)"
    [ -n "${LINKERD_VERSION:-}" ] || die "LINKERD_VERSION が空だ — 使う版を決めて書く(例: LINKERD_VERSION=edge-25.x.y)"
    local v
    v="$("$LINKERD" version --client --short 2>/dev/null | tr -d '[:space:]')"
    [ "$v" = "$LINKERD_VERSION" ] || die "linkerd CLI 版 '$v' ≠ LINKERD_VERSION '$LINKERD_VERSION'"
    ok "linkerd CLI $v"
}

marker_or_die() {
    k -n "$APP_NS" get configmap "$MARKER" >/dev/null 2>&1 || die "印 ConfigMap $MARKER がない — 先に install"
}

deployments() { k -n "$APP_NS" get deploy -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}'; }

restart_all() {
    local d
    for d in $(deployments); do k -n "$APP_NS" rollout restart "deploy/$d" >/dev/null; done
    for d in $(deployments); do
        k -n "$APP_NS" rollout status "deploy/$d" --timeout="$ROLLOUT_TIMEOUT" >/dev/null \
            || die "deploy/$d が $ROLLOUT_TIMEOUT 内に準備できなかった — kubectl -n $APP_NS describe deploy/$d · 戻すには uninject"
        ok "deploy/$d"
    done
}

# ポッドごとに「linkerd-proxy があれば 1」 — プロキシ付きポッド数
proxied_pods() {
    k -n "$APP_NS" get pods -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.spec.containers[*].name}{"\n"}{end}' \
        | awk '{ n++; for (i = 2; i <= NF; i++) if ($i == "linkerd-proxy") { p++; break } } END { printf "%d %d\n", p + 0, n + 0 }'
}

# kubectl top --containers の出力(ポッド · コンテナ · CPU · メモリ) → 「種類 CPU(m) メモリ(Mi)」の合計
sum_top() {
    awk '
      function cpu(v) { if (v ~ /m$/) return v + 0; return v * 1000 }
      function mem(v) { if (v ~ /Gi$/) return v * 1024; if (v ~ /Ki$/) return v / 1024; return v + 0 }
      NF >= 4 { kind = ($2 == "linkerd-proxy") ? "proxy" : "app"; c[kind] += cpu($3); m[kind] += mem($4) }
      END { printf "app\t%d\t%d\nproxy\t%d\t%d\n", c["app"], m["app"], c["proxy"], m["proxy"] }'
}

case "$ACTION" in
    check)
        lab_cluster_or_die; version_or_die
        step "linkerd check --pre"
        "$LINKERD" check --pre || die "linkerd check --pre 失敗 — 上の項目から"
        ;;
    install)
        lab_cluster_or_die; version_or_die
        step "制御プレーンのインストール — CRD → 本体"
        "$LINKERD" install --crds | k apply -f -
        "$LINKERD" install | k apply -f -
        "$LINKERD" check || die "linkerd check 失敗"
        k -n "$APP_NS" create configmap "$MARKER" \
            --from-literal=version="$LINKERD_VERSION" --from-literal=since="$(date -u +%FT%TZ)" \
            --dry-run=client -o yaml | k apply -f - >/dev/null
        ok "印 ConfigMap $MARKER($LINKERD_VERSION)"
        ;;
    inject)
        lab_cluster_or_die; marker_or_die
        step "実習ポリシー(プロキシ入口 4143 · 制御プレーン) — $POLICY"
        k apply -f "$POLICY"
        step "名前空間注入 · 飛ばす外向きポート($SKIP_OUTBOUND)"
        k annotate namespace "$APP_NS" --overwrite linkerd.io/inject=enabled \
            "config.linkerd.io/skip-outbound-ports=$SKIP_OUTBOUND"
        step "全 Deployment 再起動 — プロキシが付く"
        restart_all
        read -r p n <<<"$(proxied_pods)"
        echo "  プロキシ付きポッド $p / $n"
        ;;
    verify)
        lab_cluster_or_die
        read -r p n <<<"$(proxied_pods)"
        echo "  プロキシ付きポッド $p / $n"
        [ "$p" = "$n" ] || echo "  ⚠️ プロキシのないポッドがある — 再起動前に起動したポッド · 注入除外の注釈"
        "$LINKERD" check --proxy -n "$APP_NS" || die "linkerd check --proxy 失敗"
        cat <<EOF

次(メッシュなしのときと同じ結果であるべき — docs/113 §4 P1):
  ./ops/06-smoke-test.sh                  # スモーク
  ./ops/37-check-mtls.sh                  # サービス間の身元 · mTLS(アプリ TLS のまま — 判定が同じであるべき)
  ./ops/35-network-policy.sh egress-apply # 外向き接続を叩く(許可 · 遮断がそのままか)
EOF
        ;;
    snapshot)
        lab_cluster_or_die
        label="${2:-}"; [[ "$label" =~ ^[A-Za-z0-9._-]+$ ]] || die "snapshot <名前> — 英数字 · . _ - のみ(例: p0-idle · p2-browse)"
        mkdir -p "$OUT_DIR"
        out="$OUT_DIR/$label.tsv"
        {
            printf 'kind\tcpu_m\tmem_mi\n'
            k top pods -n "$APP_NS" --containers --no-headers | sum_top
            k top pods -n linkerd --containers --no-headers 2>/dev/null | sum_top | awk -F'\t' '$1 == "app" { printf "control-plane\t%s\t%s\n", $2, $3 }'
        } > "$out"
        column -t -s "$(printf '\t')" "$out" 2>/dev/null || cat "$out"
        ok "$out"
        ;;
    uninject)
        lab_cluster_or_die
        step "注入の注釈を外す → 再起動"
        k annotate namespace "$APP_NS" linkerd.io/inject- config.linkerd.io/skip-outbound-ports- >/dev/null || true
        restart_all
        step "実習ポリシー削除"
        k delete -f "$POLICY" --ignore-not-found
        read -r p n <<<"$(proxied_pods)"
        echo "  プロキシ付きポッド $p / $n"
        ;;
    uninstall)
        lab_cluster_or_die
        read -r p n <<<"$(proxied_pods)"
        [ "$p" = 0 ] || die "プロキシ付きポッドが $p 個残っている — 先に uninject"
        "$LINKERD" uninstall | k delete -f - --ignore-not-found
        k -n "$APP_NS" delete configmap "$MARKER" --ignore-not-found
        ok "制御プレーン · 印 削除"
        ;;
    *) usage ;;
esac
