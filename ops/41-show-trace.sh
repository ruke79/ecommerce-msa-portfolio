#!/usr/bin/env bash
# 運用アクション ㊶ — トレース 1 つをターミナルに木として描く (docs/63 §3)
#
# ブラウザなしで「注文 1 件がサービス · Kafka をどう渡ったか」を見る。ruke79/kafka の test/show-trace.sh を
# このリポジトリに移した — あちらではリトライの梯子(5s · 30s 待ち)がスパン間の隙間として見え、こちらではアウトボックス
# リレーの遅延とサーガの往復(order → pay → order → delivery)がそう見える。
#
# 使い方:
#   ./ops/41-show-trace.sh                     # gateway-server の最新のトレース
#   ./ops/41-show-trace.sh --longest           # スパンが最も多いもの — 大抵は注文 · 決済サーガ
#   ./ops/41-show-trace.sh --errors            # エラーが出たトレースのうち最新のもの
#   ./ops/41-show-trace.sh 4bf92f3577b34da6a3ce929d0e0e4736   # ログ行の traceId で直接
#   SERVICE=order-service LOOKBACK=6h ./ops/41-show-trace.sh --longest
#
# サーバーでは Jaeger がループバック(127.0.0.1:16686)にだけ開いているので、そのサーバーで動かす。自分の PC で見るには
#   ssh -L 16686:localhost:16686 <サーバー>   を開いておいてここで動かす。
set -euo pipefail

JAEGER="${JAEGER:-http://localhost:16686}"
SERVICE="${SERVICE:-gateway-server}"
LOOKBACK="${LOOKBACK:-1h}"
PICK=newest
TRACE_ID=""
case "${1:-}" in
    --longest) PICK=longest ;;
    --errors)  PICK=errors ;;
    -h|--help) sed -n '2,17p' "$0"; exit 0 ;;
    "")        ;;
    *)
        # ログの traceId(32 桁の 16 進数。旧 Brave のログは 16 桁)
        if [[ "$1" =~ ^[0-9a-f]{16,32}$ ]]; then TRACE_ID="$1"; else echo "알 수 없는 인자: $1 (--help)"; exit 2; fi ;;
esac

if [ -n "$TRACE_ID" ]; then
    URL="$JAEGER/api/traces/$TRACE_ID"
elif [ "$PICK" = errors ]; then
    URL="$JAEGER/api/traces?service=$SERVICE&limit=20&lookback=$LOOKBACK&tags=%7B%22error%22%3A%22true%22%7D"
else
    URL="$JAEGER/api/traces?service=$SERVICE&limit=20&lookback=$LOOKBACK"
fi

if ! BODY=$(curl -fsS --max-time 10 "$URL" 2>/dev/null); then
    echo "Jaeger 에서 가져오지 못했다: $URL"
    echo "  Jaeger 가 떠 있는지(./ops/05-check-observability.sh) 본다. id 로 찾았는데 없다면: 빠르고 정상인 둘러보기 요청은"
    echo "  꼬리 샘플링이 10% 만 남긴다(오류 · 느린 요청 · 주문/결제/배송은 모두 남는다), 보관은 7일이다(docs/63 §5)."
    exit 1
fi

PICK="$PICK" python3 -c '
import json, os, sys

traces = json.load(sys.stdin).get("data") or []
if not traces:
    print("추적이 아직 없다 — 그 서비스로 요청을 한 번 보내고 다시 본다(샘플링: TRACING_SAMPLING_PROBABILITY)")
    raise SystemExit

pick = os.environ["PICK"]
if pick == "longest":
    trace = max(traces, key=lambda t: len(t["spans"]))
else:
    trace = max(traces, key=lambda t: min(s["startTime"] for s in t["spans"]))

names = {k: v["serviceName"] for k, v in trace["processes"].items()}
spans = {s["spanID"]: s for s in trace["spans"]}
start = min(s["startTime"] for s in trace["spans"])

def tag(span, key):
    for t in span.get("tags", []):
        if t["key"] == key:
            return t["value"]
    return None

children, roots = {}, []
for span in trace["spans"]:
    parents = [r["spanID"] for r in span.get("references", []) if r["refType"] == "CHILD_OF"]
    if parents and parents[0] in spans:
        children.setdefault(parents[0], []).append(span)
    else:
        roots.append(span)

def show(span, depth=0):
    at = (span["startTime"] - start) / 1000.0
    took = span["duration"] / 1000.0
    err = tag(span, "error") in (True, "true") or tag(span, "otel.status_code") == "ERROR"
    mark = "✗" if err else " "
    name = ("  " * depth + span["operationName"])[:52]
    # 開始時刻の差が肝心だ: 親が終わってだいぶ後に始まった子はアウトボックスリレー · Kafka を渡ったもので、
    # その隙間が「その間何もしなかった」である。
    print("%s %-16s %-52s +%8.0fms %9.1fms" % (mark, names[span["processID"]][:16], name, at, took))
    for child in sorted(children.get(span["spanID"], []), key=lambda s: s["startTime"]):
        show(child, depth + 1)

services = sorted(set(names[s["processID"]] for s in trace["spans"]))
print("trace %s  스팬 %d개  서비스 %s" % (trace["traceID"], len(trace["spans"]), ", ".join(services)))
print("  %-16s %-52s %10s %11s" % ("service", "span", "at", "took"))
for root in sorted(roots, key=lambda s: s["startTime"]):
    show(root)
' <<<"$BODY"
