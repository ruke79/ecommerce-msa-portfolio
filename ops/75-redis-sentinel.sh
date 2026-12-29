#!/usr/bin/env bash
#
# 運用アクション ㊺ — 共用 Redis を主 1 + 複製 1 + Sentinel 3 へ(docs/119 §6)。マニフェストは k8s-overlays/redis-sentinel。
#
# 使い方:
#   ./ops/75-redis-sentinel.sh render          # マニフェストそのまま(重ねがけはファイル一つ — kustomize なし)
#   ./ops/75-redis-sentinel.sh diff            # ↔ クラスタ(ecommerce.io/infra=redis-ha)
#   ./ops/75-redis-sentinel.sh apply-manifest  # 差分を見せて尋ねる — そのラベルだけ。旧 redis には触れない
#   ./ops/75-redis-sentinel.sh status          # 段階 · 旧 redis · 二つの Redis · Sentinel が知る主 · アプリの接続数
#   ./ops/75-redis-sentinel.sh seed            # redis-ha-a-0 → 旧 redis の複製、redis-ha-s-0 → a-0 の複製(客への影響なし)
#   ./ops/75-redis-sentinel.sh cutover         # 窓でだけ: 旧 redis の書き込み停止 → a-0 が追いつく → a-0 主 · 印 → 旧 redis を a-0 の複製に
#   ./ops/75-redis-sentinel.sh rollback        # cutover 後の戻し: Sentinel 0 → 旧 redis を主に · 印を消す → 二つの Redis を旧の複製に
#   ./ops/75-redis-sentinel.sh failback        # 主が状態ノード(s-0)のとき Ampere(a-0)へ戻す — SENTINEL FAILOVER(静かな時間、§3-3)
#   KEEP=redis-ha-a-0 ./ops/75-redis-sentinel.sh resolve-split   # 分裂(両ノードが同時に落ちて上がり両方が主) — 残す側を人が決める。KEEP なしは比較だけ
#   ./ops/75-redis-sentinel.sh reattach-old    # 切り替え後に単独の主として立ち直った旧 redis を今の主の複製に(候補外し) — その古いデータは捨てる
#
# 段階(status が知らせる): なし(apply 前) → 新規(二つの Redis が空の主) → seed 済み(a-0 が旧 redis を追う) → 切り替え済み(印のある主が一つ)
#   — 分断(印のある主が二つ)なら何も変えずに止まる。
#   — old-master(切り替え後に旧 redis が単独の主): 旧 redis が再起動すると複製設定(ランタイムの値)を失い、古いデータの主として立つ。Sentinel は
#     新しいポッドを知らず警報も鳴らない(2026-12-24 実習、docs/136 §3-1)。rollback は拒む — reattach-old でつなぎ直してから。
# 切り替え印: 新しい主に書くキー `redis-ha:cutover`(値 = 切り替え時刻)。複製で広がり、Sentinel · Redis の起動スクリプトは印のある主だけを受ける
#   (切り替え前の空の主 · 旧 redis を追う a-0 を監視しないように、マニフェスト redis-ha-scripts)。
# アプリ側の切り替えはこのスクリプトはしない — cutover が最後に ConfigMap の値と ops/28 のコマンドを知らせる(B-123: 空の SENTINEL 値は禁止なので
#   その値は切り替えるコミットで入れる)。
#
# 環境変数: NS(redis) · OLD(deploy/redis) · YES=1(確認の質問を飛ばす) · SYNC_WAIT(秒、既定 30) · PAUSE_MS(書き込み停止の上限、既定 15000)
#   · SETTLE(一時的な「主が二つ」を待つ秒、既定 20)
# 🔒 パスワードは Pod 内の環境変数だけで使う(REDISCLI_AUTH) — 外に出ない。キー名 · 値は出さない(数だけ)。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ACTION="${1:-status}"
NS="${NS:-redis}"
OLD="${OLD:-deploy/redis}"
OLD_HOST="${OLD_HOST:-redis.redis.svc.cluster.local}"
A="redis-ha-a-0"
S="redis-ha-s-0"
DOMAIN="redis.svc.cluster.local"
A_HOST="$A.redis-ha.$DOMAIN"
S_HOST="$S.redis-ha.$DOMAIN"
MASTER_NAME="${MASTER_NAME:-ecommerce}"
MARK="redis-ha:cutover"
MANIFEST="${MANIFEST:-$ROOT/k8s-overlays/redis-sentinel/redis-sentinel.yaml}"
LABEL="ecommerce.io/infra=redis-ha"
SENTINELS="redis-sentinel-a-0 redis-sentinel-a-1 redis-sentinel-s-0"
SYNC_WAIT="${SYNC_WAIT:-30}"
PAUSE_MS="${PAUSE_MS:-15000}"
SETTLE="${SETTLE:-20}"
LOCK_FILE="${LOCK_FILE:-/tmp/ecommerce-ops75.lock}"

