#!/usr/bin/env bash
# 運用アクション 58 — 負荷中の CPU プロファイル: 決めておいた負荷に達したらサービスごとに Pod 一つで CPU サンプルを取る (docs/83 §4)
#
# capacity-steps(2026-10-23)で catalog は成功 ~960 リクエスト/秒(Pod あたり ~300)、ゲートウェイは ~1,450(Pod あたり ~480)で CPU 1 コアに
# 張り付いた。もっと受けるにはリクエストあたりの CPU を減らす必要があるが、どこで使っているかは指標ではわからない — そこでその段階でサンプルを取る。
# async-profiler(itimer — コンテナで perf_events の権限なしで動く)を Pod の中にコピーして nohup で回し(kubectl exec の接続が
# 切れてもサンプルは続く)、終わったら collapsed を取ってきて表を三つ作る:
#   flat      — 最上位(葉)フレーム別のサンプル数
#   inclusive — サンプルごとに一回ずつ、そのスタックに含まれるメソッド別(どの呼び出しの下で時間が使われるか)
#   束        — サンプルを葉に最も近い既知の束(TLS・JSON・Netty・JDBC・Redis・GC・JIT …)に付けた合計
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   # 一度だけ: async-profiler をこのマシン(kubectl のあるホスト)に取得する — 実習ノードは amd64
#   curl -fsSL https://github.com/async-profiler/async-profiler/releases/download/v3.0/async-profiler-3.0-linux-x64.tar.gz | tar -xz -C /tmp
#
#   # capacity-steps を始める前でも直後でも — ゲートウェイが毎秒 900 リクエストを受ける瞬間(200 段階)から 20 秒後に 120 秒
#   PROM=http://<obs-vm>:9090 ./ops/58-cpu-profile.sh                       # 既定: catalog-service gateway-server
#   PROM=http://<obs-vm>:9090 WHEN=rps:gateway-server:1300 ./ops/58-cpu-profile.sh   # 300 段階(ゲートウェイ飽和)
#   WHEN=now SECS=60 ./ops/58-cpu-profile.sh catalog-service                  # すぐに
#
# 環境変数(既定値):
#   WHEN=rps:gateway-server:900   rps:<サービス>:<リクエスト/秒> — そのサービスが受けるリクエスト/秒(Prometheus、1 分 rate)を超えたら開始 / now — すぐに
#   PROM                          WHEN=rps なら必要(obs-vm の Prometheus)。PROM_ENV=demo
#   SECS=120  DELAY=20            サンプルの長さ・条件に達したあと待つ秒数(段階が切り替わった瞬間を避ける)
#   POLL=10  WAIT_MAX=1800        条件を見る間隔・最大待ち時間(秒)
#   EVENT=itimer  TOP=40          async-profiler のイベント・表ごとの行数
#   AP=/tmp/async-profiler-3.0-linux-x64   OUT=~/.ecommerce-msa/profiles/<UTC 時刻>   NS=ecommerce
#   KUBECTL=kubectl  CURL=curl    (テストが差し替える)
#
# 実習クラスタでのみ — Pod の中に実行ファイルを入れて JVM に接続する。このクラスタの APP_PUBLIC_URL が本番アドレスか空なら拒否する(ops/53 と同じ判定)。
# Pod はサービスごとに最も長く動いている Running Pod 一つ(HPA が増やしても残り、JIT が温まっている)。サンプル中にその Pod が再起動すると結果はない — 再起動回数も残す。
set -uo pipefail

KUBECTL="${KUBECTL:-kubectl}"
CURL="${CURL:-curl}"
NS="${NS:-ecommerce}"
WHEN="${WHEN:-rps:gateway-server:900}"
PROM="${PROM:-}"
PROM="${PROM%/api/v1/write}"
PROM_ENV="${PROM_ENV:-demo}"
SECS="${SECS:-120}"
DELAY="${DELAY:-20}"
POLL="${POLL:-10}"
WAIT_MAX="${WAIT_MAX:-1800}"
EVENT="${EVENT:-itimer}"
TOP="${TOP:-40}"
AP="${AP:-/tmp/async-profiler-3.0-linux-x64}"
OUT="${OUT:-$HOME/.ecommerce-msa/profiles/$(date -u +%Y%m%dT%H%M%SZ)}"

die() { echo "✗ $*" >&2; exit 1; }
now() { date -u '+%H:%M:%SZ'; }
k() { "$KUBECTL" -n "$NS" "$@"; }

