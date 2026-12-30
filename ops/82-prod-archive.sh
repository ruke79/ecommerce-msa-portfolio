#!/usr/bin/env bash
# 運用アクション 82 — 本番を止める前の記録保管: サーバーにしか無い指標 · ログ · ダッシュボード · デプロイ履歴 · 測定結果 · クラスターの形を一つのフォルダーに
#
# なぜ: Prometheus と Loki は 50 日(2026-12-31 より前は 15 日 · 7 日)、Jaeger は 7 日だけ残す。サーバーを止めると「本番で測った」根拠の原本が消え、文書の数字だけが残る。
#     DB はここでは取らない — ops/72(デプロイ前バックアップ)とノード外の写しが担当する。
#
#   ./ops/82-prod-archive.sh check     # 読み取りだけ — 何がどれだけあるか · ディスクの空き
#   ./ops/82-prod-archive.sh take      # ~/backups/prod-archive-<UTC>/ に集める(本番は変えない)
#
# 結果: metrics/(アラート · SLO · サービスごとの日別要約 CSV) · volumes/(Prometheus · Loki · Grafana · Jaeger の原本 tar.gz) ·
#       cluster/(マニフェスト · ノード · イベント — Secret は除く) · history/(デプロイ履歴 · タイマー · 測定結果) · private/(gitignore された上書き) ·
#       SHA256SUMS · REPORT.md(段階ごとの成功 · 失敗)
# 🔒 Secret の値は入れない。それでも private/ とログには内部アドレスがある — フォルダーは 0700、リポジトリや会話に載せない。
#
# 環境変数: PROM=http://localhost:9090 · DAYS=50(原本がそれより短ければある分だけ) · OUT · KUBECTL=kubectl · DOCKER=docker · CURL=curl · NAMESPACES · MIN_FREE_GB=10
set -uo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
PROM="${PROM:-http://localhost:9090}"; DAYS="${DAYS:-50}"
KUBECTL="${KUBECTL:-kubectl}"; DOCKER="${DOCKER:-docker}"; CURL="${CURL:-curl}"
NAMESPACES="${NAMESPACES:-ecommerce postgres redis kafka elasticsearch kube-system}"
MIN_FREE_GB="${MIN_FREE_GB:-10}"
OUT="${OUT:-$HOME/backups/prod-archive-$(date -u +%Y%m%dT%H%M%SZ)}"
CONTAINERS="prometheus:/prometheus loki:/loki grafana:/var/lib/grafana jaeger:/badger"

die() { echo "❌ $*" >&2; exit 1; }
[[ "$DAYS" =~ ^[1-9][0-9]?$ ]] || die "DAYS は 1 ~ 99"
free_gb() { df -Pk "$1" | awk 'NR==2 { print int($4 / 1048576) }'; }

cmd_check() {
    echo "▶ ディスクの空き $(free_gb "$HOME")GB (必要 ${MIN_FREE_GB}GB 以上)"
    echo "▶ 観測データの大きさ"
    local c name path
    for c in $CONTAINERS; do
        name="${c%%:*}"; path="${c#*:}"
        printf '  %-11s %s\n' "$name" "$($DOCKER run --rm --network none --volumes-from "$name:ro" busybox:1.36 du -sh "$path" 2>/dev/null | cut -f1 || true)"
    done
    echo "▶ Prometheus $($CURL -fsS --max-time 10 "$PROM/-/healthy" 2>/dev/null || echo '届かない')"
    echo "▶ 測定結果 · 履歴"
    du -sh "$HOME/loadtest" "$HOME/.ecommerce-msa" 2>/dev/null | sed 's/^/  /'
}

STEPS=""; FAILED=0
step() {   # step <名前> <コマンド…> — 一つが失敗しても残りは集める。失敗は REPORT.md と終了コードに残る
    local name="$1"; shift
    if "$@" 2>>"$OUT/errors.log"; then STEPS+="| $name | ✅ |"$'\n'; echo "  ✓ $name"
    else STEPS+="| $name | ❌ errors.log |"$'\n'; FAILED=$((FAILED + 1)); echo "  ❌ $name"; fi
}

volume() {   # volume <コンテナ> <パス> — 動かしたまま読むだけ。Prometheus の確定ブロックは変わらず、書きかけの WAL は次に開くとき復旧される
    $DOCKER run --rm --network none --volumes-from "$1:ro" busybox:1.36 tar -C "$2" -cf - . 2>>"$OUT/errors.log" | gzip -1 > "$OUT/volumes/$1.tar.gz"
    # tar は読んでいる間に変わったファイルを 1 で知らせる — 大きさと圧縮の検査で判断する
    gzip -t "$OUT/volumes/$1.tar.gz" && [ "$(tar -tzf "$OUT/volumes/$1.tar.gz" | wc -l)" -gt 1 ]
}

