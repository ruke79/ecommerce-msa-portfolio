#!/usr/bin/env bash
# k6 をクラスター内の Job として動かす — k6 と同じ引数を受ける代役(ops/53 の K6= に差す、docs/91 §4-2)
#
#   K6=ops/tools/k6-job.sh ./ops/53-load-k6.sh browse …        # ops/53 が呼ぶそのまま
#   ops/tools/k6-job.sh run --summary-export out/summary.json -e GATEWAY=… ops/k6/browse.js
#
# なぜ: 本番ノードのゲートウェイを Cloudflare を経由せずに測るには負荷生成器がクラスター内にある必要がある(ノードではクラスター DNS が
# 引けない)。シナリオ(ops/k6/*.js すべて — 互いに import する)を ConfigMap に載せて grafana/k6 Job を 1 回起動し、出力は
# そのまま流し、要約(summary.json)はログの目印の間から取り出して要求されたパスに書く。終了コードは k6 のもの(閾値を超えると 99)。
#
# 🔒 TLS は検証する — tls-keystore の公開 CA(ca.crt)だけをマウントして SSL_CERT_FILE で信頼する(キーストア · パスワードは載せない)。
#    ゲートウェイ証明書の SAN に *.ecommerce.svc.cluster.local がある(ops/07)。パスワードのような秘密は渡さない —
#    -e DEMO_PASSWORD が来たら拒否する(Job の仕様 · イベントに残る)。ログインシナリオはこの代役では動かさない。
#
# 環境変数: APP_NS=ecommerce  K6_IMAGE=grafana/k6:0.54.0  K6_CPU=1  K6_MEMORY=1Gi  K6_TIMEOUT_SECONDS=3600  KEEP_JOB=0
set -euo pipefail

HERE="$(cd "$(dirname "$0")/.." && pwd)"
K6_DIR="$HERE/k6"
APP_NS="${APP_NS:-ecommerce}"
K6_IMAGE="${K6_IMAGE:-grafana/k6:0.54.0}"
K6_CPU="${K6_CPU:-1}"
K6_MEMORY="${K6_MEMORY:-1Gi}"
K6_TIMEOUT_SECONDS="${K6_TIMEOUT_SECONDS:-3600}"
BEGIN_MARK="=====K6-SUMMARY-BEGIN====="
END_MARK="=====K6-SUMMARY-END====="

die() { echo "ERROR(k6-job): $1" >&2; exit 2; }

