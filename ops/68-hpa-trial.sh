#!/usr/bin/env bash
# 運用アクション 68 — HPA 実験: アプリノード(ops/45 --role app)を点けている間だけ全サービスの HPA(k8s/70)を点け、終わったら戻す(docs/107)
#
# なぜ: 本番 Ampere(4 OCPU)は CPU requests がほぼ満杯で、ノード一台では HPA 最小 2 が Pending になる(+約 2.5 CPU)。データノードは
#     スタンバイ専用(テイント ecommerce.io/data)だ。そこで同じ VCN にアプリノード(A1 4 OCPU / 24GB)を付け、**実験する時だけ点ける** —
#     OCI は停止した VM の OCPU · メモリを課金しない(ブートボリュームは課金 — Always Free 200GB 以内なら 0)。
#     点けて消す順番を飛ばすとサイトが切れる: そのまま停止するとそのノードの Pod が 5 分間 NotReady で残り(その間そちらへの要求は失敗)、
#     HPA を残したまま消すと最小 2 が Pending で溜まる。このスクリプトがその順番を守る。
#
# ── 使い方(本番ノードで) ──────────────────────────────────────────────────────
#
# アプリノード Ready · テイントなし · 指標(kubectl top) · CPU の空き推定 — 変更しない
# (OCI でアプリノードを Start した後) uncordon → 点検 → 印(ConfigMap hpa-trial) → k8s/70 適用 → 最小数を待つ
# 印 · HPA · ノードごとの Pod 数
# cordon → HPA 削除 → アプリノードの Pod からオーバーレイの数へ減らす → 残った Pod を再配置 → drain → PDB · 印の削除
#                                   # → その後 OCI コンソールでアプリノードを Stop
#
#   環境変数: NS=ecommerce · MANIFEST=k8s/70-autoscaling.yaml · OVERLAY=k8s-overlays/local(down が戻す replicas を読む) ·
#             APP_ROLE=app(ノードラベル ecommerce.io/role の値) · UP_TIMEOUT=900 · DRAIN_TIMEOUT=600s · YES=1(尋ねない) ·
#             FORCE=1(印なしで down — prod オーバーレイのように HPA が本来あるクラスターでは使わない)
#
# 実験中のデプロイ: ops/28 そのまま — 印を見て k8s/70 を合わせ、HPA 対象の replicas を今の値に固定する(HPA と競り合わないように)。
#
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
NS="${NS:-ecommerce}"
MANIFEST="${MANIFEST:-$HERE/../k8s/70-autoscaling.yaml}"
OVERLAY="${OVERLAY:-$HERE/../k8s-overlays/local}"
ROLE_LABEL="ecommerce.io/role"          # ops/45 と同じキー(ガード MultiNodeManifestTest)
APP_ROLE="${APP_ROLE:-app}"
MARKER_CM="hpa-trial"                      # ops/28 の hpa_trial_on と同じ名前(試験 HpaTrialScriptTest)
UP_TIMEOUT="${UP_TIMEOUT:-900}"
DRAIN_TIMEOUT="${DRAIN_TIMEOUT:-600s}"
# アプリノードの Pod を先に消させる値 — ReplicaSet は減らすときこの値の低い Pod から消す(pod-deletion-cost、k8s 1.22+)
DELETION_COST="${DELETION_COST:--1000}"

die()  { echo "ERROR: $1" >&2; exit 1; }
say()  { echo ">>> $*"; }
ok()   { echo "  ✓ $*"; }
warn() { echo "  ⚠️  $*" >&2; }
skip() { echo "  · $*"; }

kc() { kubectl -n "$NS" "$@"; }

lock() {
    command -v flock >/dev/null 2>&1 || return 0
    exec 9>"${LOCK_FILE:-/tmp/ecommerce-hpa-trial.lock}"
    flock -n 9 || die "別の ops/68 が動いている"
}

confirm() {
    [ "${YES:-0}" = 1 ] && return 0
    local a
    read -r -p "  $1 — 続けますか? [y/N] " a
    [ "$a" = y ] || [ "$a" = Y ] || die "止めた"
}

