#!/usr/bin/env bash
# 運用アクション ⑤ — 観測スタック起動後の状態点検(docs/11 §1, docs/12 §3)
#
# 使い方: ./ops/05-check-observability.sh
#   PROM_URL=http://localhost:9090 AM_URL=http://localhost:9093
#   GRAFANA_URL=http://localhost:3001 JAEGER_URL=http://localhost:16686 OTELCOL_HEALTH_URL=http://localhost:13133
#   LOKI_URL=http://localhost:3100 ALLOY_URL=http://localhost:12345
set -euo pipefail

PROM_URL="${PROM_URL:-http://localhost:9090}"
AM_URL="${AM_URL:-http://localhost:9093}"
GRAFANA_URL="${GRAFANA_URL:-http://localhost:3001}"
JAEGER_URL="${JAEGER_URL:-http://localhost:16686}"
OTELCOL_HEALTH_URL="${OTELCOL_HEALTH_URL:-http://localhost:13133}"
LOKI_URL="${LOKI_URL:-http://localhost:3100}"
ALLOY_URL="${ALLOY_URL:-http://localhost:12345}"
fail=0
# ⚠️ 下の python3 -c の断片には f-string を使わない。外側がシングルクォートなので中では \" と書くことになるが、
#    f-string の式の中のバックスラッシュは Python 3.12 未満で SyntaxError になる(サーバーの python3 で実際に起きた)。

check() { # name, url
    if curl -sSf -o /dev/null --max-time 5 "$2"; then echo "OK   $1"; else echo "FAIL $1 ($2)"; fail=1; fi
}

echo "=== 컴포넌트 헬스 ==="
check "Prometheus"   "$PROM_URL/-/ready"
check "Alertmanager" "$AM_URL/-/ready"
check "Grafana"      "$GRAFANA_URL/api/health"
check "OTel Collector" "$OTELCOL_HEALTH_URL/"
check "Jaeger"       "$JAEGER_URL/api/services"
check "Loki"         "$LOKI_URL/ready"
check "Alloy"        "$ALLOY_URL/-/ready"

echo
echo "=== Prometheus 스크레이프 타깃 (down 이 있으면 해당 서비스/방화벽 확인) ==="
curl -sf "$PROM_URL/api/v1/targets" | python3 -c '
import json,sys
d=json.load(sys.stdin)
for t in d["data"]["activeTargets"]:
    svc=t["labels"].get("service", t["labels"].get("job","?"))
    print("  %-5s %-20s %s" % (t["health"], svc, t["scrapeUrl"]))' || { echo "  타깃 조회 실패"; fail=1; }

echo
echo "=== 서비스 지표 (운영: 클러스터 안 에이전트 → remote write, docs/63 §5) ==="
# エージェントが送ったものは上のターゲット一覧にない — up 時系列で見る。ノードの Prometheus が受信なしで起動していたら(oci 上書きなしで)
# エージェントの書き込みはすべて拒否される。
receiver="$(curl -sf "$PROM_URL/api/v1/status/flags" | python3 -c 'import json,sys; print(json.load(sys.stdin)["data"].get("web.enable-remote-write-receiver","?"))' 2>/dev/null || echo "?")"
agent=0
command -v kubectl >/dev/null 2>&1 && kubectl -n ecommerce get deploy metrics-agent >/dev/null 2>&1 && agent=1
if [ "$agent" = 1 ] && [ "$receiver" != "true" ]; then
    echo "FAIL 클러스터에 metrics-agent 가 있는데 Prometheus 의 remote write 수신이 꺼져 있다(receiver=$receiver)"
    echo "     → docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d prometheus"
    fail=1
else
    echo "  remote write 수신: $receiver · 클러스터 에이전트: $([ "$agent" = 1 ] && echo 있음 || echo 없음/확인 불가)"
fi
curl -sf "$PROM_URL/api/v1/query" --data-urlencode 'query=up{job="spring-actuator"}' | python3 -c '
import json,sys
r=json.load(sys.stdin)["data"]["result"]
if not r: print("  (spring-actuator 시계열 없음 — 경보 ServiceMetricsMissing)")
for x in sorted(r, key=lambda x: x["metric"].get("service","")):
    print("  %-5s %-22s %s" % ("up" if x["value"][1] == "1" else "down", x["metric"].get("service","?"), x["metric"].get("pod", x["metric"].get("instance",""))))' \
    || { echo "  서비스 지표 조회 실패"; fail=1; }

echo
echo "=== 로드된 경보 규칙 ==="
curl -sf "$PROM_URL/api/v1/rules" | python3 -c '
import json,sys
d=json.load(sys.stdin)
n=0
for g in d["data"]["groups"]:
    for r in g["rules"]:
        n+=1; print("  [%-8s] %s" % (r.get("state", "-"), r["name"]))
