#!/usr/bin/env bash
# 운영 액션 68 — HPA 실험: 앱 노드(ops/45 --role app)를 켠 동안만 전 서비스 HPA(k8s/70)를 켜고, 끝나면 되돌린다 (docs/107)
# [JA] 運用アクション 68 — HPA 実験: アプリノードを点けている間だけ全サービスの HPA(k8s/70)を点け、終わったら戻す(docs/107)
#
# 왜: 운영 Ampere(4 OCPU)는 CPU requests 가 거의 가득이라 노드 하나에서 HPA 최소 2 는 Pending 이 된다(+약 2.5 CPU). 데이터 노드는
#     스탠바이 전용(테인트 ecommerce.io/data)이다. 그래서 같은 VCN 에 앱 노드(A1 4 OCPU / 24GB)를 붙이고 **실험할 때만 켠다** —
#     OCI 는 정지한 VM 의 OCPU · 메모리를 청구하지 않는다(부트 볼륨은 청구 — Always Free 200GB 안이면 0).
#     켜고 끄는 순서를 빼먹으면 사이트가 끊긴다: 그냥 정지하면 그 노드의 파드가 5분 동안 NotReady 로 남고(그동안 그쪽 요청 실패),
#     HPA 를 남긴 채 끄면 최소 2 가 Pending 으로 쌓인다. 이 스크립트가 그 순서를 지킨다.
# [JA] Ampere は CPU requests がほぼ満杯で、一台では HPA 最小 2 が Pending になる。同じ VCN にアプリノードを付け、実験の時だけ点ける。
#      順番を飛ばすとサイトが切れる(そのまま止めると 5 分 NotReady、HPA を残すと Pending)。このスクリプトが順番を守る。
#
# ── 사용(운영 노드에서) ──────────────────────────────────────────────────────
#
#   ./ops/68-hpa-trial.sh check     # 앱 노드 Ready · 테인트 없음 · 지표(kubectl top) · CPU 자리 추정 — 바꾸지 않는다
#   ./ops/68-hpa-trial.sh up        # (OCI 에서 앱 노드 Start 뒤) uncordon → 점검 → 표시(ConfigMap hpa-trial) → k8s/70 적용 → 최소 개수 대기
#   ./ops/68-hpa-trial.sh status    # 표시 · HPA · 노드마다 파드 수
#   ./ops/68-hpa-trial.sh down      # cordon → HPA 삭제 → 앱 노드 파드부터 오버레이 개수로 줄임 → 남은 파드 재배치 → drain → PDB · 표시 삭제
#                                   # → 그다음 OCI 콘솔에서 앱 노드 Stop
#
#   환경 변수: NS=ecommerce · MANIFEST=k8s/70-autoscaling.yaml · OVERLAY=k8s-overlays/local(down 이 되돌릴 replicas 를 읽는다) ·
#             APP_ROLE=app(노드 라벨 ecommerce.io/role 의 값) · UP_TIMEOUT=900 · DRAIN_TIMEOUT=600s · YES=1(묻지 않음) ·
#             FORCE=1(표시 없이 down — prod 오버레이처럼 HPA 가 본래 있는 클러스터에서는 쓰지 않는다)
#
# 실험 중의 배포: ops/28 그대로 — 표시를 보면 k8s/70 을 맞추고 HPA 대상의 replicas 를 지금 값으로 고정한다(HPA 와 다투지 않게).
# [JA] 実験中のデプロイ: ops/28 そのまま — 印を見て k8s/70 を合わせ、HPA 対象の replicas を今の値に固定する。
#
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
NS="${NS:-ecommerce}"
MANIFEST="${MANIFEST:-$HERE/../k8s/70-autoscaling.yaml}"
OVERLAY="${OVERLAY:-$HERE/../k8s-overlays/local}"
ROLE_LABEL="ecommerce.io/role"          # ops/45 와 같은 키(가드 MultiNodeManifestTest)
# [JA] ops/45 と同じキー(ガード MultiNodeManifestTest)
APP_ROLE="${APP_ROLE:-app}"
MARKER_CM="hpa-trial"                      # ops/28 의 hpa_trial_on 과 같은 이름(시험 HpaTrialScriptTest)
# [JA] ops/28 の hpa_trial_on と同じ名前(試験 HpaTrialScriptTest)
UP_TIMEOUT="${UP_TIMEOUT:-900}"
DRAIN_TIMEOUT="${DRAIN_TIMEOUT:-600s}"
# 앱 노드의 파드를 먼저 지우게 하는 값 — ReplicaSet 은 줄일 때 이 값이 낮은 파드부터 지운다(pod-deletion-cost, k8s 1.22+)
# [JA] アプリノードの Pod を先に消させる値 — ReplicaSet は減らすときこの値の低い Pod から消す(pod-deletion-cost、k8s 1.22+)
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
    flock -n 9 || die "다른 ops/68 이 돌고 있다"
}