# CPU 量 → ミリコア。250m → 250 · 1 → 1000 · 0.5 → 500 · 空の値 → 0
cpu_m() {
    awk -v v="$1" 'BEGIN {
        if (v == "") { print 0; exit }
        if (v ~ /m$/) { sub(/m$/, "", v); printf "%d\n", v; exit }
        printf "%d\n", v * 1000 }'
}

# k8s/70 の HPA —「Deployment 名 最小 最大」の行。scaleTargetRef は 1 行のフロー形式({ …, name: X })だ(ガード AutoscalingManifestTest)。
manifest_hpas() {
    awk '
        /^---/ { if (hpa && name != "") print name, min, max; hpa = 0; name = ""; min = ""; max = "" }
        /^kind: HorizontalPodAutoscaler/ { hpa = 1 }
        hpa && /scaleTargetRef:/ { s = $0; sub(/.*name: */, "", s); sub(/[ }].*/, "", s); name = s }
        hpa && /^  minReplicas:/ { min = $2 }
        hpa && /^  maxReplicas:/ { max = $2 }
        END { if (hpa && name != "") print name, min, max }
    ' "$MANIFEST"
}

# レンダーしたオーバーレイの Deployment の replicas —「名前 数」の行。標準入力で受け取る(kubectl kustomize の出力)。
# replicas のない Deployment(prod オーバーレイの形)は 1 と見なす(既定値)。
overlay_replicas() {
    awk '
        function flush() { if (kind == "Deployment" && name != "") print name, (rep == "" ? 1 : rep) }
        /^---/ { flush(); kind = ""; name = ""; rep = ""; inmeta = 0; next }
        /^kind: / { kind = $2 }
        /^metadata:/ { inmeta = 1; next }
        /^[a-z]/ { inmeta = 0 }
        inmeta && /^  name: / && name == "" { name = $2 }
        /^  replicas: / { rep = $2 }
        END { flush() }
    '
}

app_nodes() {
    kubectl get nodes -l "$ROLE_LABEL=$APP_ROLE" -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' 2>/dev/null | sed '/^$/d'
}

node_ready()   { [ "$(kubectl get node "$1" -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null)" = "True" ]; }
node_cordoned() { [ "$(kubectl get node "$1" -o jsonpath='{.spec.unschedulable}' 2>/dev/null)" = "true" ]; }
# cordon が付ける unschedulable テイント以外の NoSchedule · NoExecute テイント — あればアプリ Pod が載れない
node_taints() {
    kubectl get node "$1" -o jsonpath='{range .spec.taints[*]}{.key}{"="}{.effect}{"\n"}{end}' 2>/dev/null \
        | grep -v '^node.kubernetes.io/unschedulable=' | grep -E '=(NoSchedule|NoExecute)$' || true
}

# ノードに載った Pod の CPU requests 合計(ミリコア) — 終わった Pod は除く
node_requested_m() {
    local total=0 v
    for v in $(kubectl get pods -A --field-selector "spec.nodeName=$1,status.phase!=Succeeded,status.phase!=Failed" \
            -o jsonpath='{range .items[*]}{range .spec.containers[*]}{.resources.requests.cpu}{" "}{end}{end}' 2>/dev/null); do
        total=$(( total + $(cpu_m "$v") ))
    done
    echo "$total"
}

marker_exists() { kc get configmap "$MARKER_CM" >/dev/null 2>&1; }

# ---------------------------------------------------------------- check