cluster() {
    $KUBECTL version -o yaml > "$OUT/cluster/version.yaml" || return 1
    $KUBECTL get nodes -o wide --show-labels > "$OUT/cluster/nodes.txt" || return 1
    $KUBECTL describe nodes > "$OUT/cluster/nodes-describe.txt"
    $KUBECTL top nodes > "$OUT/cluster/top-nodes.txt" 2>&1; $KUBECTL top pods -A > "$OUT/cluster/top-pods.txt" 2>&1
    local ns
    for ns in $NAMESPACES; do
        # Secret は一覧にない — 名前だけ別に書く
        $KUBECTL -n "$ns" get deploy,sts,ds,svc,ingress,cm,cronjob,job,pvc,hpa,pdb,networkpolicy -o yaml > "$OUT/cluster/$ns.yaml" || return 1
        $KUBECTL -n "$ns" get pods -o wide > "$OUT/cluster/$ns-pods.txt"
        $KUBECTL -n "$ns" get events --sort-by=.lastTimestamp > "$OUT/cluster/$ns-events.txt"
        $KUBECTL -n "$ns" get secret -o custom-columns=NAME:.metadata.name,TYPE:.type,CREATED:.metadata.creationTimestamp > "$OUT/cluster/$ns-secret-names.txt"
    done
}

history_files() {
    cp "$HOME/.ecommerce-msa/deploy-journal.tsv" "$OUT/history/" || return 1
    "$REPO/ops/28-deploy.sh" --report > "$OUT/history/deploy-report.txt" 2>&1
    git -C "$REPO" log -1 --format='%H %ad %s' --date=iso > "$OUT/history/checkout.txt"
    systemctl --user list-timers --all --no-pager > "$OUT/history/user-timers.txt" 2>&1
    crontab -l > "$OUT/history/crontab.txt" 2>&1
    $DOCKER ps -a --format '{{.Names}}\t{{.Image}}\t{{.Status}}' > "$OUT/history/containers.txt"
    { uname -a; lscpu; free -h; df -h; } > "$OUT/history/host.txt" 2>&1
}

results() {   # 負荷 · 旅 · GC の基準値 — 合成の旅のソルトは除く
    [ -d "$HOME/loadtest" ] || return 1
    tar -C "$HOME" --exclude='loadtest/journey/salt' -czf "$OUT/history/loadtest.tar.gz" loadtest || return 1
    [ ! -d "$HOME/.ecommerce-msa/gc-baseline" ] || tar -C "$HOME/.ecommerce-msa" -czf "$OUT/history/gc-baseline.tar.gz" gc-baseline
}

private() { cp "$REPO"/k8s-overlays/local/patch-*.yaml "$OUT/private/"; }