say()  { printf '>>> %s\n' "$*"; }
ok()   { printf '  ✅ %s\n' "$*"; }
warn() { printf '  ⚠️  %s\n' "$*" >&2; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

kc() { kubectl -n "$NS" "$@"; }
# Pod 内の redis-cli — パスワードはその Pod の環境変数
rc_old() { kc exec "$OLD" -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli "$@"' rc "$@"; }
rc_ha()  { local p="$1"; shift; kc exec "$p" -c redis -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli "$@"' rc "$@"; }
rc_sen() { local p="$1"; shift; kc exec "$p" -c sentinel -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli -p 26379 "$@"' rc "$@"; }
# INFO の一項目 — 答えがなければ空
# head の代わりに sed -n 1p — 入力を最後まで読む(前のコマンドが SIGPIPE で死ぬと pipefail でスクリプトが 141 で終わる)
field() { tr -d '\r' | sed -n "s/^$1://p" | sed -n 1p; }
repl_old() { rc_old INFO replication 2>/dev/null | tr -d '\r' || true; }
repl_ha()  { rc_ha "$1" INFO replication 2>/dev/null | tr -d '\r' || true; }
# 旧 redis のアプリ接続 — redis 名前空間の外から来た接続だけを数える。connected_clients は Sentinel(Pod ごとに二つ) · 複製リンク ·
# readiness 確認(127.0.0.1) · Pod 自身まで数え、アプリが全部離れても 0 にならなかった(2026-12-17 本番 — 「アプリ接続 8」がすべてこれ)。
# 数えられなければ(CLIENT LIST · Pod 一覧の失敗) '?' — 0 に見えないように。
app_clients() {
    local ips list
    ips="$(kc get pods -o jsonpath='{range .items[*]}{.status.podIP}{" "}{end}' 2>/dev/null)" || { echo '?'; return; }
    list="$(rc_old CLIENT LIST 2>/dev/null | tr -d '\r')" || { echo '?'; return; }
    [ -n "$list" ] || { echo '?'; return; }
    awk -v ips="$ips" 'BEGIN { n = split(ips, a, " "); for (i = 1; i <= n; i++) if (a[i] != "") skip[a[i]] = 1 }
        { addr = ""; flags = ""
          for (i = 1; i <= NF; i++) { if ($i ~ /^addr=/) addr = substr($i, 6); if ($i ~ /^flags=/) flags = substr($i, 7) }
          ip = addr; sub(/:[0-9]+$/, "", ip)
          if (ip == "" || ip == "127.0.0.1" || ip == "::1" || (ip in skip) || flags ~ /[SM]/) next
          c++ }
        END { print c + 0 }' <<< "$list"
}
has_mark() { [ "$(rc_ha "$1" EXISTS "$MARK" 2>/dev/null | tr -d '\r')" = "1" ]; }
pod_up()   { [ "$(kc get pod "$1" -o jsonpath='{.status.phase}' 2>/dev/null || true)" = Running ]; }

confirm() {
    [ "${YES:-}" = "1" ] && return 0
    [ -t 0 ] || die "確認の質問に答える端末がない — 変えるなら YES=1 で明示する"
    local a
    read -r -p "  $1 — 進めますか? [y/N] " a
    case "$a" in y|Y) ;; *) die "中止する" ;; esac
}
lock() {
    command -v flock >/dev/null 2>&1 || die "flock がない(util-linux)"
    exec 9>"$LOCK_FILE"
    flock -n 9 || die "別の ops/75 が動いている($LOCK_FILE)"
}

# 段階: none · fresh · seeded · cutover · old-master · split
stage() {
    pod_up "$A" && pod_up "$S" || { echo none; return; }
    local ra rs ma=0 ms=0
    ra="$(repl_ha "$A")"; rs="$(repl_ha "$S")"
    [ "$(field role <<< "$ra")" = master ] && has_mark "$A" && ma=1
    [ "$(field role <<< "$rs")" = master ] && has_mark "$S" && ms=1
    if [ "$ma" = 1 ] && [ "$ms" = 1 ]; then echo split; return; fi
    if [ "$ma" = 1 ] || [ "$ms" = 1 ]; then
        # 切り替え後の旧 redis は複製のはず — 0 レプリカ(届かない)なら見るものはない
        if [ "$(field role <<< "$(repl_old)")" = master ]; then echo old-master; return; fi
        echo cutover; return
    fi
    if [ "$(field master_host <<< "$ra")" = "$OLD_HOST" ]; then echo seeded; return; fi
    echo fresh
}
# 変更系が見る段階 — 'split' が一時的なら(切り替え直後に目覚めた旧主を Sentinel が数秒後に複製へ下げる) SETTLE 秒まで待つ。
# 🐛 2026-12-16 実習: failback 直後に rollback がその数秒を分断と見て止まり、旧 redis が複製のまま(アプリ READONLY)残った。
settled_stage() {
    local st i=0
    st="$(stage)"
    while [ "$st" = split ] && [ "$i" -lt "$SETTLE" ]; do
        sleep 1; i=$((i + 1)); st="$(stage)"
    done
    echo "$st"
}
# 今の主(切り替え後) — 印のある主
current_master() {
    if [ "$(field role <<< "$(repl_ha "$A")")" = master ] && has_mark "$A"; then echo "$A"; return; fi
    if [ "$(field role <<< "$(repl_ha "$S")")" = master ] && has_mark "$S"; then echo "$S"; return; fi
    echo ""
}

cmd_status() {
    local st r p
    st="$(stage)"
    say "段階: $st"
    case "$st" in
        none)    echo "  redis-ha の Pod がない — apply-manifest 前" ;;
        fresh)   echo "  二つの Redis が空の主として立っている — 次: seed" ;;
        seeded)  echo "  a-0 が旧 redis を追っている — キー数 · オフセットが揃ったら窓で cutover" ;;
        cutover) echo "  切り替え済み — 主: $(current_master)。アプリの接続がすべて Sentinel 経由になれば旧 redis の接続 0" ;;
        old-master) warn "切り替え後なのに旧 redis が単独の主 — 再起動で複製設定を失った(古いデータ · 昇格候補外しも解けた)。Sentinel は知らず警報もない。旧アドレスで書くツール · rollback がその古いデータを使う → ./ops/75-redis-sentinel.sh reattach-old で今の主の複製につなぐか、引退中なら kubectl -n $NS scale $OLD --replicas=0 (docs/136 §3)" ;;
        split)   warn "印付きの主が二つある — 切り替え直後の数秒なら Sentinel が旧主をすぐ下げる(もう一度 status)。${SETTLE} 秒過ぎても二つなら分裂 — どちらの書き込みを残すかは人が決める → ./ops/75-redis-sentinel.sh resolve-split(他の変更系コマンドは止まる)" ;;
    esac
    r="$(repl_old)"
    if [ -n "$r" ]; then
        printf '  %-14s 役割 %-6s 複製 %-2s オフセット %-12s キー %-8s アプリ接続 %s(全体 %s)\n' "旧 redis" "$(field role <<< "$r")" \
            "$(field connected_slaves <<< "$r")" "$(field master_repl_offset <<< "$r")" \
            "$(rc_old DBSIZE 2>/dev/null | tr -d '\r')" "$(app_clients)" "$(rc_old INFO clients 2>/dev/null | field connected_clients)"
    else
        echo "  旧 redis: 届かない"
    fi
    for p in "$A" "$S"; do
        r="$(repl_ha "$p")"
        if [ -z "$r" ]; then echo "  $p: 届かない"; continue; fi
        printf '  %-14s 役割 %-6s 追従 %-40s リンク %-4s オフセット %-12s キー %-8s 印 %s\n' "$p" "$(field role <<< "$r")" \
            "$(field master_host <<< "$r")" "$(field master_link_status <<< "$r")" "$(field master_repl_offset <<< "$r")" \
            "$(rc_ha "$p" DBSIZE 2>/dev/null | tr -d '\r')" "$(has_mark "$p" && echo あり || echo なし)"
    done
    for p in $SENTINELS; do
        if ! pod_up "$p"; then
            echo "  $p: $(kc get pod "$p" -o jsonpath='{.status.phase}' 2>/dev/null || echo なし) — 切り替え前なら Init で印を待つ"
            continue
        fi
        r="$(rc_sen "$p" SENTINEL master "$MASTER_NAME" 2>/dev/null | tr -d '\r' | paste - - | tr '\t' ':' || true)"
        printf '  %-20s 主 %-46s 複製 %s · 他の Sentinel %s\n' "$p" "$(field ip <<< "$r")" \
            "$(field num-slaves <<< "$r")" "$(field num-other-sentinels <<< "$r")"
    done
}

