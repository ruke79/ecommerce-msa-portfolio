#!/usr/bin/env bash
# 運用アクション 61 — 平時の GC 基準値: Prometheus からサービスごとに数日間の GC を一つの表に(docs/91 §4-3 · docs/92 F-6)
#
# ops/60(JVM が選んだもの — ポッド内に JVM をもう一つ立ち上げる)の対である。このスクリプトは **Prometheus を読むだけ** — ポッド · クラスタに
# 何もしないので本番ノードでそのまま回す(観測ポートは公開しない — ノード内で PROM=http://localhost:9090)。
# 指標は Spring Boot(Micrometer)が元から出すものなので、イメージに関係なく今の本番に溜まっている。
#
# なぜ窓(WINDOW)か: jvm_gc_overhead は「直近 5 分のうち GC 停止の割合」なので、一度取った値は平時ではない。数日の平均 · 最大を見る。
# 窓は本番 Prometheus の保持(15 日)以内でなければならない — 既定 7d、最大 14d。
#
# 表の列: サービス · ポッド(現在) · GC(gc ラベル → Serial · G1 · Parallel · ZGC — ポッドごとに違えば「混在」) · 最大ヒープ · GC 負担 平均 / 最大 ·
#          GC 停止 最大 · ポッドあたり GC 回数/分 · ポッドあたり割り当て MB/s · リクエストあたり割り当て KB · GC 後ヒープ最大(長寿命領域) · 注目点
# 結果: OUT/gc-baseline.md(表 + 読み方) · OUT/raw/<列>.json(Prometheus の応答そのまま)
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   PROM=http://localhost:9090 ./ops/61-gc-baseline.sh                 # 本番ノードで — 直近 7 日
#   PROM=http://localhost:9090 WINDOW=24h ./ops/61-gc-baseline.sh      # 直近 1 日
#   PROM=$PROM MATCH='environment="demo"' ./ops/61-gc-baseline.sh      # 実習(デモ)の指標
#
# 環境変数(既定値): PROM(必須)  WINDOW=7d(1h ~ 14d)  MATCH='job="spring-actuator"'(ラベル="値" 一つ — ops/53 の PROM_MATCH と同じ)
#                    OUT=~/.ecommerce-msa/gc-baseline/<UTC 時刻>  CURL=curl(テストが差し替える)
set -euo pipefail

die() { echo "✖ $*" >&2; exit 1; }

PROM="${PROM:-}"
WINDOW="${WINDOW:-7d}"
MATCH="${MATCH:-job=\"spring-actuator\"}"
OUT="${OUT:-$HOME/.ecommerce-msa/gc-baseline/$(date -u +%Y%m%dT%H%M%SZ)}"
CURL="${CURL:-curl}"

