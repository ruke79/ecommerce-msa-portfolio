#!/usr/bin/env bash
# 運用アクション ⑭ — ローカル負荷ハーネス
#
# 何を測れて何は測れないか(docs/19 §1):
#   ✅ 応答コードの分布 — 負荷が上がるとき 5xx/429 がいつ出るか
#   ✅ エラー率の**変曲点** — 並行数 N で壊れ始めるか(コネクションプール枯渇などの構造的限界)
#   ✅ 回帰 — 同じマシンでコードの前後を比べれば相対変化は有効だ
#   ❌ 絶対的な遅延/スループット — ハードウェア · ネットワーク · データ量が本番と違う。本番の数値として使わないこと。
#
# このスクリプトがあえて curl ベースなのは、k6/JMeter のインストールを前提にしないためだ。
# 精密な計測が必要なら k6 に移すが、「何を見るか」はここと同じだ。
#
# 使い方:
#   GATEWAY=https://localhost:8000 ./ops/14-load-test.sh
#   CONCURRENCY="1 5 10 20 50" DURATION=15 ./ops/14-load-test.sh   # 並行数スイープ
#   PATHS="/catalog-service/api/category/categories" ./ops/14-load-test.sh
#   INSECURE=0                                                     # 実証明書の環境
set -uo pipefail

GATEWAY="${GATEWAY:-https://localhost:8000}"
CONCURRENCY="${CONCURRENCY:-1 5 10 20 40}"
DURATION="${DURATION:-10}"          # 段階ごとの秒数
PATHS="${PATHS:-/catalog-service/api/category/categories}"
OUT="${OUT:-./load-results}"
CURL=(curl -sS --max-time 20 -o /dev/null -H 'X-Synthetic: ops')   # 指標で客と分ける(docs/118)
[ "${INSECURE:-1}" = "1" ] && CURL+=(-k)

command -v curl >/dev/null || { echo "ERROR: curl が必要" >&2; exit 1; }
mkdir -p "$OUT"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
REPORT="$OUT/load-$STAMP.tsv"

printf '同時実行数\tリクエスト\t2xx\t4xx\t429\t5xx\tエラー\tp50(ms)\tp95(ms)\tp99(ms)\tRPS\n' > "$REPORT"

echo ">>> 対象: $GATEWAY$PATHS"
echo ">>> 段階あたり ${DURATION} 秒、同時実行数: $CONCURRENCY"
echo ">>> ⚠️ 絶対値はこのマシンでのみ有効だ。比較用にだけ使うこと。"
echo

worker() {
    # 1 つのワーカーが DURATION 秒のあいだ繰り返しリクエストし、'code time_total' を記録する
    local out="$1" endpoint="$2" deadline
    deadline=$(( $(date +%s) + DURATION ))
    while [ "$(date +%s)" -lt "$deadline" ]; do
        "${CURL[@]}" -w '%{http_code} %{time_total}\n' "$GATEWAY$endpoint" 2>/dev/null >> "$out" \
            || echo "000 0" >> "$out"
    done
}

for endpoint in $PATHS; do
    for c in $CONCURRENCY; do
        raw="$(mktemp)"
        pids=""
        for _ in $(seq 1 "$c"); do
            worker "$raw" "$endpoint" & pids="$pids $!"
        done
        for p in $pids; do wait "$p"; done

        python3 - "$raw" "$c" "$DURATION" "$REPORT" <<'PY'
import sys
raw, conc, dur, report = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
codes, times = [], []
for line in open(raw):
    parts = line.split()
    if len(parts) != 2:
        continue
    codes.append(parts[0])
    try:
        times.append(float(parts[1]) * 1000)
    except ValueError:
        pass
n = len(codes)
if n == 0:
    print(f"  同時実行数 {conc:>3}: 応答なし — ゲートウェイが起動しているか確認")
    sys.exit()
times.sort()
def pct(p):
    return times[min(int(len(times) * p / 100), len(times) - 1)] if times else 0.0
b = lambda pref: sum(1 for c in codes if c.startswith(pref))
c2, c4, c5 = b('2'), b('4'), b('5')
c429 = sum(1 for c in codes if c == '429')
err = sum(1 for c in codes if c == '000')
rps = n / dur
row = f"{conc}\t{n}\t{c2}\t{c4}\t{c429}\t{c5}\t{err}\t{pct(50):.0f}\t{pct(95):.0f}\t{pct(99):.0f}\t{rps:.1f}"
open(report, 'a').write(row + "\n")
# 429 はレートリミッターが**働いているという合図**だ — 失敗には数えない。
flag = ''
if c5 or err:
    flag = '  ⚠️ 5xx/無応答発生 — ここが構造的な限界かもしれない'
print(f"  同時実行数 {conc:>3}: {n:>5}req  2xx={c2:<5} 429={c429:<5} 5xx={c5:<4} 無応答={err:<4}"
      f"  p50={pct(50):>5.0f}ms p95={pct(95):>6.0f}ms p99={pct(99):>6.0f}ms  {rps:>6.1f}rps{flag}")
PY
        rm -f "$raw"
    done
done

echo
echo ">>> 結果: $REPORT"
cat <<'NEXT'

>>> 読み方:
  · 429 は正常 — レートリミッターが動作しているという意味だ(ops/06 が検証するその動作)。
  · 5xx / 無応答が特定の同時実行数で急に現れたら**構造的な限界**だ。順番に疑うこと:
      1. DB コネクションプール枯渇 — ログの 'Connection is not available, request timed out'
         (プールサイズは各サービスの application-local.yml の hikari.maximum-pool-size)
      2. サーキットブレーカー開放 — /actuator/metrics/resilience4j.circuitbreaker.state
      3. スレッドプール飽和 — /actuator/metrics/tomcat.threads.busy
  · p99 が同時実行数に**線形に**増えるならキューイングだ。階段状に跳ねるならタイムアウト/リトライだ。
  · 絶対値は本番に移植できない。コード変更の前後を**同じマシンで**比較するときだけ使うこと。
NEXT