cmd_render() { cat "$MANIFEST"; }

cmd_diff() {
    say "k8s-overlays/redis-sentinel ↔ クラスタ — $LABEL"
    local rc=0
    kubectl diff -l "$LABEL" -f "$MANIFEST" || rc=$?
    case "$rc" in
        0) ok "差分なし" ;;
        1) warn "上の差分がある — apply-manifest でクラスタをリポジトリに合わせる"; return 1 ;;
        *) die "kubectl diff 失敗(rc=$rc)" ;;
    esac
}

cmd_apply_manifest() {
    say "k8s-overlays/redis-sentinel を適用 — $LABEL だけ(旧 redis はそのまま)"
    [ "$(settled_stage)" != split ] || die "分断 — 先に人が決める(status)"
    lock
    local rc=0
    kubectl diff -l "$LABEL" -f "$MANIFEST" || rc=$?
    case "$rc" in
        0) ok "差分なし — 適用するものはない"; return 0 ;;
        1) ;;
        *) die "kubectl diff 失敗(rc=$rc)" ;;
    esac
    warn "Redis StatefulSet のテンプレートが変わると(上の差分に redis-ha-a · -s の spec) Pod が再起動する — 切り替え後なら主の再起動で Sentinel が切り替える(数秒の書き込みエラー)。rollout restart 後の apply もその注釈を外して再起動させる"
    confirm "上の差分を適用"
    kubectl apply -l "$LABEL" -f "$MANIFEST" >/dev/null || die "apply 失敗"
    kc rollout status sts/redis-ha-a --timeout=300s >/dev/null || die "redis-ha-a のロールアウト失敗 — kubectl -n $NS describe pod $A"
    kc rollout status sts/redis-ha-s --timeout=300s >/dev/null || die "redis-ha-s のロールアウト失敗 — 状態ノード(ecommerce.io/state)があるか"
    ok "適用 — 段階 $(stage)。Sentinel は切り替え前なら Init で印を待つ"
}