confirm() {
    [ "${YES:-0}" = 1 ] && return 0
    local a
    read -r -p "  $1 — 계속할까요? [y/N] " a
    [ "$a" = y ] || [ "$a" = Y ] || die "멈췄다"
}

# CPU 수량 → 밀리코어. 250m → 250 · 1 → 1000 · 0.5 → 500 · 빈 값 → 0
# [JA] CPU 量 → ミリコア
cpu_m() {
    awk -v v="$1" 'BEGIN {
        if (v == "") { print 0; exit }
        if (v ~ /m$/) { sub(/m$/, "", v); printf "%d\n", v; exit }
        printf "%d\n", v * 1000 }'
}

# k8s/70 의 HPA — "Deployment 이름 최소 최대" 줄. scaleTargetRef 는 한 줄 흐름 꼴({ …, name: X })이다(가드 AutoscalingManifestTest).
# [JA] k8s/70 の HPA — 「Deployment 名 最小 最大」の行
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

# 렌더한 오버레이에서 Deployment 의 replicas — "이름 수" 줄. 표준 입력으로 받는다(kubectl kustomize 출력).
# replicas 가 없는 Deployment(prod 오버레이 꼴)는 1 로 본다(기본값).
# [JA] レンダーした overlay の Deployment の replicas — 「名前 数」。無ければ既定値 1。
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
# cordon 이 다는 unschedulable 테인트 밖의 NoSchedule · NoExecute 테인트 — 있으면 앱 파드가 올라가지 못한다
# [JA] cordon が付ける unschedulable 以外の NoSchedule · NoExecute テイント — あればアプリ Pod が載れない
node_taints() {
    kubectl get node "$1" -o jsonpath='{range .spec.taints[*]}{.key}{"="}{.effect}{"\n"}{end}' 2>/dev/null \
        | grep -v '^node.kubernetes.io/unschedulable=' | grep -E '=(NoSchedule|NoExecute)$' || true
}