SERVICES=("$@")
[ ${#SERVICES[@]} -gt 0 ] || SERVICES=(catalog-service gateway-server)
for s in "${SERVICES[@]}"; do [[ "$s" =~ ^[a-z][a-z0-9-]*$ ]] || die "서비스 이름은 영소문자 · 숫자 · - 만: $s"; done
for v in SECS DELAY POLL WAIT_MAX TOP; do [[ "${!v}" =~ ^[0-9]+$ ]] || die "$v 는 숫자만: ${!v}"; done
[[ "$EVENT" =~ ^[a-z]+$ ]] || die "EVENT 는 영소문자만: $EVENT"
[[ "$PROM_ENV" =~ ^[a-z0-9-]+$ ]] || die "PROM_ENV 는 영소문자 · 숫자 · - 만"

case "$WHEN" in
    now) ;;
    rps:*:*)
        WHEN_SVC="${WHEN#rps:}"; WHEN_SVC="${WHEN_SVC%%:*}"; WHEN_RPS="${WHEN##*:}"
        [[ "$WHEN_SVC" =~ ^[a-z][a-z0-9-]*$ && "$WHEN_RPS" =~ ^[0-9]+$ ]] || die "WHEN 은 rps:<서비스>:<요청/초> 또는 now: $WHEN"
        [ -n "$PROM" ] || die "WHEN=$WHEN 은 PROM(http://<obs-vm>:9090)이 필요하다 — 아니면 WHEN=now" ;;
    *) die "WHEN 은 rps:<서비스>:<요청/초> 또는 now: $WHEN" ;;
esac

# ── 実習クラスタか ─────────────────────────────────────────────────────
command -v "$KUBECTL" >/dev/null 2>&1 || die "kubectl 이 필요하다 — kubectl 이 있는 호스트에서 돌린다(loadgen 에는 없다)"
url="$(k get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null)" \
    || die "ecommerce-config 를 읽지 못했다 — kubectl 컨텍스트가 실습 클러스터인지"
case "$url" in
    *ysyproject.com*) die "운영 클러스터다(APP_PUBLIC_URL=$url) — 파드에 프로파일러를 넣지 않는다" ;;
    "") die "APP_PUBLIC_URL 이 비어 있다 — 실습 클러스터(데모 오버레이)인지 확인할 수 없다" ;;
esac

[ -x "$AP/bin/asprof" ] && [ -f "$AP/lib/libasyncProfiler.so" ] || die "async-profiler 가 없다: $AP — 받기:
    curl -fsSL https://github.com/async-profiler/async-profiler/releases/download/v3.0/async-profiler-3.0-linux-x64.tar.gz | tar -xz -C /tmp"
mkdir -p "$OUT" || die "결과 폴더를 만들지 못했다: $OUT"

# ── Pod の選択・プロファイラの投入 ─────────────────────────────────────
pick() {   # 最も古い Running Pod
    k get pods -l "app=$1" --field-selector=status.phase=Running \
        --sort-by=.metadata.creationTimestamp -o jsonpath='{.items[0].metadata.name}' 2>/dev/null
}
restarts() { k get pod "$1" -o jsonpath='{.status.containerStatuses[0].restartCount}' 2>/dev/null; }
node_of() { k get pod "$1" -o jsonpath='{.spec.nodeName}' 2>/dev/null; }
java_pid() {
    k exec "$1" -- sh -c 'for p in /proc/[0-9]*; do case "$(readlink $p/exe 2>/dev/null)" in */java) echo "${p#/proc/}";; esac; done' 2>/dev/null | head -1
}

declare -A POD JPID
for s in "${SERVICES[@]}"; do
    p="$(pick "$s")"; [ -n "$p" ] || die "$s: Running 파드가 없다(-l app=$s)"
    if ! k exec "$p" -- test -x /tmp/ap/bin/asprof 2>/dev/null; then
        k cp "$AP" "$p:/tmp/ap" >/dev/null 2>&1 || die "$s: 프로파일러를 $p 에 복사하지 못했다"
        k exec "$p" -- chmod -R u+x /tmp/ap/bin /tmp/ap/lib >/dev/null 2>&1
    fi
    j="$(java_pid "$p")"; [[ "$j" =~ ^[0-9]+$ ]] || die "$s: $p 에서 java PID 를 찾지 못했다"
    # 接続できるか 3 秒だけ — サンプル時に初めて失敗するとその瞬間を逃す
    k exec "$p" -- /tmp/ap/bin/asprof -e "$EVENT" -d 3 -o flat=3 "$j" >/dev/null 2>&1 \
        || die "$s: $p 의 JVM 에 붙지 못했다(asprof -e $EVENT) — EVENT=cpu 는 perf_events 권한이 있어야 한다"
    POD[$s]="$p"; JPID[$s]="$j"
    echo "  $s: $p ($(node_of "$p"), java $j, 재시작 $(restarts "$p"))"
