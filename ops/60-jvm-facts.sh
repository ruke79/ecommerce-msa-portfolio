#!/usr/bin/env bash
# 運用アクション 60 — JVM の事実表: Pod ごとに JVM が実際に選んだものを一つの表に (docs/92 §2)
#
# 性能本二冊(Java Performance 第 2 版・Optimizing Cloud Native Java 第 2 版)の計測シナリオのうち「負荷なしですぐ確認できるもの」を
# このシステムの Pod に適用する。JVM はコンテナの上限(CPU・メモリ)を見て GC・ヒープ・スレッド数を自分で決める(エルゴノミクス) —
# マニフェストに書かれた値ではなくその結果が性能を決める。例: CPU 上限 1 コアなら JDK 17 は G1 の代わりに SerialGC(docs/91 §4-3)。
#
# 方法: サービスごとに最も長く動いている Running Pod 一つで、そのコンテナの上限・イメージ・環境変数のまま二つ目の JVM を
# `-XX:+PrintFlagsFinal -XshowSettings:system -version` で起動する — 同じ入力ならエルゴノミクスも同じ(動いている JVM には
# 接続しない; JRE イメージなので jcmd がない)。エントリーポイント(ops/Dockerfile.runtime)と同じ -XX:MaxRAMPercentage と JAVA_OPTS を与えるが、
# ファイルに書いたり接続したりするオプション(-Xlog・JFR・エージェント・ダンプのパス)は除く — 動いている JVM の gc.log を上書きしないように。
#
# 表の列: サービス・Pod・ノード・CPU/メモリ上限・JVM が見た CPU・見たメモリ・cgroup・GC・最大ヒープ・初期ヒープ・GC スレッド(並列/並行)・
#          JIT コンパイラスレッド・コードキャッシュ・圧縮 oop・ForkJoin 共通プールの並列度(= 見た CPU − 1、最小 1 — JDK の規則で計算)・JDK 版
# 結果: OUT/jvm-facts.md(表 + 読み方)・OUT/raw/<サービス>.txt(JVM の出力そのまま — 秘密はない: JAVA_TOOL_OPTIONS はストアのパスだけ、B-83)
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/60-jvm-facts.sh                                   # バックエンド 13 個(Pod のないサービスは "Pod なし" の行)
#   ./ops/60-jvm-facts.sh catalog-service gateway-server    # 選んだサービスだけ
#   ALLOW_PROD=1 ./ops/60-jvm-facts.sh catalog-service      # 本番 — Pod の中に JVM を一つ数秒余分に起動する(下記)
#
# 環境変数(既定値): NS=ecommerce  OUT=~/.ecommerce-msa/jvm-facts/<UTC 時刻>  ALLOW_PROD=0  KUBECTL=kubectl(テストが差し替える)
#
# 本番クラスタ(APP_PUBLIC_URL が本番アドレス)は ALLOW_PROD=1 のときだけ — 二つ目の JVM は `-version` だけで終わるが(ヒープは予約だけ、
# 実際に使うメモリは数十 MB) 768Mi 上限の Pod の中で一瞬いっしょに動く。サービス一つずつ、暇な時間に。
set -uo pipefail

KUBECTL="${KUBECTL:-kubectl}"
NS="${NS:-ecommerce}"
ALLOW_PROD="${ALLOW_PROD:-0}"
OUT="${OUT:-$HOME/.ecommerce-msa/jvm-facts/$(date -u +%Y%m%dT%H%M%SZ)}"
DEFAULT_SERVICES=(gateway-server catalog-service user-service cart-service order-service pay-service coupon-service
    chat-service notification-service delivery-service saga-projection autocomplete-service eureka-server config-server)
if [ "$#" -gt 0 ]; then SERVICES=("$@"); else SERVICES=("${DEFAULT_SERVICES[@]}"); fi

die() { echo "ERROR(60): $1" >&2; exit 2; }
k() { "$KUBECTL" -n "$NS" "$@"; }