metrics() {
    PROM="$PROM" DAYS="$DAYS" OUT="$OUT/metrics" CURL="$CURL" python3 -I - <<'PY'
import csv, datetime as dt, json, os, subprocess, sys, time
prom, days, out, curl = os.environ["PROM"], int(os.environ["DAYS"]), os.environ["OUT"], os.environ["CURL"]
now = int(time.time()) // 300 * 300
bad = 0

def ask(path, **params):
    cmd = [curl, "-fsS", "--max-time", "120", "-G", f"{prom}/api/v1/{path}"]
    for k, v in params.items():
        cmd += ["--data-urlencode", f"{k}={v}"]
    d = json.loads(subprocess.run(cmd, check=True, capture_output=True, text=True).stdout)
    if d.get("status") != "success":
        raise RuntimeError(d)
    return d["data"]["result"]

def iso(t):
    return dt.datetime.fromtimestamp(float(t), dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

def write(name, head, rows):
    with open(f"{out}/{name}", "w", newline="", encoding="utf-8") as f:
        w = csv.writer(f); w.writerow(head); w.writerows(rows)
    print(f"    {name} {len(rows)}行")
    if not rows and name != "alerts.csv":   # アラートは無いこともある。それ以外が空ならクエリか指標名の間違いだ
        raise RuntimeError(f"{name} が空だ")

def guard(name, fn):
    global bad
    try:
        fn()
    except Exception as e:
        bad += 1
        print(f"{name}: {type(e).__name__} {str(e)[:300]}", file=sys.stderr)

def alerts():   # いつ何が鳴ったか — 5 分の標本をつなぐ
    # Prometheus は一つのクエリで系列ごとに 11,000 点まで(5 分の標本なら 38 日)— 30 日ずつ分けて尋ね、合わせる
    rows = []; seen = {}; start = now - days * 86400
    while start <= now:
        end = min(start + 30 * 86400, now)
        for s in ask("query_range", query='ALERTS{alertstate="firing"}', start=start, end=end, step=300):
            seen.setdefault(tuple(sorted(s["metric"].items())), set()).update(float(t) for t, _ in s["values"])
        start = end + 300
    for key, stamps in seen.items():
        m = dict(key); ts = sorted(stamps); first = prev = ts[0]
        labels = " ".join(f"{k}={v}" for k, v in sorted(m.items()) if k not in ("__name__", "alertname", "alertstate", "severity"))
        for t in ts[1:] + [float("inf")]:
            if t - prev > 600:
                rows.append([iso(first), iso(prev), int((prev - first) / 60) + 5, m.get("alertname"), m.get("severity", ""), labels]); first = t
            prev = t
    write("alerts.csv", ["start_utc", "end_utc", "minutes", "alert", "severity", "labels"], sorted(rows))

def slo():
    w = f"[{days}d:1h]"
    q = {"requests": f"sum by (slo) (sum_over_time(slo:requests:increase1h{w}))",
         "errors": f"sum by (slo) (sum_over_time(slo:errors:increase1h{w}))",
         "slow": f"sum by (slo) (sum_over_time(slo:slow:increase1h{w}))",
         "objective_availability": "max by (slo) (slo:objective:availability)", "objective_latency": "max by (slo) (slo:objective:latency)"}
    got = {k: {s["metric"].get("slo", ""): float(s["value"][1]) for s in ask("query", query=v)} for k, v in q.items()}
    rows = []
    for name in sorted(got["requests"]):
        n = got["requests"][name]; e = got["errors"].get(name, 0.0); l = got["slow"].get(name, 0.0)
        rows.append([name, round(n), round(e, 1), round(l, 1), f"{100 * (1 - e / n):.4f}" if n else "", f"{100 * (1 - l / n):.4f}" if n else "",
                     got["objective_availability"].get(name, ""), got["objective_latency"].get(name, "")])
    write("slo.csv", ["slo", "requests", "errors", "slow", "availability_pct", "fast_pct", "objective_availability", "objective_latency"], rows)

def daily(name, query, digits):   # 今から逆向きに 24 時間ずつ — 止める日の最後の数時間も入る
    end = now; rows = []
    for s in ask("query_range", query=query, start=end - (days - 1) * 86400, end=end, step=86400):
        key = " ".join(f"{k}={v}" for k, v in sorted(s["metric"].items()) if k != "__name__")
        rows += [[iso(t), key, round(float(v), digits)] for t, v in s["values"] if v != "NaN"]
    write(name, ["window_end_utc", "series", "value"], sorted(rows))

guard("alerts", alerts)
guard("slo", slo)
guard("requests", lambda: daily("daily-requests.csv", "sum by (service) (increase(http_server_requests_seconds_count[1d]))", 0))
guard("errors", lambda: daily("daily-5xx.csv", 'sum by (service) (increase(http_server_requests_seconds_count{status=~"5.."}[1d]))', 0))
guard("p99", lambda: daily("daily-p99-seconds.csv", "histogram_quantile(0.99, sum by (service, le) (rate(http_server_requests_seconds_bucket[1d])))", 4))
guard("uptime", lambda: daily("daily-probe-success.csv", "avg_over_time(probe_success[1d])", 5))
guard("memory", lambda: daily("daily-heap-max-bytes.csv", 'max by (service) (max_over_time(sum by (service, instance) (jvm_memory_used_bytes{area="heap"})[1d:5m]))', 0))
sys.exit(1 if bad else 0)
PY
}

cmd_take() {
    [ ! -e "$OUT" ] || die "すでにある: $OUT"
    umask 077; mkdir -p "$OUT"/{metrics,volumes,cluster,history,private} || die "フォルダーを作れなかった: $OUT"
    [ "$(free_gb "$OUT")" -ge "$MIN_FREE_GB" ] || die "ディスクの空きが ${MIN_FREE_GB}GB より少ない"
    echo "▶ 保管 → $OUT"
    step "指標の要約(アラート · SLO · 日別)" metrics
    local c; for c in $CONTAINERS; do step "原本 ${c%%:*}" volume "${c%%:*}" "${c#*:}"; done
    step "クラスターの形(Secret を除く)" cluster
    step "デプロイ履歴 · タイマー" history_files
    step "測定結果" results
    step "gitignore された上書き" private
    { echo "# 本番の保管 — $(date -u +%FT%TZ)"; echo; echo "| 段階 | 結果 |"; echo "|---|---|"; printf '%s' "$STEPS"; } > "$OUT/REPORT.md"
    (cd "$OUT" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
    echo "▶ 終わり — $(du -sh "$OUT" | cut -f1) · 失敗 $FAILED"
    [ "$FAILED" = 0 ] || { echo "  失敗した段階は $OUT/errors.log — 残りは集めた"; return 1; }
}

case "${1:-}" in
    check) cmd_check ;;
    take) cmd_take ;;
    *) sed -n '2,/^# 環境変数/p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