done
echo "프로파일러 준비됨 — 결과: $OUT"

# ── 条件を待つ ─────────────────────────────────────────────────────────
rps() {   # rps <サービス> → 整数のリクエスト/秒(読めなければ失敗)
    "$CURL" -fsS --max-time 10 -G "$PROM/api/v1/query" --data-urlencode \
        "query=sum(rate(http_server_requests_seconds_count{environment=\"$PROM_ENV\",service=\"$1\"}[1m]))" 2>/dev/null \
      | python3 -I -c '
import json, sys
r = json.load(sys.stdin)
v = r["data"]["result"] if r.get("status") == "success" else []
if not v:
    sys.exit(1)
print(int(float(v[0]["value"][1])))'
}
START_NOTE="now"
if [ "$WHEN" != now ]; then
    echo "$(now) 기다린다: $WHEN_SVC > ${WHEN_RPS}/초 (최대 ${WAIT_MAX}초, ${POLL}초마다)"
    waited=0; r=0
    while :; do
        r="$(rps "$WHEN_SVC")" || r=0
        [ "$r" -gt "$WHEN_RPS" ] && break
        [ "$waited" -ge "$WAIT_MAX" ] && die "조건에 닿지 않았다($WHEN_SVC 마지막 ${r}/초) — 측정이 도는지 · PROM 이 맞는지"
        sleep "$POLL"; waited=$((waited + POLL))
    done
    START_NOTE="$WHEN_SVC ${r}/초"
    echo "$(now) $START_NOTE — ${DELAY}초 뒤 ${SECS}초 표본"
fi
sleep "$DELAY"

# ── サンプル — Pod の中で切り離して ───────────────────────────────────
declare -A R0
for s in "${SERVICES[@]}"; do
    p="${POD[$s]}"; R0[$s]="$(restarts "$p")"
    k exec "$p" -- sh -c "rm -f /tmp/prof-$s.collapsed; nohup /tmp/ap/bin/asprof -e $EVENT -d $SECS -o collapsed -f /tmp/prof-$s.collapsed ${JPID[$s]} >/tmp/prof-$s.log 2>&1 &" \
        || echo "  ✗ $s: 표본을 시작하지 못했다"
done
STARTED="$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
sleep $((SECS + 10))
END_NOTE=""
[ "$WHEN" != now ] && END_NOTE="$WHEN_SVC $(rps "$WHEN_SVC" || echo '?')/초"

