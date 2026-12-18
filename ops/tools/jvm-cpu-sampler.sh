#!/usr/bin/env bash
# ロールアウト中の GC 停止の CPU 標本(docs/92 X-16) — 実習クラスターだけ、読み取りだけ。
#
#   ops/tools/jvm-cpu-sampler.sh <出力フォルダ> [サービス…]     # 既定のサービス: cart order user catalog gateway
#     DURATION=21600   何秒間(既定 0 = Ctrl+C まで)
#     INTERVAL=1       cpu.stat の標本間隔(秒)
#     NODES="node-a node-b" NODE_EXEC="<ノードのコマンドの前置き>"   ノードの /proc/stat も — "$NODE_EXEC <ノード> -- sh -c …" で回る(docs/92 §4-2-4)
#
# 本番にはコンテナの CPU スロットル · ノード CPU の指標がない(node-exporter は textfile だけ · cadvisor を集めない)。そこで
# 'CodeCache GC の停止がロールアウト中だけ 3 〜 5 倍長い理由は CPU の奪い合いか' を実習で測る。Pod ごとに kubectl exec を一つずつ開き続けて
#   <Pod>.cpu.log        1 秒ごとに cgroup の cpu.stat(usage · nr_throttled · throttled_usec — v1 なら throttled_time ns)
#   <Pod>.gc.log         /var/log/jvm/gc.log を最初から流し受ける(ops/53 jvm load … gclog=1)
#   <Pod>.codecache.log  /var/log/jvm/codecache.log(… cclog=1)
# を貯める — ログは emptyDir でロールアウトが Pod を消すと一緒に消えるので cp ではなく流し受ける。新しく起きた Pod は SCAN(既定 5)秒ごとに見つけて付く。
# pods.tsv に Pod → ノード。判定は ops/tools/gc-cpu-report.py <出力フォルダ>。
# exec 一つは Pod の中で sh · sleep だけ — 1 秒の標本が測る CPU をほとんど使わない。
set -euo pipefail

APP_NS="${APP_NS:-ecommerce}"
DURATION="${DURATION:-0}"
INTERVAL="${INTERVAL:-1}"
NODES="${NODES:-}"
NODE_EXEC="${NODE_EXEC:-}"
SCAN="${SCAN:-5}"   # 新しい Pod を探す間隔(秒)
DEFAULT_SVCS="cart-service order-service user-service catalog-service gateway-server"

die() { echo "❌ $*" >&2; exit 1; }
info() { echo "▶ $*" >&2; }

[ $# -ge 1 ] || die "使い方: $0 <出力フォルダ> [サービス…] (DURATION= · INTERVAL= · NODES= · NODE_EXEC=)"
OUT="$1"; shift
SVCS="${*:-$DEFAULT_SVCS}"
[[ "$DURATION" =~ ^[0-9]+$ ]] || die "DURATION は秒(0 = Ctrl+C まで)"
[[ "$INTERVAL" =~ ^[1-9][0-9]*$ ]] || die "INTERVAL は 1 以上の秒"
[[ "$SCAN" =~ ^[1-9][0-9]*$ ]] || die "SCAN は 1 以上の秒"
for s in $SVCS; do [[ "$s" =~ ^[a-z]+(-[a-z]+)*$ ]] || die "サービス名がおかしい: $s"; done

# 実習クラスターだけ — ops/53 の lab_cluster_or_die と同じ判定(APP_PUBLIC_URL が本番のアドレスなら拒否)
command -v kubectl >/dev/null 2>&1 || die "kubectl が必要"
url="$(kubectl -n "$APP_NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
    || die "ecommerce-config を読めなかった — kubectl コンテキストが実習クラスタか"
case "$url" in
    *ysyproject.com*) die "本番クラスターだ(APP_PUBLIC_URL=$url) — 負荷 · 実験は実習だけで(docs/83 §1)" ;;
    "") die "APP_PUBLIC_URL が空 — 実習クラスターか確かめられない" ;;
esac

mkdir -p "$OUT"
touch "$OUT/pods.tsv"

# Pod 内のループ — 標本ごとに 'T <epoch 秒>' の一行の後に cpu.stat をそのまま(cgroup v2、なければ v1)
POD_CPU_LOOP='f=/sys/fs/cgroup/cpu.stat; [ -r "$f" ] || f=/sys/fs/cgroup/cpu,cpuacct/cpu.stat; [ -r "$f" ] || f=/sys/fs/cgroup/cpu/cpu.stat
while :; do echo "T $(date +%s.%N)"; cat "$f"; sleep '"$INTERVAL"'; done'
NODE_CPU_LOOP='while :; do echo "T $(date +%s.%N)"; head -1 /proc/stat; sleep '"$INTERVAL"'; done'

PIDS=()
cleanup() {
    [ ${#PIDS[@]} -eq 0 ] || kill "${PIDS[@]}" 2>/dev/null || true
    wait 2>/dev/null || true
    info "終わり — 判定: python3 ops/tools/gc-cpu-report.py $OUT"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

if [ -n "$NODES" ]; then
    [ -n "$NODE_EXEC" ] || die "NODES を渡したのに NODE_EXEC(ノードでコマンドを回す前置き)がない"
    for n in $NODES; do
        [[ "$n" =~ ^[a-z0-9-]+$ ]] || die "ノード名がおかしい: $n"
        # shellcheck disable=SC2086 — NODE_EXEC はコマンドと引数(語に分ける)
        $NODE_EXEC "$n" -- sh -c "$NODE_CPU_LOOP" >>"$OUT/node-$n.cpu.log" 2>>"$OUT/sampler.err" &
        PIDS+=("$!")
    done
fi

declare -A SEEN=()
start=$(date +%s)
info "標本開始 → $OUT (サービス: $SVCS · ${INTERVAL}秒 · $([ "$DURATION" = 0 ] && echo 'Ctrl+C まで' || echo "${DURATION}秒"))"
while :; do
    for s in $SVCS; do
        while read -r pod phase node; do
            [ -n "${pod:-}" ] && [ "$phase" = "Running" ] || continue
            [ -z "${SEEN[$pod]:-}" ] || continue
            SEEN[$pod]=1
            printf '%s\t%s\t%s\t%s\n' "$pod" "$s" "$node" "$(date -u +%FT%TZ)" >>"$OUT/pods.tsv"
            info "付いた: $pod ($node)"
            kubectl -n "$APP_NS" exec "$pod" -c "$s" -- sh -c "$POD_CPU_LOOP" >>"$OUT/$pod.cpu.log" 2>>"$OUT/sampler.err" </dev/null &
            PIDS+=("$!")
            for f in gc codecache; do
                kubectl -n "$APP_NS" exec "$pod" -c "$s" -- tail -n +1 -F "/var/log/jvm/$f.log" >>"$OUT/$pod.$f.log" 2>>"$OUT/sampler.err" </dev/null &
                PIDS+=("$!")
            done
        done < <(kubectl -n "$APP_NS" get pods -l "app=$s" \
                    -o jsonpath='{range .items[*]}{.metadata.name} {.status.phase} {.spec.nodeName}{"\n"}{end}' 2>/dev/null || true)
    done
    if [ "$DURATION" -gt 0 ] && [ $(( $(date +%s) - start )) -ge "$DURATION" ]; then break; fi
    sleep "$SCAN"
done
