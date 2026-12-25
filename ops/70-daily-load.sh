#!/usr/bin/env bash
# 運用アクション 70 — 毎日のトラフィック試験: 開始前点検 → ops/53 daily(クラスター内 k6 Job) → 結果ファイル · textfile 指標(docs/106)
#
# なぜ: 本番は客が少なく SLO · 遅延の指標が溜まらない — 遅くなったこと(退行)をデプロイ翌朝に知りたい。同じ小さな負荷
#     (読み取りのみ · 毎秒 20 · 10 分)を毎日同じ形で送って p95 · p99 · エラーを残し、7 日の中央値と比べるアラート(DailyLoadRegression)を掛ける。
#
# ── 使い方(本番ノードで — 実習は同じコマンド、PROD_READONLY なしで) ─────────────────────
#
# 1 回: 点検五つ(下) → 一つでも引っかかれば飛ばしてその理由を残す → ops/53 daily → 結果 · 指標
# 毎日 20:00 UTC のユーザータイマー(daily-load.timer)を入れる — linger も(ログアウトしても動く)
# タイマーを止める(ユニットファイルは残す — 再び timer)
# タイマー · 直近 7 回 · 指標ファイル
# 「直前 2 回が中断」で飛ばすのを解く — 人が原因を見た後に(docs/03 §2.0)
#
# 開始前点検(docs/106 §3 — 引っかかれば「スキップ」で、失敗ではない。DailyLoadMissing は成功が 26 時間ないときだけ鳴る):
#   ① デプロイ中 — ops/28 が動いている · 直近 30 分以内のデプロイタグ prod/… · 準備できていない(ロールアウト中の)Deployment
#   ② Alertmanager で鳴っているアラート(ミュート · 抑制 · info を除く) — 既に具合の悪いシステムに負荷を載せない
#      (`SloErrorBudgetHalfSpent` は見ない — 数日鳴り続けるデプロイ方針の信号、`…Exhausted` は止める; この試験自身の `DailyLoad*` も —
#      中断の連続は ④ が受け持つ)
#   ③ 実際の客が多い — 直近 10 分のゲートウェイ要求が毎秒 CUSTOMER_MAX_RPS(5) を超える(合成 20 + 客で基準線と変わってしまう)
#   ④ 直前 2 回が中断(aborted · failed) — 人が見るまで(ack)
#   ⑤ バックアップ · 整理 · 自動補完ビルドの静かな時間帯(02:00 ~ 06:00 UTC)
#   ① に HPA 実験中(ConfigMap hpa-trial — ops/68 up が付け down が消す、docs/107)も — レプリカ · ノードが違う日は基準線と比べられず、実験の負荷とも重なる
#   本番で Prometheus · Alertmanager に届かなければ ② · ③ を判断できないので飛ばす(実習は PROM · ALERTMANAGER を渡せば見る)。
#
# 結果: DAILY_DIR(~/loadtest/daily)/<UTC 日付>.json(その日最後の実行 — 種類ごとの p95 · p99 · 件数、エラー率、理由) · runs.jsonl(すべての実行を 1 行ずつ、
#       スキップを含む — ④ が読む) · runs/(ops/53 の元の結果)。KEEP_DAYS(90)日を過ぎたものは消す。
# 指標: TEXTFILE_DIR(/var/lib/node_exporter)/daily_load.prom — node-exporter textfile(B-106)。アラートは alert-rules.yml の daily-load グループ。
#       daily_load_last_run_timestamp_seconds{result} · daily_load_last_outcome{result} · daily_load_p99_seconds{route} ·
#       daily_load_error_ratio · daily_load_requests_total(数値三つは最後の「成功」実行の値 — スキップ · 中断では変えない)
#
# 環境変数: NS=ecommerce · RATE=20(本番では変えない) · CLIENT_IPS=2000 · GATEWAY=https://gateway-server.<NS>.svc.cluster.local:8000 ·
#   K6=ops/tools/k6-job.sh · PROM(本番の既定 http://localhost:9090) · ALERTMANAGER(本番の既定 http://localhost:9093) · CUSTOMER_MAX_RPS=5 ·
#   DEPLOY_QUIET_MINUTES=30 · DEPLOY_STALE_HOURS=3(ops/28 がこれより長く回っていれば引っかかったものとして知らせる)· DAILY_DIR · TEXTFILE_DIR(- なら指標を書かない)· KEEP_DAYS=90 · SYSTEMD_USER_DIR
#
# 🔒 秘密を扱わない — ログインなし(k6-job.sh は DEMO_PASSWORD を拒否する)、結果にはアドレス · 数値だけ。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/.." && pwd)"
NS="${NS:-ecommerce}"
DAILY_DIR="${DAILY_DIR:-$HOME/loadtest/daily}"
TEXTFILE_DIR="${TEXTFILE_DIR:-/var/lib/node_exporter}"
RATE="${RATE:-20}"
CLIENT_IPS="${CLIENT_IPS:-2000}"
GATEWAY="${GATEWAY:-https://gateway-server.$NS.svc.cluster.local:8000}"
K6="${K6:-$HERE/tools/k6-job.sh}"
OPS53="${OPS53:-$HERE/53-load-k6.sh}"
CUSTOMER_MAX_RPS="${CUSTOMER_MAX_RPS:-5}"
DEPLOY_QUIET_MINUTES="${DEPLOY_QUIET_MINUTES:-30}"
DEPLOY_STALE_HOURS="${DEPLOY_STALE_HOURS:-3}"
KEEP_DAYS="${KEEP_DAYS:-90}"
SYSTEMD_USER_DIR="${SYSTEMD_USER_DIR:-$HOME/.config/systemd/user}"
UNIT="daily-load"
PROM_FILE="daily_load.prom"