check() {
    command -v kubectl >/dev/null || die "kubectl が必要だ"
    [ -f "$MANIFEST" ] || die "マニフェストがない: $MANIFEST"
    say "アプリノード(ラベル $ROLE_LABEL=$APP_ROLE)"
    local nodes n bad=0
    nodes="$(app_nodes)"
    [ -n "$nodes" ] || die "アプリノードがない — 先に参加させる: ops/45 join-file --role app → ノードでインストール → ops/45 prepare <ノード> --role app (docs/107 §2)"
    for n in $nodes; do
        if ! node_ready "$n"; then
            warn "$n が Ready ではない — OCI コンソールで Start したか、k3s-agent が起動したか(ノードで systemctl status k3s-agent)"
            bad=1; continue
        fi
        if [ -n "$(node_taints "$n")" ]; then
            warn "$n にテイントがある — アプリ Pod が載れない: $(node_taints "$n" | tr '\n' ' ')"
            bad=1; continue
        fi
        if node_cordoned "$n"; then
            skip "$n Ready · cordon 済み(up が解除する)"
        else
            ok "$n Ready · テイントなし"
        fi
        # HPA は metrics-server がそのノードの kubelet(10250)から読む — 届かなければそのノードの Pod は <unknown>(自宅ノードがそうだった)
        if kubectl top node "$n" --no-headers 2>/dev/null | grep -qv '<unknown>'; then
            ok "$n 指標あり(kubectl top)"
        else
            warn "$n の指標がない — サーバーからそのノードの 10250/tcp に届くか(セキュリティリスト) · 参加して 1 分以内なら少し後で再度"
            bad=1
        fi
    done
    [ "$bad" = 0 ] || die "アプリノード点検失敗 — 上の ⚠️ を直してから再度"

    # CPU の空き推定 — 最小数まで増やすのに追加で要る requests vs テイントのないノードの残り requests
    say "CPU の空き(requests 基準 — スケジューラが見る値)"
    local need=0 name min max cur per free=0 alloc used
    while read -r name min max; do
        [ -n "$name" ] || continue
        cur=$(kc get deploy "$name" -o jsonpath='{.spec.replicas}' 2>/dev/null || echo 0)
        [[ "$cur" =~ ^[0-9]+$ ]] || cur=0
        per=0
        for v in $(kc get deploy "$name" -o jsonpath='{range .spec.template.spec.containers[*]}{.resources.requests.cpu}{" "}{end}' 2>/dev/null); do
            per=$(( per + $(cpu_m "$v") ))
        done
        [ "$min" -gt "$cur" ] && need=$(( need + (min - cur) * per ))
    done <<EOF
$(manifest_hpas)
EOF
    for n in $(kubectl get nodes -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}'); do
        [ -z "$(node_taints "$n")" ] || continue
        node_ready "$n" || continue
        alloc=$(cpu_m "$(kubectl get node "$n" -o jsonpath='{.status.allocatable.cpu}')")
        used=$(node_requested_m "$n")
        printf '    %-34s 割り当て可能 %5sm · 要求 %5sm · 残り %5sm\n' "$n" "$alloc" "$used" "$(( alloc - used ))"
        free=$(( free + alloc - used ))
    done
    printf '    最小数までさらに必要: %sm · 残りの合計: %sm\n' "$need" "$free"
    if [ "$need" -gt "$free" ]; then
        warn "空きが足りない — 一部の Pod は Pending になる(最大数まではさらに足りない)。アプリノードを大きくするか k8s/70 の対象を減らす"
    else
        ok "最小数は入る(最大数まで増えると一部 Pending になりうる — それも観察対象)"
    fi
}

# ---------------------------------------------------------------- up

up() {
    lock
    local n
    for n in $(app_nodes); do
        if node_cordoned "$n"; then kubectl uncordon "$n" >/dev/null && ok "$n uncordon"; fi
    done
    check
    confirm "全サービスの HPA(k8s/70)を有効にする — 最小 2 に増えて新しい Pod はアプリノードへ行く"
    kc create configmap "$MARKER_CM" --from-literal=started="$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
        --dry-run=client -o yaml | kubectl apply -f - >/dev/null
    ok "目印 ConfigMap $MARKER_CM — これで ops/28 は HPA を合わせて replicas を固定する"
    kubectl apply -f "$MANIFEST" >/dev/null
    ok "HPA · PDB 適用($(manifest_hpas | wc -l | tr -d ' ')個の対象)"

    say "最小数まで起動するのを待つ(最大 ${UP_TIMEOUT}秒)"
    local deadline=$(( $(date +%s) + UP_TIMEOUT )) waiting name min max ready
    while :; do
        waiting=""
        while read -r name min max; do
            [ -n "$name" ] || continue
            ready=$(kc get deploy "$name" -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true)
            [ "${ready:-0}" -ge "$min" ] || waiting="$waiting $name(${ready:-0}/$min)"
        done <<EOF
$(manifest_hpas)
EOF
        [ -n "$waiting" ] || break
        if [ "$(date +%s)" -ge "$deadline" ]; then
            warn "時間内にすべて起動しなかった:$waiting"
            kc get pods --field-selector=status.phase=Pending -o wide 2>/dev/null || true
            warn "Pending なら空きが足りない(check の CPU 表) — 戻すには ./ops/68-hpa-trial.sh down"
            break
        fi
        sleep 10
    done
    [ -n "$waiting" ] || ok "すべて最小数以上 Ready"
    status
    echo
    echo "  次: 測定(docs/107 §4) → 終わったら ./ops/68-hpa-trial.sh down → OCI コンソールでアプリノードを Stop"
}