[ -n "$PROM" ] || die "PROM が必要だ — 本番ノードでは PROM=http://localhost:9090 (観測ポートは外に開けない)"
[[ "$PROM" =~ ^https?://[A-Za-z0-9.:_-]+/?$ ]] || die "PROM は http(s)://ホスト[:ポート] のみ: $PROM"
[[ "$MATCH" =~ ^[a-z_]+=\"[a-z0-9_.-]+\"$ ]] || die "MATCH はラベル=\"値\" 一つ(例 job=\"spring-actuator\")"
[[ "$WINDOW" =~ ^([1-9][0-9]*)([hd])$ ]] || die "WINDOW は数字 + h|d (例 24h · 7d)"
n="${BASH_REMATCH[1]}"; unit="${BASH_REMATCH[2]}"
if [ "$unit" = "d" ]; then hours=$(( n * 24 )); else hours="$n"; fi
[ "$hours" -le 336 ] || die "WINDOW は 14d まで — 本番 Prometheus の保持が 15 日なので、それより長いと前の部分が空になり平均がずれる(docs/91 §2-4)"
PROM="${PROM%/}"
sel="$MATCH"

"$CURL" -fsS --max-time 10 "$PROM/-/ready" >/dev/null 2>&1 || die "Prometheus($PROM)が応答しない — 本番ノードで localhost:9090 か確認する"
mkdir -p "$OUT/raw" || die "結果フォルダを作れなかった: $OUT"

# 列名 | PromQL — すべてその瞬間(now)の即時クエリ、窓は [WINDOW]
QUERIES=(
  "pods|count by (service) (up{$sel} == 1)"
  "gctype|count by (service, gc) (jvm_gc_pause_seconds_count{$sel})"
  "heap|max by (service) (sum without (id) (jvm_memory_max_bytes{$sel,area=\"heap\"} > 0))"
  "gc_avg|max by (service) (avg_over_time(jvm_gc_overhead{$sel}[$WINDOW]))"
  "gc_max|max by (service) (max_over_time(jvm_gc_overhead{$sel}[$WINDOW]))"
  "pause_max|max by (service) (max_over_time(jvm_gc_pause_seconds_max{$sel}[$WINDOW]))"
  "gc_per_min|sum by (service) (rate(jvm_gc_pause_seconds_count{$sel}[$WINDOW])) * 60"
  "alloc|sum by (service) (rate(jvm_gc_memory_allocated_bytes_total{$sel}[$WINDOW]))"
  "rps|sum by (service) (rate(http_server_requests_seconds_count{$sel}[$WINDOW]))"
  "oldgen|max by (service) (max_over_time(jvm_memory_usage_after_gc{$sel,area=\"heap\",pool=\"long-lived\"}[$WINDOW]))"
)
for q in "${QUERIES[@]}"; do
    key="${q%%|*}"
    "$CURL" -fsS --max-time 30 -G "$PROM/api/v1/query" --data-urlencode "query=${q#*|}" > "$OUT/raw/$key.json" 2>/dev/null \
        || echo '{"status":"error"}' > "$OUT/raw/$key.json"
done

rc=0
python3 -I - "$OUT" "$WINDOW" "$MATCH" "$PROM" <<'PY' || rc=$?
import json, sys, datetime
out, window, match, prom = sys.argv[1:5]
KIND = (("G1 ", "G1"), ("Copy", "Serial"), ("MarkSweepCompact", "Serial"), ("PS ", "Parallel"), ("ZGC", "ZGC"), ("Shenandoah", "Shenandoah"))
srv, failed = {}, []
for key in ("pods", "gctype", "heap", "gc_avg", "gc_max", "pause_max", "gc_per_min", "alloc", "rps", "oldgen"):
    try:
        body = json.load(open(f"{out}/raw/{key}.json", encoding="utf-8"))
        res = body["data"]["result"] if body.get("status") == "success" else None
    except Exception:
        res = None
    if res is None:
        failed.append(key)
        continue
    for x in res:
        name = x["metric"].get("service", "?")
        if key == "gctype":
            gc = x["metric"].get("gc", "")
            kind = next((k for p, k in KIND if gc.startswith(p)), gc or "?")
            kinds = srv.setdefault(name, {}).setdefault("kinds", [])
            if kind not in kinds:
                kinds.append(kind)
            continue
        v = float(x["value"][1])
        if v == v:   # NaN は捨てる
            srv.setdefault(name, {})[key] = v

f = lambda v, fmt: (fmt % v) if v is not None else "-"
rows = []
for name in sorted(srv):
    v = srv[name]
    pods = v.get("pods")
    kinds = v.get("kinds") or []
    gc = kinds[0] if len(kinds) == 1 else ("混在: " + " · ".join(kinds) if kinds else "-")
    per_pod = lambda k: v[k] / pods if v.get(k) is not None and pods else None
    alloc_pod = per_pod("alloc")
    per_req = v["alloc"] / v["rps"] / 1024 if v.get("alloc") is not None and v.get("rps") else None
    note = []
    if len(kinds) > 1:
        note.append("Pod ごとに GC が違う — 上限 · JAVA_OPTS を見る(ops/60)")
    if (v.get("gc_max") or 0) >= 0.10:
        note.append(f"GC 負担 最大 {v['gc_max']:.0%} — 警報の閾値(10%)以上だったときがある")
    if (v.get("oldgen") or 0) >= 0.9:
        note.append(f"GC 後ヒープ {v['oldgen']:.0%} — ヒープが小さいか長生きするオブジェクトが多い")
    if (v.get("pause_max") or 0) >= 0.5:
        note.append(f"停止 最大 {v['pause_max'] * 1000:.0f}ms — そのまま裾の遅延")
    rows.append(f"| {name} | {f(pods, '%.0f')} | {gc} | {f(v['heap'] / 1048576 if v.get('heap') else None, '%.0fM')} | "
                f"{f(v['gc_avg'] * 100 if v.get('gc_avg') is not None else None, '%.2f%%')} | "
                f"{f(v['gc_max'] * 100 if v.get('gc_max') is not None else None, '%.1f%%')} | "
                f"{f(v['pause_max'] * 1000 if v.get('pause_max') is not None else None, '%.0f')} | "
                f"{f(per_pod('gc_per_min'), '%.2f')} | {f(alloc_pod / 1048576 if alloc_pod is not None else None, '%.2f')} | "
                f"{f(per_req, '%.0f')} | {f(v['oldgen'] * 100 if v.get('oldgen') is not None else None, '%.0f%%')} | "
                f"{' · '.join(note) or '-'} |")

now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
lines = [f"# 平常時 GC 基準値 — 過去 {window} · {match} · {now}", "",
         f"- Prometheus `{prom}` · クエリ失敗: {', '.join(failed) if failed else 'なし'}", "",
         "| サービス | Pod(現在) | GC | 最大ヒープ | GC 負担 平均 | GC 負担 最大 | GC 停止 最大 ms | Pod あたり GC 回数/分 | Pod あたり割り当て MB/s | 要求あたり割り当て KB | GC 後ヒープ 最大 | 注目点 |",
         "|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---|"]
lines += rows or ["| (指標なし — MATCH とサービス指標を確認する) | | | | | | | | | | | |"]
lines += ["",
          "読み方(docs/91 §4-3): GC 負担は JVM の直近 5 分のうち GC 停止の割合(jvm_gc_overhead)を窓全体で平均 · 最大した値だ — 平均が平常時、",
          "最大はその窓で最も悪かった 5 分だ。要求あたり割り当て = 割り当て速度 ÷ http 要求/秒(Kafka · スケジュール処理の割り当ても混じる — 要求の少ないサービスは大きく出る)。",
          "GC 後ヒープは長生き領域が GC を終えた後に埋まっている割合 — 増える一方ならリークだ。GC の種類は ops/60 の事実表と同じはずだ(docs/92 F-4 · F-6)。",
          "この表を docs/91 §4-3 の '本番基準値' と docs/92 §5-1 に移す。"]
open(f"{out}/gc-baseline.md", "w", encoding="utf-8").write("\n".join(lines) + "\n")
print("\n".join(lines))
sys.exit(2 if len(failed) == 10 else 0)
PY
echo
echo ">>> $OUT/gc-baseline.md · raw/<列>.json"
exit "$rc"