cmd_seed() {
    local st
    st="$(stage)"
    case "$st" in
        seeded)  ok "すでに seed 済み — status で追いつきを見る"; return 0 ;;
        fresh)   ;;
        *)       die "段階が $st — seed は新しく立った(fresh)二つの Redis にだけ(切り替え後の seed は新しい主のデータを旧で上書きする)" ;;
    esac
    [ -n "$(repl_old)" ] || die "旧 redis に届かない"
    [ "$(field role <<< "$(repl_old)")" = master ] || die "旧 redis が主ではない — 何を追えばいいか分からない"
    confirm "$A のデータを消して旧 redis を追わせ、$S は $A を追わせる"
    lock
    rc_ha "$A" REPLICAOF "$OLD_HOST" 6379 >/dev/null
    rc_ha "$S" REPLICAOF "$A_HOST" 6379 >/dev/null
    local i=0
    until [ "$(field master_link_status <<< "$(repl_ha "$A")")" = up ]; do
        i=$((i + 1)); [ "$i" -le "$SYNC_WAIT" ] || die "$A が ${SYNC_WAIT}秒以内に旧 redis に付かなかった — masterauth(redis-auth) · ネットワークポリシーを見る"
        sleep 1
    done
    ok "seed — $A ← 旧 redis、$S ← $A。キー数が揃ったら窓で cutover(status)"
}