[ "${1:-}" = "run" ] || die "k6-job.sh run [k6 인자…] <ops/k6 의 시나리오.js> — k6 run 만 대신한다"
shift
command -v kubectl >/dev/null 2>&1 || die "kubectl 이 필요하다"
[[ "$K6_IMAGE" =~ ^[a-z0-9./-]+:[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "K6_IMAGE 는 정확한 판(예 grafana/k6:0.54.0)"
[[ "$K6_CPU" =~ ^[0-9]+(\.[0-9]+|m)?$ ]] && [[ "$K6_MEMORY" =~ ^[0-9]+(Mi|Gi)$ ]] || die "K6_CPU · K6_MEMORY 형식(예 1 · 1Gi)"

# 引数 — 要約のパスとシナリオだけ変えて残りはそのまま渡す
summary=""; script=""; args=(); prev=""
for a in "$@"; do
    if [ "$prev" = "--summary-export" ]; then
        summary="$a"; args+=("/out/summary.json"); prev=""; continue
    fi
    case "$a" in
        DEMO_PASSWORD=*) die "비밀(DEMO_PASSWORD)은 Job 명세에 싣지 않는다 — 로그인 시나리오는 이 대역으로 돌리지 않는다" ;;
        *.js) script="$a"; args+=("/scripts/$(basename "$a")"); prev=""; continue ;;
    esac
    args+=("$a"); prev="$a"
done
[ -n "$script" ] && [ -f "$K6_DIR/$(basename "$script")" ] || die "시나리오가 ops/k6 에 없다: ${script:-없음}"
[ -n "${DEMO_PASSWORD:-}" ] && die "DEMO_PASSWORD 가 환경에 있다 — 이 대역은 비밀을 넘기지 않는다(로그인 시나리오는 로컬 k6 로)"

stamp="$(date -u +%Y%m%d%H%M%S)-$$"
job="k6-load-$stamp"
cm="k6-scripts-$stamp"

cleanup() {
    [ "${KEEP_JOB:-0}" = "1" ] && return 0
    kubectl -n "$APP_NS" delete job "$job" --ignore-not-found --wait=false >/dev/null 2>&1 || true
    kubectl -n "$APP_NS" delete configmap "$cm" --ignore-not-found >/dev/null 2>&1 || true
}
trap cleanup EXIT

# シナリオすべてを ConfigMap に(互いに import する) — 固定リスト(*.txt — autocomplete · daily が open() する)も一緒に。
# 🐛 2026-11-29 以前は *.js だけを載せ、autocomplete.js が Job の中で接頭辞ファイルを開けなかった(実習はローカル k6 でだけ動かしていて表面化しなかった)。
files=()
for f in "$K6_DIR"/*.js "$K6_DIR"/*.txt; do if [ -f "$f" ]; then files+=("--from-file=$(basename "$f")=$f"); fi; done
kubectl -n "$APP_NS" create configmap "$cm" "${files[@]}" >/dev/null

# コンテナ引数 — sh -c のスクリプト、$0、その次に k6 run の引数。JSON 配列で(引用符 · 空白が混ざってもそのまま)
runner="k6 \"\$@\"; rc=\$?; echo $BEGIN_MARK; cat /out/summary.json 2>/dev/null; echo; echo $END_MARK; exit \$rc"
args_json="$(python3 -I -c 'import json,sys; print(json.dumps(sys.argv[1:]))' "$runner" k6 run "${args[@]}")"

# Job — 1 回だけ(backoffLimit 0)、終われば消す。同じネームスペースなので NetworkPolicy(k8s/95)がゲートウェイへの道を開く。
kubectl -n "$APP_NS" apply -f - >/dev/null <<EOF
apiVersion: batch/v1
kind: Job
metadata:
  name: $job
  labels: { app: k6-load }
spec:
  backoffLimit: 0
  activeDeadlineSeconds: $K6_TIMEOUT_SECONDS
  ttlSecondsAfterFinished: 600
  template:
    metadata:
      labels: { app: k6-load }
    spec:
      restartPolicy: Never
      automountServiceAccountToken: false
      securityContext: { runAsNonRoot: true, runAsUser: 12345 }
      containers:
        - name: k6
          image: $K6_IMAGE
          imagePullPolicy: IfNotPresent
          command: ["sh", "-c"]
          args: $args_json
          env:
            - { name: SSL_CERT_FILE, value: /ca/ca.crt }
          resources:
            requests: { cpu: "$K6_CPU", memory: "$K6_MEMORY" }
            limits: { cpu: "$K6_CPU", memory: "$K6_MEMORY" }
          volumeMounts:
            - { name: scripts, mountPath: /scripts, readOnly: true }
            - { name: ca, mountPath: /ca, readOnly: true }
            - { name: out, mountPath: /out }
      volumes:
        - name: scripts
          configMap: { name: $cm }
        # 公開証明書(ca.crt)だけ — tls-keystore のキーストア · パスワードは載せない
        - name: ca
          secret: { secretName: tls-keystore, items: [ { key: ca.crt, path: ca.crt } ] }
        - name: out
          emptyDir: {}
EOF

echo ">>> k6 Job $job ($K6_IMAGE · cpu $K6_CPU · $K6_MEMORY) — $(basename "$script")"

# Pod が起動するまで
pod=""
for _ in $(seq 1 120); do
    pod="$(kubectl -n "$APP_NS" get pods -l job-name="$job" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null || true)"
    [ -n "$pod" ] && phase="$(kubectl -n "$APP_NS" get pod "$pod" -o jsonpath='{.status.phase}' 2>/dev/null || true)" || phase=""
    case "${phase:-}" in Running|Succeeded|Failed) break ;; esac
    sleep 2
done
[ -n "$pod" ] || die "Job 파드가 뜨지 않았다 — kubectl -n $APP_NS describe job $job"

log="$(mktemp)"
kubectl -n "$APP_NS" logs -f "$pod" 2>&1 | tee "$log" | sed "/$BEGIN_MARK/,/$END_MARK/d" || true

# 要約 — 目印の間
if [ -n "$summary" ]; then
    mkdir -p "$(dirname "$summary")"
    sed -n "/$BEGIN_MARK/,/$END_MARK/p" "$log" | sed '1d;$d' > "$summary"
    [ -s "$summary" ] || echo "  ⚠️  요약을 받지 못했다(k6 가 요약 전에 끝났다)" >&2
fi
rm -f "$log"

rc="$(kubectl -n "$APP_NS" get pod "$pod" -o jsonpath='{.status.containerStatuses[0].state.terminated.exitCode}' 2>/dev/null || true)"
[[ "$rc" =~ ^[0-9]+$ ]] || rc=1
exit "$rc"