# 노드에 올라간 파드의 CPU requests 합(밀리코어) — 끝난 파드는 빼고
# [JA] ノードに載った Pod の CPU requests 合計(ミリコア)— 終わった Pod は除く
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
    command -v kubectl >/dev/null || die "kubectl 이 필요하다"
    [ -f "$MANIFEST" ] || die "매니페스트가 없다: $MANIFEST"
    say "앱 노드(라벨 $ROLE_LABEL=$APP_ROLE)"
    local nodes n bad=0
    nodes="$(app_nodes)"
    [ -n "$nodes" ] || die "앱 노드가 없다 — 먼저 붙인다: ops/45 join-file --role app → 노드에서 설치 → ops/45 prepare <노드> --role app (docs/107 §2)"
    for n in $nodes; do
        if ! node_ready "$n"; then
            warn "$n 이 Ready 가 아니다 — OCI 콘솔에서 Start 했는지, k3s-agent 가 떴는지(노드에서 systemctl status k3s-agent)"
            bad=1; continue
        fi
        if [ -n "$(node_taints "$n")" ]; then
            warn "$n 에 테인트가 있다 — 앱 파드가 올라가지 못한다: $(node_taints "$n" | tr '\n' ' ')"
            bad=1; continue
        fi
        if node_cordoned "$n"; then
            skip "$n Ready · cordon 됨(up 이 푼다)"
        else
            ok "$n Ready · 테인트 없음"
        fi
        # HPA 는 metrics-server 가 그 노드의 kubelet(10250)에서 읽는다 — 닿지 않으면 그 노드의 파드는 <unknown>(집 노드가 그랬다)
        # [JA] HPA は metrics-server がそのノードの kubelet(10250)から読む — 届かなければそのノードの Pod は <unknown>(自宅ノードがそうだった)
        if kubectl top node "$n" --no-headers 2>/dev/null | grep -qv '<unknown>'; then
            ok "$n 지표 있음(kubectl top)"
        else
            warn "$n 의 지표가 없다 — 서버에서 그 노드의 10250/tcp 가 닿는지(보안 목록) · 붙은 지 1분 안이면 잠시 뒤 다시"
            bad=1
        fi
    done
    [ "$bad" = 0 ] || die "앱 노드 점검 실패 — 위 ⚠️ 를 고친 뒤 다시"

    # CPU 자리 추정 — 최소 개수까지 늘리는 데 더 필요한 requests vs 테인트 없는 노드의 남은 requests
    # [JA] CPU の空き推定 — 最小数まで増やすのに要る requests と、テイントのないノードの残り
    say "CPU 자리(requests 기준 — 스케줄러가 보는 값)"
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
        printf '    %-34s 할당 가능 %5sm · 요청 %5sm · 남음 %5sm\n' "$n" "$alloc" "$used" "$(( alloc - used ))"
        free=$(( free + alloc - used ))
    done
    printf '    최소 개수까지 더 필요: %sm · 남은 합: %sm\n' "$need" "$free"
    if [ "$need" -gt "$free" ]; then
        warn "자리가 모자란다 — 일부 파드는 Pending 이 된다(최대 개수까지는 더 모자란다). 앱 노드를 키우거나 k8s/70 의 대상을 줄인다"
    else
        ok "최소 개수는 들어간다(최대 개수까지 늘면 일부 Pending 일 수 있다 — 그것도 관찰 대상)"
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
    confirm "전 서비스 HPA(k8s/70)를 켠다 — 최소 2 로 늘어나 새 파드는 앱 노드로 간다"
    kc create configmap "$MARKER_CM" --from-literal=started="$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
        --dry-run=client -o yaml | kubectl apply -f - >/dev/null
    ok "표시 ConfigMap $MARKER_CM — 이제 ops/28 은 HPA 를 맞추고 replicas 를 고정한다"
    kubectl apply -f "$MANIFEST" >/dev/null
    ok "HPA · PDB 적용($(manifest_hpas | wc -l | tr -d ' ')개 대상)"

    say "최소 개수까지 뜨기를 기다린다(최대 ${UP_TIMEOUT}초)"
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
            warn "시간 안에 다 뜨지 않았다:$waiting"
            kc get pods --field-selector=status.phase=Pending -o wide 2>/dev/null || true
            warn "Pending 이면 자리가 모자란 것(check 의 CPU 표) — 되돌리기는 ./ops/68-hpa-trial.sh down"
            break
        fi
        sleep 10
    done
    [ -n "$waiting" ] || ok "모두 최소 개수 이상 Ready"
    status
    echo
    echo "  다음: 측정(docs/107 §4) → 끝나면 ./ops/68-hpa-trial.sh down → OCI 콘솔에서 앱 노드 Stop"
}

# ---------------------------------------------------------------- status

status() {
    say "표시"
    if marker_exists; then
        ok "HPA 실험 중 — 시작 $(kc get configmap "$MARKER_CM" -o jsonpath='{.data.started}' 2>/dev/null)"
    else
        skip "실험 표시 없음"
    fi
    say "HPA"
    kc get hpa 2>/dev/null || true
    say "노드마다 앱 파드 수(네임스페이스 $NS)"
    kc get pods -o jsonpath='{range .items[*]}{.spec.nodeName}{"\n"}{end}' 2>/dev/null | sed 's/^$/(배정 안 됨)/' | sort | uniq -c || true
}