cmd_cutover() {
    local st oo ao i
    st="$(stage)"
    case "$st" in
        cutover) ok "すでに切り替え済み — 主 $(current_master)"; return 0 ;;
        seeded)  ;;
        *)       die "段階が $st — cutover は seed の後でだけ" ;;
    esac
    [ "$(field master_link_status <<< "$(repl_ha "$A")")" = up ] || die "$A が旧 redis とつながっていない — status"
    warn "旧 redis を複製に下げる — その後、旧アドレスで書くアプリは READONLY エラーを受ける(ConfigMap を変えて再起動するまで)"
    confirm "窓(静かな時間 · 計測 · DB 作業なし)だ — 切り替え"
    lock
    # ① 旧 redis の書き込み停止 — 止めた書き込みは ③ の後に解除され READONLY として表に出る(黙って失わない)
    rc_old CLIENT PAUSE "$PAUSE_MS" WRITE >/dev/null
    # ② a-0 が旧 redis の最後のオフセットまで追いつくまで
    i=0
    while :; do
        oo="$(field master_repl_offset <<< "$(repl_old)")"
        ao="$(field slave_repl_offset <<< "$(repl_ha "$A")")"
        [ -n "$oo" ] && [ "$oo" = "$ao" ] && break
        i=$((i + 1))
        if [ "$i" -gt 10 ]; then
            rc_old CLIENT UNPAUSE >/dev/null || true
            die "$A が追いつけなかった(旧 $oo · $A $ao) — 書き込み停止を解除した。何も変わっていない"
        fi
        sleep 1
    done
    ok "追いついた — オフセット $oo"
    # ③ a-0 を主に · 印、旧 redis を a-0 の複製に(masterauth は同じパスワード)、書き込み停止を解除
    rc_ha "$A" REPLICAOF NO ONE >/dev/null
    rc_ha "$A" SET "$MARK" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" >/dev/null
    kc exec "$OLD" -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli CONFIG SET masterauth "$REDIS_PASSWORD"' >/dev/null \
        || warn "旧 redis に masterauth を入れられなかった — 同期は失敗しても READONLY にはなる(目的は書き込みを止めること、docs/119 §6)"
    # 旧 redis は昇格候補から外す — Sentinel は a-0 の複製をすべて候補と見る(2026-12-16 実習:「複製 2」)。外さないと a-0 が
    # 死んだとき旧 redis(Ampere · 消すもの)が主になりうる。
    rc_old CONFIG SET replica-priority 0 >/dev/null
    rc_old REPLICAOF "$A_HOST" 6379 >/dev/null
    rc_old CLIENT UNPAUSE >/dev/null || true
    ok "$A 主 · 印、旧 redis → $A の複製"
    # ④ Sentinel — rollback で 0 だったらマニフェストの数に、印を見つけて立つまで
    [ "$(kc get sts redis-sentinel-a -o jsonpath='{.spec.replicas}')" = 2 ] || kc scale sts/redis-sentinel-a --replicas=2 >/dev/null
    [ "$(kc get sts redis-sentinel-s -o jsonpath='{.spec.replicas}')" = 1 ] || kc scale sts/redis-sentinel-s --replicas=1 >/dev/null
    kc rollout status sts/redis-sentinel-a --timeout=180s >/dev/null || die "Sentinel(a) が立たなかった — kubectl -n $NS logs redis-sentinel-a-0 -c find-master"
    kc rollout status sts/redis-sentinel-s --timeout=180s >/dev/null || die "Sentinel(s) が立たなかった — kubectl -n $NS logs redis-sentinel-s-0 -c find-master"
    local m
    m="$(rc_sen redis-sentinel-a-0 SENTINEL get-master-addr-by-name "$MASTER_NAME" | sed -n 1p | tr -d '\r')"
    [ "$m" = "$A_HOST" ] || die "Sentinel が知る主が $A ではない($m) — status"
    ok "Sentinel 三つが $A を監視"
    cat <<EOF

  次 — アプリを Sentinel へ(docs/119 §6 ④): k8s/10 の ConfigMap に三つの値を入れるコミット → デプロイのチェックアウトで
    SPRING_DATA_REDIS_SENTINEL_MASTER=$MASTER_NAME
    SPRING_DATA_REDIS_SENTINEL_NODES=redis-sentinel-a-0.redis-sentinel.$DOMAIN:26379,redis-sentinel-a-1.redis-sentinel.$DOMAIN:26379,redis-sentinel-s-0.redis-sentinel.$DOMAIN:26379
    SPRING_DATA_REDIS_SENTINEL_PASSWORD は Secret の SPRING_DATA_REDIS_PASSWORD と同じ値(マニフェストで参照)
    ./ops/28-deploy.sh local --config-only --restart user-service --restart cart-service --restart catalog-service \\
        --restart order-service --restart chat-service --restart notification-service --restart gateway-server
  その後 ./ops/75-redis-sentinel.sh status — 旧 redis のアプリ接続が 0 になるか。戻し: ./ops/75-redis-sentinel.sh rollback