# ---------------------------------------------------------------- status

status() {
    say "目印"
    if marker_exists; then
        ok "HPA 実験中 — 開始 $(kc get configmap "$MARKER_CM" -o jsonpath='{.data.started}' 2>/dev/null)"
    else
        skip "実験の目印なし"
    fi
    say "HPA"
    kc get hpa 2>/dev/null || true
    say "ノードごとのアプリ Pod 数(名前空間 $NS)"
    kc get pods -o jsonpath='{range .items[*]}{.spec.nodeName}{"\n"}{end}' 2>/dev/null | sed 's/^$/(未割り当て)/' | sort | uniq -c || true
}

# ---------------------------------------------------------------- down

# アプリノードに残った Deployment の Pod —「ネームスペース Deployment」の行(DaemonSet · 単独 Pod は drain が扱う)。
# 削除中の Pod(deletionTimestamp — ③ の縮小が消したばかりのもの、終了猶予の間 phase は Running)は除く。
# 🐛 2026-11-30 本番 2 回目の down: ③ がアプリノードの Pod 9 個を消した直後で、その 9 個がまだ一覧にあり ④ が Ampere の Deployment 9 個を
#    理由なくローリング再起動した(切断はなかったが JVM 9 個の起動 · キャッシュのウォームアップをやり直し)。
app_node_deployments() {
    local n ns kind owner deleting
    for n in "$@"; do
        kubectl get pods -A --field-selector "spec.nodeName=$n,status.phase!=Succeeded,status.phase!=Failed" \
            -o jsonpath='{range .items[*]}{.metadata.namespace}{" "}{.metadata.ownerReferences[0].kind}{" "}{.metadata.ownerReferences[0].name}{" "}{.metadata.deletionTimestamp}{"\n"}{end}' 2>/dev/null \
            | while read -r ns kind owner deleting; do
                [ "$kind" = "ReplicaSet" ] || continue
                [ -z "$deleting" ] || continue
                echo "$ns ${owner%-*}"         # ReplicaSet 名 = <Deployment>-<ハッシュ>
            done
    done | sort -u
}