# ---------------------------------------------------------------- down

# 앱 노드에 남은 Deployment 파드 — "네임스페이스 Deployment" 줄(DaemonSet · 독립 파드는 drain 이 다룬다).
# 지워지는 중인 파드(deletionTimestamp — ③ 의 줄이기가 막 지운 것, 종료 유예 동안 phase 는 Running)는 뺀다.
# 🐛 2026-11-30 운영 2회차 down: ③ 이 앱 노드 파드 9개를 지운 직후라 그 9개가 아직 목록에 있어 ④ 가 Ampere 의 Deployment 9개를
#    이유 없이 롤링 재시작했다(끊김은 없었지만 JVM 9개 기동 · 캐시 데우기를 다시).
# [JA] 削除中の Pod(deletionTimestamp — ③ が消した直後で猶予中は Running のまま)は除く。2026-11-30 に ④ が 9 個を無駄に再起動した。
app_node_deployments() {
    local n ns kind owner deleting
    for n in "$@"; do
        kubectl get pods -A --field-selector "spec.nodeName=$n,status.phase!=Succeeded,status.phase!=Failed" \
            -o jsonpath='{range .items[*]}{.metadata.namespace}{" "}{.metadata.ownerReferences[0].kind}{" "}{.metadata.ownerReferences[0].name}{" "}{.metadata.deletionTimestamp}{"\n"}{end}' 2>/dev/null \
            | while read -r ns kind owner deleting; do
                [ "$kind" = "ReplicaSet" ] || continue
                [ -z "$deleting" ] || continue
                echo "$ns ${owner%-*}"         # ReplicaSet 이름 = <Deployment>-<해시>
                # [JA] ReplicaSet 名 = <Deployment>-<ハッシュ>
            done
    done | sort -u
}