EOF
}

cmd_rollback() {
    local st
    st="$(settled_stage)"
    [ "$st" != old-master ] || die "旧 redis が単独の主(古いデータ) — このまま戻すと切り替え後の書き込みを失う。先に ./ops/75-redis-sentinel.sh reattach-old"
    [ "$st" = cutover ] || die "段階が $st — rollback は切り替え後にだけ"
    warn "新しい主のデータを旧 redis が引き継ぐ(旧は今、新しい主の複製) — アプリの ConfigMap も戻す必要がある"
    confirm "旧 redis へ戻す"
    lock
    [ "$(field master_link_status <<< "$(repl_old)")" = up ] || warn "旧 redis が新しい主とつながっていない — 戻すと切り替え後の書き込みを失う"
    # Sentinel が戻しと争わないように先に 0
    kc scale sts/redis-sentinel-a sts/redis-sentinel-s --replicas=0 >/dev/null
    kc wait --for=delete pod -l app=redis-sentinel --timeout=120s >/dev/null || die "Sentinel が止まらなかった"
    rc_old REPLICAOF NO ONE >/dev/null
    rc_old CONFIG SET replica-priority 100 >/dev/null
    rc_old DEL "$MARK" >/dev/null
    rc_ha "$A" REPLICAOF "$OLD_HOST" 6379 >/dev/null
    rc_ha "$S" REPLICAOF "$A_HOST" 6379 >/dev/null
    ok "旧 redis が主 · 印を消した、$A ← 旧 redis、$S ← $A(seed 段階)。Sentinel 0"
    echo "  次: k8s/10 の SPRING_DATA_REDIS_SENTINEL_* を外すコミット → ./ops/28-deploy.sh local --config-only --restart …(cutover と同じ七つ)"
}