print("  총 %d개 규칙" % n)' || { echo "  규칙 조회 실패"; fail=1; }

echo
echo "=== Loki 에 들어온 서비스 로그 (docs/51 §4) ==="
# 空なら: k3s なら Alloy が /var/log/pods を読んでいるか(docker compose ... logs alloy)、
#              ローカルならサービスをモジュールディレクトリから起動したか(<モジュール>/logs/*.json)を見る。
curl -sf -G "$LOKI_URL/loki/api/v1/label/service/values" | python3 -c '
import json,sys
d=json.load(sys.stdin).get("data") or []
print("  " + (", ".join(d) if d else "아직 없음 — k3s: /var/log/pods/ecommerce_* 를 Alloy 가 읽는지, 로컬: <모듈>/logs/*.json 이 생기는지 확인"))' || { echo "  Loki 조회 실패"; fail=1; }

echo
echo "=== Loki 로그 경보 규칙 (docs/51 §4i) ==="
# 空なら: observability/loki-rules が /etc/loki/rules/fake にマウントされているか(compose)、loki-config.yml に
#              ruler ブロックがあるか。アラートの状態は inactive/pending/firing だ。
curl -sf "$LOKI_URL/prometheus/api/v1/rules" | python3 -c '
import json,sys
groups=(json.load(sys.stdin).get("data") or {}).get("groups") or []
rules=[(r.get("name"), r.get("state")) for g in groups for r in g.get("rules", [])]
for name, state in rules:
    print("  %-24s %s" % (name, state))
need={"ManualActionRequired","ProductSoldOut"}
missing=need-set(n for n,_ in rules)
if missing:
    print("  빠진 규칙: %s" % ", ".join(sorted(missing))); sys.exit(1)' || { echo "  Loki 경보 규칙이 없다 — ruler 설정·규칙 마운트를 확인"; fail=1; }

echo
echo "=== 추적 파이프라인 (docs/63) ==="
# サービス → Collector → Jaeger · span_metrics。どこか一か所が切れてもサービスはエラーなく動く — だからここで見る。
curl -sf "$JAEGER_URL/api/services" | python3 -c '
import json,sys
d=[s for s in (json.load(sys.stdin).get("data") or []) if s != "jaeger"]
print("  Jaeger 에 추적을 보낸 서비스: " + (", ".join(sorted(d)) if d else "아직 없음 — 서비스가 OTLP 로 보내는지(아래 파드 점검) 본다"))' || { echo "  Jaeger 조회 실패"; fail=1; }
# Collector が受け取った · 拒否した · 送り出せなかったスパン(直近 1 時間)。拒否は memory_limiter、失敗は Jaeger 側の問題だ。
for m in receiver_accepted receiver_refused exporter_send_failed; do
    curl -sf -G "$PROM_URL/api/v1/query" \
        --data-urlencode "query=sum(increase({__name__=~\"otelcol_${m}_spans(_total)?\"}[1h]))" \
        | M="$m" python3 -c '
import json,os,sys
r=json.load(sys.stdin)["data"]["result"]
print("  %-22s %8.0f  (지난 1시간)" % (os.environ["M"], float(r[0]["value"][1]) if r else 0))' \
        || { echo "  Collector 지표 조회 실패($m)"; fail=1; }
done
# テールサンプリング(docs/63 §5) — Jaeger に残したトレース / 捨てたトレース。エラー · 遅いリクエスト · 注文/決済/配送はすべて、残りは 10%。
curl -sf -G "$PROM_URL/api/v1/query" \
    --data-urlencode 'query=sum by (sampled) (increase({__name__=~"otelcol_processor_tail_sampling_global_count_traces_sampled(_total)?"}[1h]))' \
    | python3 -c '
import json,sys
r={x["metric"].get("sampled"): float(x["value"][1]) for x in json.load(sys.stdin)["data"]["result"]}
kept, dropped = r.get("true", 0), r.get("false", 0)
total = kept + dropped
print("  꼬리 샘플링            남김 %.0f / 버림 %.0f  (%s, 지난 1시간)" % (kept, dropped, ("%.0f%% 남김" % (100 * kept / total)) if total else "추적 없음"))' \
    || { echo "  꼬리 샘플링 지표 조회 실패"; fail=1; }
curl -sf -G "$PROM_URL/api/v1/query" --data-urlencode 'query=count(count by (service_name) (traces_span_metrics_calls_total))' \
    | python3 -c '