for s in "${SERVICES[@]}"; do [[ "$s" =~ ^[a-z][a-z0-9-]*$ ]] || die "서비스 이름은 영소문자 · 숫자 · - 만: $s"; done
[[ "$NS" =~ ^[a-z0-9-]+$ ]] || die "NS 는 영소문자 · 숫자 · - 만: $NS"
command -v "$KUBECTL" >/dev/null 2>&1 || die "kubectl 이 필요하다 — kubectl 이 있는 호스트에서 돌린다"

# ── どのクラスタか ─────────────────────────────────────────────────────
url="$(k get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
    || die "ecommerce-config 를 읽지 못했다 — kubectl 컨텍스트 · NS 를 확인한다"
case "$url" in
    *ysyproject.com*)
        [ "$ALLOW_PROD" = "1" ] || die "운영 클러스터다(APP_PUBLIC_URL=$url) — 파드 안에 JVM 을 하나 더 띄우므로 ALLOW_PROD=1 일 때만"
        where="운영" ;;
    *) where="실습" ;;
esac
mkdir -p "$OUT/raw" || die "결과 폴더를 만들지 못했다: $OUT"

pick() {   # 最も古い Running Pod(HPA が増やしても残る — ops/58 と同じ)
    k get pods -l "app=$1" --field-selector=status.phase=Running \
        --sort-by=.metadata.creationTimestamp -o jsonpath='{.items[0].metadata.name}' 2>/dev/null
}
limit() { k get pod "$1" -o jsonpath="{.spec.containers[0].resources.limits.$2}" 2>/dev/null; }

# Pod の中で — エントリーポイントと同じ入力、ファイルに書いたり接続したりするオプションだけ除く(単一引用符: 変数は Pod の中で展開される)
# ヒープ比率オプションは **Pod のエントリーポイント(PID 1 = sh -c "java …" のコマンドライン)** からそのまま読む — イメージごとに異なる(2026-11-28 から
# -XX:InitialRAMPercentage が加わった)。🐛 以前のプローブは MaxRAMPercentage だけを手で入れていたため、初期ヒープ = 最大ヒープのイメージでも '初期ヒープ 12M' と
# 見えた(実際の JVM は 384M — GC ログの Heap Initial Capacity)。コマンドラインになければ(古いイメージ・試験)以前どおり MaxRAMPercentage だけ。
# shellcheck disable=SC2016
PROBE='opts=""; for o in ${JAVA_OPTS:-}; do case "$o" in -Xlog*|-XX:StartFlightRecording*|-XX:FlightRecorderOptions*|-javaagent*|-agentlib*|-agentpath*|-XX:ErrorFile*|-XX:HeapDumpPath*|-XX:+HeapDumpOnOutOfMemoryError|-Xloggc*) ;; *) opts="$opts $o" ;; esac; done
heap=""; for o in $(tr "\000" " " < "${JVM_FACTS_ENTRYPOINT:-/proc/1/cmdline}" 2>/dev/null); do case "$o" in -XX:MaxRAMPercentage=*|-XX:InitialRAMPercentage=*|-XX:MinRAMPercentage=*) heap="$heap $o" ;; esac; done
[ -n "$heap" ] || heap="-XX:MaxRAMPercentage=\${JVM_MAX_RAM_PERCENTAGE:-25}"
eval "set -- $heap"
exec java "$@" $opts -XX:-CreateCoredumpOnCrash -XX:+PrintFlagsFinal -XshowSettings:system -version 2>&1'

flag() { awk -v n="$2" '$2 == n && $3 == "=" { print $4; exit }' "$1"; }
mib() { [[ "${1:-}" =~ ^[0-9]+$ ]] && echo "$(( $1 / 1048576 ))M" || echo "?"; }
setting() { sed -n "s/^ *$2: *//p" "$1" | head -1; }