die()  { echo "ERROR: $1" >&2; exit 1; }
say()  { echo ">>> $*"; }
ok()   { echo "  ✓ $*"; }
warn() { echo "  ⚠️  $*" >&2; }

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 1; }

[[ "$RATE" =~ ^[1-9][0-9]*$ ]] || die "RATE は 1 以上の整数"
[[ "$CLIENT_IPS" =~ ^[0-9]+$ ]] || die "CLIENT_IPS は整数"
[[ "$CUSTOMER_MAX_RPS" =~ ^[0-9]+(\.[0-9]+)?$ ]] || die "CUSTOMER_MAX_RPS は数値"
[[ "$DEPLOY_QUIET_MINUTES" =~ ^[0-9]+$ ]] && [[ "$DEPLOY_STALE_HOURS" =~ ^[1-9][0-9]*$ ]] && [[ "$KEEP_DAYS" =~ ^[1-9][0-9]*$ ]] || die "DEPLOY_QUIET_MINUTES · DEPLOY_STALE_HOURS · KEEP_DAYS は整数"

now_epoch() { echo "${NOW_EPOCH:-$(date -u +%s)}"; }
utc() { date -u -d "@$(now_epoch)" "+$1"; }

# 本番か — このクラスターの APP_PUBLIC_URL(ops/53 と同じ判定)
PROD=0
cluster_url() { kubectl -n "$NS" get configmap ecommerce-config -o jsonpath='{.data.APP_PUBLIC_URL}' 2>/dev/null || true; }
detect_env() {
    command -v kubectl >/dev/null 2>&1 || die "kubectl が必要"
    case "$(cluster_url)" in
        *ysyproject.com*) PROD=1 ;;
    esac
    if [ "$PROD" = 1 ]; then
        PROM="${PROM-http://localhost:9090}"
        ALERTMANAGER="${ALERTMANAGER-http://localhost:9093}"
        [ "$RATE" = 20 ] || die "本番の到着率は 20 固定だ(docs/106 §2 — 変えると基準線が途切れる)"
    else
        PROM="${PROM:-}"
        ALERTMANAGER="${ALERTMANAGER:-}"
    fi
}

lock() {
    mkdir -p "$DAILY_DIR"
    command -v flock >/dev/null 2>&1 || die "flock がない(util-linux) — 二重に走りうるので止まる"
    exec 9>"$DAILY_DIR/.lock"
    flock -n 9 || die "別の ops/70 が動いている($DAILY_DIR/.lock)"
}