import json,sys
r=json.load(sys.stdin)["data"]["result"]
print("  span_metrics 가 있는 서비스 수: %s" % (r[0]["value"][1] if r else "0 — 추적이 아직 없거나 otel-span-metrics 타깃이 down"))' || true

echo
echo "=== k3s 파드 → 노드의 OTel Collector (docs/51 §4d, docs/63) ==="
# サービス Pod は OTEL_EXPORTER_OTLP_TRACES_ENDPOINT=http://<ノード IP>:4318/v1/traces でトレースを送る。ファイアウォールが
# 塞ぐとエラーなしに静かに捨てられるので、Pod の中から直接送ってみる — 空リクエスト({})はスパン 0 個なので保存されない。
# (GET は 405 なので使えない。)kubectl がなければ(ローカル PC)飛ばす。
if command -v kubectl >/dev/null 2>&1 && kubectl get ns ecommerce >/dev/null 2>&1; then
    NODE_IP=$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}')
    if kubectl -n ecommerce run otlp-probe --rm -i --restart=Never --quiet --image=busybox:1.36 \
            --command -- wget -q -T 5 -O /dev/null --header 'Content-Type: application/json' --post-data '{}' \
            "http://$NODE_IP:4318/v1/traces" >/dev/null 2>&1; then
        echo "OK   파드에서 http://$NODE_IP:4318/v1/traces 에 닿는다"
    else
        echo "FAIL 파드에서 http://$NODE_IP:4318 에 닿지 않는다 — otel-collector 가 떠 있는지, 호스트 방화벽이"
        echo "     파드 대역(k3s 기본 10.42.0.0/16)→4318 을 막는지 본다(docs/51 §4d). 옛 9411 규칙은 이제 필요 없다."
        fail=1
    fi
else
    echo "  (kubectl 이 없거나 ecommerce 네임스페이스가 없다 — 건너뜀)"
fi

echo
echo "=== 경보 전달 (Alertmanager → Discord, docs/22 §1) ==="
# 受信先アドレスのファイルがなくても Alertmanager は起動する — 送るたびに失敗するだけだ(🐛 本番 2026-09-24 ~ 10-20、配信 0 件)。
SECRET_DIR="${SECRET_DIR:-$(cd "$(dirname "$0")/.." && pwd)/observability/secrets}"
for f in webhook-url-critical webhook-url-warning; do
    if [ -s "$SECRET_DIR/$f" ] || sudo -n test -s "$SECRET_DIR/$f" 2>/dev/null; then
        echo "OK   $f 있음"
    else
        echo "FAIL $f 없음 — 경보가 아무 데도 가지 않는다 → sudo ./ops/17-configure-alert-receivers.sh"; fail=1
    fi
done
curl -sf "$AM_URL/metrics" | awk '/^alertmanager_notifications_(failed_)?total\{/ { split($1, a, "integration=\""); split(a[2], b, "\""); k = ($1 ~ /failed/ ? "실패" : "시도"); n[b[1] " " k] += $NF } END { for (x in n) if (n[x] > 0) printf "  %s %d\n", x, n[x] }' | sort || echo "  Alertmanager 지표 조회 실패"
# 判定は直近 15 分の失敗で — 上の数は再起動後の累積なので、アドレスファイルを作る前の失敗まで入っている(2026-10-20 本番)。
recent="$(curl -sf "$PROM_URL/api/v1/query" --data-urlencode 'query=sum(increase(alertmanager_notifications_failed_total[15m]))' \
    | python3 -c 'import json,sys; r=json.load(sys.stdin)["data"]["result"]; print(int(float(r[0]["value"][1])) if r else "-")' 2>/dev/null || echo "-")"
if [ "$recent" = "-" ]; then
    if ! curl -sf "$PROM_URL/api/v1/targets" | grep -q '"job":"alertmanager"'; then
        # 設定ファイルだけ変わっても compose の up -d はコンテナを作り直さない — 古い設定のまま動く(2026-10-20 本番)
        echo "FAIL Prometheus 에 alertmanager 작업이 없다 — 옛 설정으로 도는 중: docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d --force-recreate prometheus"; fail=1
    else
        echo "  (최근 15분 실패: alertmanager 지표가 아직 없다 — 긁기 시작한 지 얼마 안 됐다)"
    fi
elif [ "$recent" -gt 0 ]; then
    echo "FAIL 최근 15분 전달 실패 $recent 건 — docker logs alertmanager 2>&1 | grep 'Notify for alerts failed' | tail -3"; fail=1
else
    echo "OK   최근 15분 전달 실패 0"
fi

echo
if [ "$fail" = "0" ]; then
    echo "모든 점검 통과."
else
    echo "일부 점검 실패 — 위 FAIL 항목을 확인하세요"; exit 1
fi