cmd_failback() {
    local m i
    # 旧 redis に触れないので old-master でもよい
    case "$(settled_stage)" in cutover|old-master) ;; *) die "切り替え後だけ(段階 $(stage))" ;; esac
    m="$(current_master)"
    [ "$m" = "$S" ] || { ok "主はすでに $m — 戻すものはない"; return 0; }
    # 切り替え直後なら a-0 はまだ再同期中 — SETTLE 秒まで待つ
    i=0
    until [ "$(field master_link_status <<< "$(repl_ha "$A")")" = up ]; do
        i=$((i + 1)); [ "$i" -le "$SETTLE" ] || die "$A が今の主を追っていない — 戻すとデータがない"
        sleep 1
    done
    confirm "静かな時間だ — 主を $S → $A へ(数秒の書き込みエラー)"
    lock
    rc_sen redis-sentinel-a-0 SENTINEL FAILOVER "$MASTER_NAME" >/dev/null
    i=0
    # 終わり = a-0 が主 · s-0 が a-0 を追う(リンク up) — 昇格だけを見て終えると s-0 がまだ主の数秒が残る
    until [ "$(current_master)" = "$A" ] && [ "$(field role <<< "$(repl_ha "$S")")" = slave ] \
            && [ "$(field master_link_status <<< "$(repl_ha "$S")")" = up ]; do
        i=$((i + 1)); [ "$i" -le "$SYNC_WAIT" ] || die "${SYNC_WAIT}秒以内に $A 主 · $S 複製にならなかった — status · Sentinel のログ"
        sleep 1
    done
    ok "戻した — 主 $A · $S はその複製"
}

# 切り替え後に単独の主として立ち直った旧 redis を今の主の複製に — cutover ③ と同じ三行(masterauth · 候補外し · REPLICAOF)。
# 旧 redis の古いデータは捨てる(全同期で今の主のデータを受ける)。2026-12-24 の実習で手でやったことをコマンドに。
cmd_reattach_old() {
    local st m mh i
    st="$(settled_stage)"
    case "$st" in
        old-master) ;;
        cutover) ok "旧 redis はすでに複製(または 0 レプリカ) — やることはない"; return 0 ;;
        *) die "段階が $st — reattach-old は切り替え後だけ" ;;
    esac
    m="$(current_master)"
    [ -n "$m" ] || die "今の主が分からない — status"
    mh="$m.redis-ha.$DOMAIN"
    warn "旧 redis のデータ(再起動直前の写し)を捨てて $m のデータを受ける — 旧アドレスでその間に書いたものがあれば消える"
    confirm "旧 redis → $m の複製"
    lock
    kc exec "$OLD" -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli CONFIG SET masterauth "$REDIS_PASSWORD"' >/dev/null \
        || die "旧 redis に masterauth を入れられなかった — 何も変えていない"
    rc_old CONFIG SET replica-priority 0 >/dev/null
    rc_old REPLICAOF "$mh" 6379 >/dev/null
    i=0
    until [ "$(field master_link_status <<< "$(repl_old)")" = up ]; do
        i=$((i + 1)); [ "$i" -le "$SYNC_WAIT" ] || die "${SYNC_WAIT} 秒以内に旧 redis が $m につながらなかった — status · 旧 redis のログ(masterauth · ネットワークポリシー)"
        sleep 1
    done
    ok "旧 redis → $m の複製(候補外し) — 段階 $(stage)"
}