# ── 開始前の点検 — 引っかかれば SKIP に理由(ops/80 と共用 — ops/tools/run-preflight.sh) ─────────────
PREFLIGHT_OWN_ALERTS="DailyLoad"
PREFLIGHT_RUNS="$DAILY_DIR/runs.jsonl"
PREFLIGHT_ACK="./ops/70-daily-load.sh ack"
# shellcheck source=tools/run-preflight.sh
source "$HERE/tools/run-preflight.sh"

# ── 結果 · 指標 ────────────────────────────────────────────────────────────
# record <result> <理由> [ops/53 の結果フォルダ] [k6 の終了コード]
record() {
    local result="$1" reason="$2" run_dir="${3:-}" rc="${4:-}"
    local textfile="-"
    if [ "$TEXTFILE_DIR" != "-" ]; then
        if [ -d "$TEXTFILE_DIR" ]; then textfile="$TEXTFILE_DIR"; else warn "textfile ディレクトリがない($TEXTFILE_DIR) — 指標は書かない(実習なら TEXTFILE_DIR=-)"; fi
    fi
    python3 -I - "$DAILY_DIR" "$textfile" "$PROM_FILE" "$result" "$reason" "$run_dir" "$rc" "$(now_epoch)" "$RATE" \
        "$(git -C "$REPO" rev-parse --short=12 HEAD 2>/dev/null || echo '?')" "$PROD" "$KEEP_DAYS" <<'PY'
import datetime, json, os, re, sys, tempfile
daily, textfile, prom_name, result, reason, run_dir, rc, now, rate, git, prod, keep = sys.argv[1:13]
now = int(now)
day = datetime.datetime.fromtimestamp(now, datetime.timezone.utc).strftime("%Y-%m-%d")
rec = {"date": day, "at": datetime.datetime.fromtimestamp(now, datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
       "result": result, "reason": reason, "git": git, "rate": int(rate), "prod": prod == "1"}
if rc:
    rec["k6_exit"] = int(rc)
routes = {}
summary = os.path.join(run_dir, "summary.json") if run_dir else ""
if summary and os.path.isfile(summary):
    m = json.load(open(summary, encoding="utf-8")).get("metrics", {})
    def get(key, stat):
        v = m.get(key, {})
        return v.get(stat) if isinstance(v, dict) else None
    reqs = get("http_reqs{scenario:measure}", "count")
    failed = get("http_req_failed{scenario:measure}", "value")
    if failed is None:
        failed = get("http_req_failed{scenario:measure}", "rate")
    rec.update({"requests": reqs, "error_ratio": failed,
                "p95_ms": get("http_req_duration{scenario:measure}", "p(95)"),
                "p99_ms": get("http_req_duration{scenario:measure}", "p(99)")})
    for key in m:
        g = re.fullmatch(r"http_req_duration\{scenario:measure,name:([a-z_]+)\}", key)
        n = g.group(1) if g else None
        count = get(f"http_reqs{{scenario:measure,name:{n}}}", "count") if n else None
        if n and count:   # 0 件(その種類を抜いた日 — 自動補完のデプロイ前)は残さない — p99 0 が基準線に混ざらないように
            routes[n] = {"p95_ms": get(key, "p(95)"), "p99_ms": get(key, "p(99)"), "count": count,
                         "errors_5xx": get(f"errors_5xx{{name:{n}}}", "count")}
    rec["routes"] = routes
    rec["run"] = os.path.basename(run_dir)
    # 中断した理由 — しきい値と同じ計算(docs/106 §3)
    if result == "aborted" and not reason:
        why = []
        if failed is not None and failed >= 0.01:
            why.append(f"エラー率 {failed:.2%} ≥ 1%")
        if rec["p99_ms"] is not None and rec["p99_ms"] >= 2000:
            why.append(f"p99 {rec['p99_ms']:.0f}ms ≥ 2000ms")
        rec["reason"] = " · ".join(why) or "閾値を超えた(k6 99)"
elif result in ("ok", "aborted"):
    rec["result"], rec["reason"] = "failed", (reason + " · " if reason else "") + "要約(summary.json)がない"
os.makedirs(daily, exist_ok=True)
with open(os.path.join(daily, "runs.jsonl"), "a", encoding="utf-8") as f:
    f.write(json.dumps(rec, ensure_ascii=False) + "\n")
# その日のファイル — スキップはその日の実行結果(ok · aborted)を上書きしない
path = os.path.join(daily, f"{day}.json")
prev = None
if os.path.isfile(path):
    try:
        prev = json.load(open(path, encoding="utf-8"))
    except Exception:
        prev = None
if not (rec["result"] == "skipped" and prev and prev.get("result") != "skipped"):
    with open(path, "w", encoding="utf-8") as f:
        json.dump(rec, f, ensure_ascii=False, indent=2)
# 保管 — KEEP_DAYS を過ぎた日のファイル · 元の結果フォルダ
cut = now - int(keep) * 86400
for name in os.listdir(daily):
    p = os.path.join(daily, name)
    if re.fullmatch(r"\d{4}-\d{2}-\d{2}\.json", name) and os.path.getmtime(p) < cut:
        os.remove(p)
runs = os.path.join(daily, "runs")
if os.path.isdir(runs):
    import shutil
    for name in os.listdir(runs):
        p = os.path.join(runs, name)
        if os.path.getmtime(p) < cut:
            shutil.rmtree(p, ignore_errors=True) if os.path.isdir(p) else os.remove(p)
# 指標 — 前のファイルの値を引き継ぎ、今回の結果だけ変える
if textfile != "-":
    target = os.path.join(textfile, prom_name)
    stamps, nums = {}, {}
    if os.path.isfile(target):
        for line in open(target, encoding="utf-8"):
            g = re.fullmatch(r'daily_load_last_run_timestamp_seconds\{result="([a-z]+)"\} (\S+)\n?', line)
            if g:
                stamps[g.group(1)] = g.group(2)
            elif line.startswith(("daily_load_p99_seconds", "daily_load_error_ratio", "daily_load_requests_total")):
                k, v = line.rsplit(" ", 1)
                nums[k] = v.strip()
    stamps[rec["result"]] = str(now)
    if rec["result"] == "ok":
        nums = {}
        if rec.get("p99_ms") is not None:
            nums['daily_load_p99_seconds{route="all"}'] = "%.6f" % (rec["p99_ms"] / 1000)
        for n, r in sorted(routes.items()):
            if r.get("p99_ms") is not None:
                nums[f'daily_load_p99_seconds{{route="{n}"}}'] = "%.6f" % (r["p99_ms"] / 1000)
        if rec.get("error_ratio") is not None:
            nums["daily_load_error_ratio"] = "%.6f" % rec["error_ratio"]
        if rec.get("requests") is not None:
            nums["daily_load_requests_total"] = "%d" % rec["requests"]
    out = ["# HELP daily_load_last_run_timestamp_seconds 毎日のトラフィック試験(ops/70)がその結果で終わった最後の時刻",
           "# TYPE daily_load_last_run_timestamp_seconds gauge"]
    out += [f'daily_load_last_run_timestamp_seconds{{result="{k}"}} {v}' for k, v in sorted(stamps.items())]
    out += ["# HELP daily_load_last_outcome 最後の実行の結果(その結果の行だけ 1)", "# TYPE daily_load_last_outcome gauge",
            f'daily_load_last_outcome{{result="{rec["result"]}"}} 1',
            "# HELP daily_load_p99_seconds 最後に成功した実行の p99(測定 9 分、route=all は全体)", "# TYPE daily_load_p99_seconds gauge"]
    out += [f"{k} {v}" for k, v in sorted(nums.items()) if k.startswith("daily_load_p99_seconds")]
    out += ["# HELP daily_load_error_ratio 最後に成功した実行の失敗比率", "# TYPE daily_load_error_ratio gauge"]
    out += [f"{k} {v}" for k, v in nums.items() if k == "daily_load_error_ratio"]
    out += ["# HELP daily_load_requests_total 最後に成功した実行の測定区間の要求数", "# TYPE daily_load_requests_total gauge"]
    out += [f"{k} {v}" for k, v in nums.items() if k == "daily_load_requests_total"]
    body = "\n".join(out) + "\n"
    if os.access(textfile, os.W_OK):
        fd, tmp = tempfile.mkstemp(dir=textfile, prefix=".daily_load.")
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(body)
        os.chmod(tmp, 0o644)
        os.replace(tmp, target)      # アトミックに — node-exporter が半分書いたファイルを読まないように
    elif os.access(target, os.W_OK):
        open(target, "w", encoding="utf-8").write(body)   # ディレクトリは root のもの · ファイルだけ自分のもの(timer が案内した設定)
    else:
        import getpass
        print(f"  ⚠️  {target} に書き込めない — sudo install -o {getpass.getuser()} -m 644 /dev/null {target}", file=sys.stderr)
print(f"  · {rec['result']} — {rec.get('reason') or '-'}" + (f" · p99 {rec['p99_ms']:.0f}ms · エラー {rec['error_ratio']:.3%}" if rec.get("p99_ms") is not None and rec.get("error_ratio") is not None else ""))
sys.exit(0 if rec["result"] in ("ok", "skipped") else 3)   # 中断 · 失敗は呼び出し側が 1 で — 要約のない「成功」もここで失敗になる
PY
}

cmd_run() {
    detect_env
    lock
    say "毎日のトラフィック試験 — $([ "$PROD" = 1 ] && echo 本番 || echo 実習) · 毎秒 $RATE · $(utc '%F %H:%M') UTC"
    check_window
    check_deploy
    check_alerts
    check_customers
    check_aborts
    if [ -n "$SKIP" ]; then
        say "スキップ — $SKIP"
        record skipped "$SKIP"
        return 0
    fi
    ok "点検五つ合格"
    mkdir -p "$DAILY_DIR/runs"
    local before rc=0 run_dir
    before="$(ls -1 "$DAILY_DIR/runs" 2>/dev/null | grep -c '^daily-' || true)"
    local -a env=(OUT="$DAILY_DIR/runs" RATE="$RATE" CLIENT_IPS="$CLIENT_IPS" GATEWAY="$GATEWAY" K6="$K6" YES=1 APP_NS="$NS")
    [ -z "$PROM" ] || env+=(PROM="$PROM")
    [ -z "$ALERTMANAGER" ] || env+=(ALERTMANAGER="$ALERTMANAGER")
    [ "$PROD" != 1 ] || env+=(PROD_READONLY=1)
    set +e
    env "${env[@]}" bash "$OPS53" daily
    rc=$?
    set -e
    run_dir="$(ls -1dt "$DAILY_DIR/runs"/daily-* 2>/dev/null | head -1 || true)"
    if [ "$(ls -1 "$DAILY_DIR/runs" 2>/dev/null | grep -c '^daily-' || true)" -le "$before" ]; then
        run_dir=""   # 今回の実行がフォルダを作れなかった(開始前に中断)
    fi
    case "$rc" in
        0)  record ok "" "$run_dir" "$rc" || return 1 ;;
        99) record aborted "" "$run_dir" "$rc" || true; return 1 ;;
        *)  record failed "ops/53 が $rc で終わった" "$run_dir" "$rc" || true; return 1 ;;
    esac
}