down() {
    lock
    if ! marker_exists; then
        [ "${FORCE:-0}" = 1 ] || die "실험 표시(ConfigMap $MARKER_CM)가 없다 — ops/68 up 으로 켠 실험이 아니다. prod 오버레이처럼 HPA 가 본래 있는 클러스터면 하지 않는다(그래도 하려면 FORCE=1)"
        warn "표시 없이 FORCE=1 — 계속"
    fi
    local nodes n desired name min max cur want
    nodes="$(app_nodes)"
    # 되돌릴 replicas — 오버레이가 정한 값(local 은 대부분 1 · frontend 2). 읽지 못하면 멈춘다(어림으로 줄이지 않는다).
    # [JA] 戻す replicas — overlay の値。読めなければ止まる(当て推量で減らさない)。
    desired="$(kubectl kustomize "$OVERLAY" 2>/dev/null | overlay_replicas)" || true
    [ -n "$desired" ] || die "오버레이를 렌더하지 못했다: $OVERLAY (OVERLAY= 로 지정 — 운영은 k8s-overlays/local)"
    confirm "HPA 를 끄고 앱 노드($(echo $nodes))를 비운다 — 그 뒤 OCI 콘솔에서 Stop"

    # ① 새 파드가 앱 노드로 가지 않게 — 이후의 재배치가 Ampere 로 간다
    # [JA] ① 新しい Pod がアプリノードへ行かないように — 以後の再配置は Ampere へ
    for n in $nodes; do kubectl cordon "$n" >/dev/null && ok "$n cordon"; done
    # ② HPA 만 지운다(PDB 는 drain 동안 지킨다 — 마지막에 지운다)
    # [JA] ② HPA だけ消す(PDB は drain の間守る — 最後に消す)
    while read -r name min max; do
        [ -n "$name" ] || continue
        kc delete hpa "$name" --ignore-not-found >/dev/null
    done <<EOF
$(manifest_hpas)
EOF
    ok "HPA 삭제"
    # ③ 앱 노드의 파드를 먼저 지우게 표시 → 오버레이 개수로 줄인다 — 늘어난 파드는 대개 앱 노드에 있다
    # [JA] ③ アプリノードの Pod を先に消すよう印を付け → オーバーレイの数へ減らす — 増えた Pod はたいていアプリノードにある
    for n in $nodes; do
        kc get pods --field-selector "spec.nodeName=$n" -o name 2>/dev/null | while read -r p; do
            kc annotate "$p" "controller.kubernetes.io/pod-deletion-cost=$DELETION_COST" --overwrite >/dev/null 2>&1 || true
        done
    done
    while read -r name min max; do
        [ -n "$name" ] || continue
        want=$(printf '%s\n' "$desired" | awk -v n="$name" '$1 == n { print $2; exit }')
        [ -n "$want" ] || { warn "$name 이 오버레이에 없다 — 그대로 둔다"; continue; }
        cur=$(kc get deploy "$name" -o jsonpath='{.spec.replicas}' 2>/dev/null || echo "")
        if [[ "$cur" =~ ^[0-9]+$ ]] && [ "$cur" -gt "$want" ]; then
            kc scale deploy "$name" --replicas="$want" >/dev/null && ok "$name $cur → $want"
        fi
    done <<EOF
$(manifest_hpas)
EOF
    # ④ 그래도 앱 노드에 남은 Deployment 파드(실험 중 재시작으로 옮겨 간 1개짜리 등)는 재시작해 Ampere 로 — drain 의 축출은 1개짜리를 끊는다
    # [JA] それでもアプリノードに残る Deployment の Pod は再起動して Ampere へ — drain の退避は 1 個のものを切る
    local ns d strategy
    while read -r ns d; do
        [ -n "$d" ] || continue
        strategy=$(kubectl -n "$ns" get deploy "$d" -o jsonpath='{.spec.strategy.type}' 2>/dev/null || echo "")
        if [ "$strategy" = "Recreate" ]; then
            warn "$ns/$d 는 Recreate 라 재시작이 곧 끊김이다 — drain 에 맡긴다(앱 노드에 있으면 안 되는 것: 확인)"
            continue
        fi
        kubectl -n "$ns" rollout restart "deploy/$d" >/dev/null \
            && kubectl -n "$ns" rollout status "deploy/$d" --timeout="$DRAIN_TIMEOUT" >/dev/null \
            && ok "$ns/$d 다른 노드로" || warn "$ns/$d 재시작이 끝나지 않았다 — 자리(Pending)를 본다"
    done <<EOF
$(app_node_deployments $nodes)
EOF
    # ⑤ 남은 것(DaemonSet 밖)을 비운다
    # [JA] ⑤ 残り(DaemonSet 以外)を空ける
    for n in $nodes; do
        kubectl drain "$n" --ignore-daemonsets --delete-emptydir-data --timeout="$DRAIN_TIMEOUT" >/dev/null \
            && ok "$n drain" || die "$n drain 이 끝나지 않았다 — kubectl get pods -A -o wide --field-selector spec.nodeName=$n (PDB 가 막으면 Pending 파드의 자리를 본다)"
    done
    # ⑥ PDB · 표시 — 실험 전 상태(운영 local 에는 HPA · PDB 가 없다)
    # [JA] ⑥ PDB · 印 — 実験前の状態(本番 local には HPA · PDB がない)
    kubectl delete -f "$MANIFEST" --ignore-not-found >/dev/null
    kc delete configmap "$MARKER_CM" --ignore-not-found >/dev/null
    ok "PDB · 표시 삭제"
    local pending
    pending=$(kc get pods --field-selector=status.phase=Pending -o name 2>/dev/null | wc -l | tr -d ' ')
    [ "${pending:-0}" = 0 ] && ok "Pending 0" || warn "Pending $pending — kubectl -n $NS get pods --field-selector=status.phase=Pending"
    status
    echo
    echo "  다음: OCI 콘솔에서 앱 노드($(echo $nodes)) Stop — 정지 중에는 OCPU · 메모리를 청구하지 않는다(부트 볼륨은 청구)."
    echo "        다시 할 때: Start → ./ops/68-hpa-trial.sh up (cordon 을 푼다)"
}

case "${1:-}" in
    check)  check ;;
    up)     up ;;
    status) status ;;
    down)   down ;;
    *) sed -n '15,26p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