# 分裂の解消 — クラスターが丸ごと落ちて上がると(名前解決 · Sentinel がまだない)二つの Redis が互いを見つけられず、両方が印付きの主で起動しうる。
# 2026-12-29 の実習で二つの形を見た: ① Sentinel 三つが Init で止まる — アプリが起動しない ② Sentinel が先に起動した一方だけを見て主にする — アプリは動くが
# もう一方は Sentinel の知らない主として残り、複製が 0 になる(自然には一つに戻らない)。①は残す側を人が決め、②はアプリが使う側だけを残せる。
# 残さない側のデータは捨てる。
cmd_resolve_split() {
    local p lose i was m known=""
    [ "$(settled_stage)" = split ] || die "分裂ではない(段階 $(stage)) — することはない"
    for p in $SENTINELS; do
        m="$(rc_sen "$p" SENTINEL get-master-addr-by-name "$MASTER_NAME" 2>/dev/null | tr -d '\r' | sed -n 1p || true)"
        m="${m%%.*}"
        [ -n "$m" ] || continue
        [ -z "$known" ] || [ "$known" = "$m" ] || die "Sentinel ごとに知っている主が違う($known · $m) — status で見守る"
        known="$m"
    done
    say "比較 — 再起動の直前に複製を従えていた側が本当の主"
    for p in "$A" "$S"; do
        was="$(kc logs "$p" -c redis --previous --tail=400 2>/dev/null | grep -Ec 'replica redis-ha-|Synchronization with replica' || true)"
        printf '  %-14s キー %-8s 最後の保存 %-12s 再起動前のログの複製記録 %s 行\n' "$p" "$(rc_ha "$p" DBSIZE 2>/dev/null | tr -d '\r')" \
            "$(rc_ha "$p" LASTSAVE 2>/dev/null | tr -d '\r')" "${was:-0}"
    done
    if [ -n "$known" ]; then
        echo "  Sentinel とアプリは既に $known を使っている — 残せるのは $known だけ"
        [ -z "${KEEP:-}" ] || [ "$KEEP" = "$known" ] || die "KEEP=$KEEP だと、アプリが今使う $known のデータを捨てることになる — KEEP=$known"
    fi
    case "${KEEP:-}" in
        "$A") lose="$S" ;;
        "$S") lose="$A" ;;
        "") echo "  何も変えていない — 残す側を決めて: KEEP=${known:-$A または $S} ./ops/75-redis-sentinel.sh resolve-split"; return 0 ;;
        *) die "KEEP は $A または $S" ;;
    esac
    warn "$lose のデータを捨てて $KEEP に従わせる"
    confirm "$KEEP を主に"
    lock
    rc_ha "$lose" REPLICAOF "$KEEP.redis-ha.$DOMAIN" 6379 >/dev/null
    i=0
    until [ "$(field master_link_status <<< "$(repl_ha "$lose")")" = up ]; do
        i=$((i + 1)); [ "$i" -le "$SYNC_WAIT" ] || die "${SYNC_WAIT} 秒以内に $lose が $KEEP につながらなかった — status"
        sleep 1
    done
    kc rollout status sts/redis-sentinel-a --timeout=120s >/dev/null || die "Sentinel(a) が立たなかった — kubectl -n $NS logs redis-sentinel-a-0 -c find-master"
    kc rollout status sts/redis-sentinel-s --timeout=120s >/dev/null || die "Sentinel(s) が立たなかった — kubectl -n $NS logs redis-sentinel-s-0 -c find-master"
    ok "主 $KEEP · $lose はその複製 · Sentinel 三つ — アプリは自分でつなぎ直す(実習で約 1 分 40 秒)。旧 redis があれば status で reattach-old を見る"
}

case "$ACTION" in
    status)          cmd_status ;;
    render)          cmd_render ;;
    diff)            cmd_diff ;;
    apply-manifest)  cmd_apply_manifest ;;
    seed)            cmd_seed ;;
    cutover)         cmd_cutover ;;
    rollback)        cmd_rollback ;;
    failback)        cmd_failback ;;
    reattach-old)    cmd_reattach_old ;;
    resolve-split)   cmd_resolve_split ;;
    help|-h|--help)  sed -n '2,30p' "$0" ;;
    *) die "不明な動作: $ACTION (status · render · diff · apply-manifest · seed · cutover · rollback · failback · reattach-old · resolve-split)" ;;
esac