unit_service() {
    cat <<EOF
[Unit]
Description=ecommerce-msa — 毎日のトラフィック試験(ops/70 run, docs/106)
[Service]
Type=oneshot
WorkingDirectory=$REPO
Environment=KUBECONFIG=$1
Environment=PATH=$HOME/.local/bin:/usr/local/bin:/usr/bin:/bin
Environment=DAILY_DIR=$DAILY_DIR
Environment=TEXTFILE_DIR=$TEXTFILE_DIR
ExecStart=$HERE/70-daily-load.sh run
TimeoutStartSec=1800
EOF
}

unit_timer() {
    cat <<'EOF'
[Unit]
Description=ecommerce-msa — 毎日のトラフィック試験 20:00 UTC(ops/70, docs/106 §2)
[Timer]
OnCalendar=*-*-* 20:00:00 UTC
Persistent=false
AccuracySec=1min
[Install]
WantedBy=timers.target
EOF
}

cmd_timer() {
    detect_env
    command -v systemctl >/dev/null 2>&1 || die "systemctl がない"
    local kc="${KUBECONFIG:-$HOME/.kube/config}"
    [ -f "$kc" ] || die "kubeconfig($kc)がない — タイマーはこのファイルでクラスタに届く(KUBECONFIG=<パス> でもう一度)"
    if [ "$PROD" = 1 ]; then
        [ -d "$TEXTFILE_DIR" ] || die "textfile ディレクトリ($TEXTFILE_DIR)がない — node-exporter(B-106)のある本番ノードか"
        if [ ! -w "$TEXTFILE_DIR" ] && [ ! -w "$TEXTFILE_DIR/$PROM_FILE" ]; then
            die "指標ファイルに書き込めない — 一度だけ: sudo install -o $(id -un) -m 644 /dev/null $TEXTFILE_DIR/$PROM_FILE"
        fi
    fi
    mkdir -p "$SYSTEMD_USER_DIR"
    unit_service "$kc" > "$SYSTEMD_USER_DIR/$UNIT.service"
    unit_timer > "$SYSTEMD_USER_DIR/$UNIT.timer"
    systemctl --user daemon-reload
    systemctl --user enable --now "$UNIT.timer"
    ok "タイマー $UNIT.timer — 毎日 20:00 UTC($SYSTEMD_USER_DIR)"
    if command -v loginctl >/dev/null 2>&1; then
        loginctl enable-linger "$(id -un)" 2>/dev/null && ok "linger 有効(ログアウトしても動く)" || warn "loginctl enable-linger 失敗 — ログインしている間だけ動く"
    fi
    systemctl --user list-timers "$UNIT.timer" --no-pager 2>/dev/null || true
}