rows=()
for s in "${SERVICES[@]}"; do
    p="$(pick "$s")"
    if [ -z "$p" ]; then rows+=("| $s | 파드 없음 | | | | | | | | | | | | | | |"); continue; fi
    node="$(k get pod "$p" -o jsonpath='{.spec.nodeName}' 2>/dev/null)"
    cpu="$(limit "$p" cpu)"; mem="$(limit "$p" memory)"
    raw="$OUT/raw/$s.txt"
    if ! k exec "$p" -- sh -c "$PROBE" > "$raw" 2>&1 || ! grep -q "MaxHeapSize" "$raw"; then
        rows+=("| $s | $p | ${node:-?} | ${cpu:-없음} / ${mem:-없음} | JVM 을 띄우지 못했다 — raw/$s.txt | | | | | | | | | | | |")
        continue
    fi
    gc="?"
    for g in UseSerialGC:Serial UseParallelGC:Parallel UseG1GC:G1 UseZGC:ZGC UseShenandoahGC:Shenandoah UseEpsilonGC:Epsilon; do
        [ "$(flag "$raw" "${g%%:*}")" = "true" ] && { gc="${g#*:}"; break; }
    done
    [ "$gc" = "ZGC" ] && [ "$(flag "$raw" ZGenerational)" = "true" ] && gc="ZGC(세대)"
    seen_cpu="$(setting "$raw" "Effective CPU Count")"
    # cgroup 指標がない所(コンテナの外など)では -XshowSettings:system が CPU 数を書かない — 明示した ActiveProcessorCount があればそれ
    if ! [[ "$seen_cpu" =~ ^[0-9]+$ ]]; then apc="$(flag "$raw" ActiveProcessorCount)"; [[ "$apc" =~ ^[1-9][0-9]*$ ]] && seen_cpu="$apc"; fi
    seen_mem="$(setting "$raw" "Memory Limit")"
    provider="$(setting "$raw" "Provider")"
    if [[ "$seen_cpu" =~ ^[0-9]+$ ]]; then fj=$(( seen_cpu > 1 ? seen_cpu - 1 : 1 )); else fj="?"; fi
    ver="$(sed -n 's/^.*version "\([^"]*\)".*$/\1/p' "$raw" | head -1)"
    rows+=("| $s | $p | ${node:-?} | ${cpu:-없음} / ${mem:-없음} | ${seen_cpu:-?} | ${seen_mem:-?} | ${provider:-?} | $gc | $(mib "$(flag "$raw" MaxHeapSize)") | $(mib "$(flag "$raw" InitialHeapSize)") | $(flag "$raw" ParallelGCThreads)/$(flag "$raw" ConcGCThreads) | $(flag "$raw" CICompilerCount) | $(mib "$(flag "$raw" ReservedCodeCacheSize)") | $(flag "$raw" UseCompressedOops) | $fj | ${ver:-?} |")
done

{
    echo "# JVM 사실 표 — $where 클러스터 · NS $NS · $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo
    echo "| 서비스 | 파드 | 노드 | 한도 CPU / 메모리 | 본 CPU | 본 메모리 | cgroup | GC | 최대 힙 | 첫 힙 | GC 스레드 병렬/동시 | JIT 스레드 | 코드 캐시 | 압축 oop | ForkJoin 병렬도 | JDK |"
    echo "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"
    printf '%s\n' "${rows[@]}"
    echo
    echo "읽는 법(docs/92 §2): **본 CPU < 2 면 GC 는 Serial** — 정지 동안 한 스레드가 전부 치운다(꼬리 지연, docs/91 §4-3). 최대 힙은"
    echo "메모리 한도 × MaxRAMPercentage(이미지 기본 50%). ForkJoin 병렬도는 parallelStream · CompletableFuture 기본 실행기의 폭이다 —"
    echo "1 이면 병렬이 아니다. 같은 한도 · 같은 옵션으로 띄운 두 번째 JVM 의 값이다(돌고 있는 JVM 과 같다고 본다 —"
    echo "GC 종류는 Prometheus 의 \`count by (service, gc) (jvm_gc_pause_seconds_count)\` 로 맞춰 볼 수 있다)."
} > "$OUT/jvm-facts.md"

cat "$OUT/jvm-facts.md"
echo
echo ">>> $OUT/jvm-facts.md · raw/<서비스>.txt"