down() {
    lock
    if ! marker_exists; then
        [ "${FORCE:-0}" = 1 ] || die "実験の目印(ConfigMap $MARKER_CM)がない — ops/68 up で始めた実験ではない。prod オーバーレイのように HPA が元からあるクラスターならやらない(それでもやるなら FORCE=1)"
        warn "目印なしで FORCE=1 — 続行"
    fi
    local nodes n desired name min max cur want
    nodes="$(app_nodes)"
    # 戻す replicas — オーバーレイが決めた値(local はほとんど 1 · frontend 2)。読めなければ止まる(当て推量で減らさない)。
    desired="$(kubectl kustomize "$OVERLAY" 2>/dev/null | overlay_replicas)" || true
    [ -n "$desired" ] || die "オーバーレイをレンダリングできなかった: $OVERLAY (OVERLAY= で指定 — 本番は k8s-overlays/local)"
    confirm "HPA を止めてアプリノード($(echo $nodes))を空ける — その後 OCI コンソールで Stop"

    # ① 新しい Pod がアプリノードへ行かないように — 以後の再配置は Ampere へ行く
    for n in $nodes; do kubectl cordon "$n" >/dev/null && ok "$n cordon"; done
    # ② HPA だけ消す(PDB は drain の間守る — 最後に消す)
    while read -r name min max; do
        [ -n "$name" ] || continue
        kc delete hpa "$name" --ignore-not-found >/dev/null
    done <<EOF
$(manifest_hpas)
EOF
    ok "HPA 削除"
    # ③ アプリノードの Pod を先に消すよう印を付け → オーバーレイの数へ減らす — 増えた Pod はたいていアプリノードにある
    for n in $nodes; do
        kc get pods --field-selector "spec.nodeName=$n" -o name 2>/dev/null | while read -r p; do
            kc annotate "$p" "controller.kubernetes.io/pod-deletion-cost=$DELETION_COST" --overwrite >/dev/null 2>&1 || true
        done
    done
    while read -r name min max; do
        [ -n "$name" ] || continue
        want=$(printf '%s\n' "$desired" | awk -v n="$name" '$1 == n { print $2; exit }')
        [ -n "$want" ] || { warn "$name がオーバーレイにない — そのままにする"; continue; }
        cur=$(kc get deploy "$name" -o jsonpath='{.spec.replicas}' 2>/dev/null || echo "")
        if [[ "$cur" =~ ^[0-9]+$ ]] && [ "$cur" -gt "$want" ]; then
            kc scale deploy "$name" --replicas="$want" >/dev/null && ok "$name $cur → $want"
        fi
    done <<EOF
$(manifest_hpas)
EOF
    # ④ それでもアプリノードに残った Deployment の Pod(実験中の再起動で移った 1 個のものなど)は再起動して Ampere へ — drain の退避は 1 個のものを切る
    local ns d strategy
    while read -r ns d; do
        [ -n "$d" ] || continue
        strategy=$(kubectl -n "$ns" get deploy "$d" -o jsonpath='{.spec.strategy.type}' 2>/dev/null || echo "")
        if [ "$strategy" = "Recreate" ]; then
            warn "$ns/$d は Recreate なので再起動がそのまま断絶だ — drain に任せる(アプリノードにあってはいけないもの: 確認)"
            continue
        fi
        kubectl -n "$ns" rollout restart "deploy/$d" >/dev/null \
            && kubectl -n "$ns" rollout status "deploy/$d" --timeout="$DRAIN_TIMEOUT" >/dev/null \
            && ok "$ns/$d 別のノードへ" || warn "$ns/$d 再起動が終わらなかった — 空き(Pending)を見る"
    done <<EOF
$(app_node_deployments $nodes)
EOF
    # ⑤ 残り(DaemonSet 以外)を空ける
    for n in $nodes; do
        kubectl drain "$n" --ignore-daemonsets --delete-emptydir-data --timeout="$DRAIN_TIMEOUT" >/dev/null \
            && ok "$n drain" || die "$n drain が終わらなかった — kubectl get pods -A -o wide --field-selector spec.nodeName=$n (PDB が止めているなら Pending Pod の空きを見る)"
    done
    # ⑥ PDB · 印 — 実験前の状態(本番 local には HPA · PDB がない)
    kubectl delete -f "$MANIFEST" --ignore-not-found >/dev/null
    kc delete configmap "$MARKER_CM" --ignore-not-found >/dev/null
    ok "PDB · 目印削除"
    local pending
    pending=$(kc get pods --field-selector=status.phase=Pending -o name 2>/dev/null | wc -l | tr -d ' ')
    [ "${pending:-0}" = 0 ] && ok "Pending 0" || warn "Pending $pending — kubectl -n $NS get pods --field-selector=status.phase=Pending"
    status
    echo
    echo "  次: OCI コンソールでアプリノード($(echo $nodes))を Stop — 停止中は OCPU · メモリを課金しない(ブートボリュームは課金)。"
    echo "        再度やるとき: Start → ./ops/68-hpa-trial.sh up (cordon を解除する)"
}

case "${1:-}" in
    check)  check ;;
    up)     up ;;
    status) status ;;
    down)   down ;;
    *) sed -n '15,26p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