cmd_timer_off() {
    systemctl --user disable --now "$UNIT.timer" && ok "タイマーを止めた — 再び有効にするには ./ops/70-daily-load.sh timer"
    warn "タイマーを止めたまま一日経つと DailyLoadMissing が鳴る(それで正しい — docs/106 §5 段階 4 の確認)"
}

cmd_status() {
    systemctl --user list-timers "$UNIT.timer" --no-pager 2>/dev/null || echo "  (タイマーなし)"
    if [ -f "$DAILY_DIR/runs.jsonl" ]; then
        say "直近 7 回($DAILY_DIR/runs.jsonl)"
        tail -n 7 "$DAILY_DIR/runs.jsonl" | python3 -I -c '
import json, sys
for line in sys.stdin:
    r = json.loads(line)
    at = r.get("at", "?")
    if r.get("ack"):
        print("  %s  ack" % at)
        continue
    p99, err = r.get("p99_ms"), r.get("error_ratio")
    num = (" · p99 %.0fms" % p99 if p99 is not None else "") + (" · エラー %.3f%%" % (err * 100) if err is not None else "")
    print("  %s  %-8s%s  %s" % (at, r.get("result", "?"), num, r.get("reason") or ""))'
    else
        echo "  (まだ実行なし)"
    fi
    [ ! -f "$TEXTFILE_DIR/$PROM_FILE" ] || { say "指標($TEXTFILE_DIR/$PROM_FILE)"; grep -v '^#' "$TEXTFILE_DIR/$PROM_FILE" | sed 's/^/  /'; }
}

cmd_ack() {
    mkdir -p "$DAILY_DIR"
    python3 -I -c 'import json, sys, datetime; print(json.dumps({"ack": True, "at": datetime.datetime.fromtimestamp(int(sys.argv[1]), datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")}))' \
        "$(now_epoch)" >> "$DAILY_DIR/runs.jsonl"
    ok "中断の記録を確認済みにした — 次の実行からまた動く"
}

case "${1:-}" in
    run) cmd_run ;;
    timer) cmd_timer ;;
    timer-off) cmd_timer_off ;;
    status) cmd_status ;;
    ack) cmd_ack ;;
    *) usage ;;
esac