# ── 取得・表 ───────────────────────────────────────────────────────────
summarize() {   # summarize <collapsed> <TOP> → flat・inclusive・束
    python3 -I - "$1" "$2" <<'PY'
import collections, re, sys
path, top = sys.argv[1], int(sys.argv[2])
flat, incl, cat, tot = collections.Counter(), collections.Counter(), collections.Counter(), 0
# 葉に最も近いものから — 最初に合う束にサンプルを付ける(ライブラリの内側・JDK・JVM ネイティブの葉も呼んだ側の束へ)
# GC・JIT は JVM の C++ フレーム(`Klass::method`)でだけ見る — Java クラス名に Mark・Compile が入っていても引っ掛からないように。
CATS = [
    ("GC", r"^(G1|Serial|Parallel|PS|Z[A-Z]|Shenandoah|GC|Gen|Young|Tenured|DefNew)\w*::|^\w*(Mark|Evacuat|Compact|Scavenge)\w*::"),
    ("JIT", r"^(CompileBroker|C2Compiler|C1Compiler|Compilation|Compile|Phase\w*|Matcher|Parse|ciEnv|LinearScan|GraphBuilder)\w*::"),
    ("TLS · 암호", r"^(sun\.security\.ssl|javax\.crypto|com\.sun\.crypto|sun\.security\.(ec|rsa|provider)|io\.netty\.handler\.ssl|org\.bouncycastle)"),
    ("JSON", r"^(com\.fasterxml\.jackson)"),
    ("로그", r"^(ch\.qos\.logback|org\.apache\.logging|org\.slf4j)"),
    ("관측(지표 · 추적)", r"^(io\.micrometer|io\.opentelemetry|brave\.|zipkin2)"),
    ("JDBC · 풀", r"^(org\.postgresql|com\.zaxxer\.hikari)"),
    ("JPA · Hibernate", r"^(org\.hibernate|jakarta\.persistence)"),
    ("Redis", r"^(io\.lettuce|org\.springframework\.data\.redis|redis\.clients)"),
    ("JWT", r"^(io\.jsonwebtoken|com\.nimbusds|org\.springframework\.security\.oauth2)"),
    ("Spring Cloud Gateway · 회복력", r"^(org\.springframework\.cloud\.gateway|io\.github\.resilience4j|org\.springframework\.cloud\.client)"),
    ("Netty · Reactor", r"^(io\.netty|reactor\.)"),
    ("Tomcat", r"^(org\.apache\.(coyote|catalina|tomcat))"),
    ("Spring", r"^(org\.springframework)"),
    ("앱", r"^(com\.project)"),
    ("JDK", r"^(java\.|javax\.|jdk\.|sun\.)"),
]
CATS = [(n, re.compile(p)) for n, p in CATS]
def norm(f):
    # async-profiler の Java フレームは `java/lang/String.equals` — ドットに変えてパッケージで束ねる。付く印(_[j]・_[i]・_[k])は外す。
    f = re.sub(r"_\[[a-z0-9]\]$", "", f)
    return f.replace("/", ".") if "::" not in f else f
for line in open(path, encoding="utf-8", errors="replace"):
    stack, _, n = line.rstrip("\n").rpartition(" ")
    if not n.isdigit() or not stack:
        continue
    n = int(n); tot += n
    frames = [norm(f) for f in stack.split(";")]
    flat[frames[-1]] += n
    for f in set(frames):
        incl[f] += n
    # JDK フレーム(String・HashMap …)は飛ばして呼んだ側の束へ — 他の束が一つもないときだけ JDK
    seen_jdk = False
    for f in reversed(frames):
        name = next((c for c, rx in CATS if rx.search(f)), None)
        if name == "JDK":
            seen_jdk = True
        elif name:
            cat[name] += n
            break
    else:
        cat["JDK" if seen_jdk else "그 밖(네이티브 · 커널)"] += n
if not tot:
    print("표본 0"); sys.exit(1)
pct = lambda n: f"{n:8d} {100 * n / tot:6.2f}%"
print(f"표본 {tot}\n\n== 묶음 — 잎에서 가장 가까운 아는 묶음")
for c, n in cat.most_common():
    print(f"{pct(n)}  {c}")
print(f"\n== flat — 맨 위(잎) 프레임, 위 {top}")
for f, n in flat.most_common(top):
    print(f"{pct(n)}  {f}")
print(f"\n== inclusive — 그 메서드가 스택에 있던 표본, 위 {top}(스레드 · 루프의 뿌리는 거의 100%)")
for f, n in incl.most_common(top):
    print(f"{pct(n)}  {f}")
PY
}

{
    echo "started_utc=$STARTED"; echo "secs=$SECS"; echo "event=$EVENT"; echo "when=$WHEN"
    echo "load_start=$START_NOTE"; [ -n "$END_NOTE" ] && echo "load_end=$END_NOTE"
} > "$OUT/meta.txt"

fail=0
for s in "${SERVICES[@]}"; do
    p="${POD[$s]}"; r1="$(restarts "$p")"
    echo "$s pod=$p node=$(node_of "$p") restarts_before=${R0[$s]} restarts_after=$r1" >> "$OUT/meta.txt"
    # kubectl cp は元がなくても 0 を返す — 古い結果が残らないよう先に消し、Pod の中のファイルから見る
    rm -f "$OUT/$s.collapsed" "$OUT/$s.txt"
    if ! k exec "$p" -- test -s "/tmp/prof-$s.collapsed" 2>/dev/null; then
        echo "  ✗ $s: 파드 안에 결과가 없다(재시작 ${R0[$s]} → $r1 — 다시 떴으면 /tmp 가 비었다). 프로파일러 로그:"
        k exec "$p" -- cat "/tmp/prof-$s.log" 2>/dev/null | tail -5 | sed 's/^/      /'
        fail=1; continue
    fi
    if k cp "$p:/tmp/prof-$s.collapsed" "$OUT/$s.collapsed" >/dev/null 2>&1 && [ -s "$OUT/$s.collapsed" ] \
        && summarize "$OUT/$s.collapsed" "$TOP" > "$OUT/$s.txt"; then
        echo "  ✓ $s: $(head -1 "$OUT/$s.txt") → $OUT/$s.txt"
        sed -n '/^== 묶음/,/^$/p' "$OUT/$s.txt" | sed 's/^/      /'
    else
        echo "  ✗ $s: 결과를 가져오거나 읽지 못했다"; fail=1
    fi
done
echo "$(now) 끝 — $OUT (meta.txt · <서비스>.txt · <서비스>.collapsed)"
[ -n "$END_NOTE" ] && echo "  부하: 시작 $START_NOTE · 끝 $END_NOTE"
exit "$fail"
