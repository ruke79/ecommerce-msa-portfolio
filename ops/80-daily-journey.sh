#!/usr/bin/env bash
# 運用アクション 80 — 毎日の合成顧客ジャーニー: 開始前の点検 → その日の計画(シード) → クラスタ内の k6 Job(ops/k6/journey.js) → 判定 · 結果ファイル · 指標 (docs/133)
#
# なぜ: 登録 · 検索 · 購入 · 決済 · 取消(決済段階 · 配送段階 · 拒否されるべきものまで) · レビュー · 退会を毎日実際の経路で一度ずつ通り、
#     お客様が踏む前に壊れた段階を知る。負荷試験(ops/70)ではない — 1 日数十件をゆっくり、段階ごとに「期待した結果か」を見る。
#
# ── 使い方(運用ノードで — 実習も同じコマンド) ───────────────────────────────────
#
#   ./ops/80-daily-journey.sh plan        # 今日の計画だけ見る(引いた数 · 減らした理由) — 何も送らない
#   ./ops/80-daily-journey.sh run         # 1 回: 点検 → 引っかかれば飛ばして理由を残す → 計画 → k6 Job → 判定 · 結果 · 指標
#   ./ops/80-daily-journey.sh report      # タイマー · 直近 7 回 · 今日の段階別結果 · 指標ファイル
#   ./ops/80-daily-journey.sh timer-on    # 毎日 21:00 UTC のユーザータイマー(daily-journey.timer) — linger も
#   ./ops/80-daily-journey.sh timer-off   # タイマーを止める(ユニットファイルは残す)
#   ./ops/80-daily-journey.sh ack         # 「直前の 2 回が失敗」で飛ばすのを解く — 人が原因を見た後に
#
# 1 日の数(docs/133 §2): 登録 0 ~ 50 · 退会 0 ~ 10 · 検索 1 ~ 100 · 購入 1 ~ 20 · レビュー 0 ~ 20 — その日のシード(日付 + ソルト)で引き、状態に合わせて減らす
#   (合成アカウントの上限 300 · 退会は 7 日を過ぎたアカウントだけ · レビューは受け取った注文だけ — 足りなければ「不足」と書き、失敗ではない)。小さく回すには
#   ONLY="signups=1,purchases=1,searches=3,reviews=0,withdrawals=0"(範囲の中だけ — 超える数は作らない)。
# 購入の結末: A 40% 最後まで · B 15% 決済前の取消 · C 20% 返金 · D 10% 配送取消 → 返金 · E 15% 発送後の取消(拒否されれば合格)。
#   配送完了 · 購入確定 · 発送後の拒否 · レビューは前の日の注文で行う(状態ファイルが日をまたぐ)。
#
# 開始前の点検(引っかかれば「スキップ」 — 失敗ではない。SyntheticJourneyMissing は成功が 26 時間ないときだけ鳴る):
#   ⓪ スイッチ SYNTHETIC_JOURNEY_ENABLED が true でない · 鍵(Secret の SYNTHETIC_JOURNEY_KEY)がないか 32 文字未満 · 今日すでに回った
#   ① ~ ⑤ ops/70 と同じ五つ(デプロイ中 · 鳴っているアラート · お客様が多い · 直前の 2 回が失敗 · 02:00 ~ 06:00 UTC の窓) — ops/tools/run-preflight.sh
#   アラートを黙らせない — ジャーニーがアラートを鳴らすなら、それが探していたものだ。
# 途中停止(k6 の中): 連続失敗 5 · 5xx 三つ → aborted。終わった後に元帳の不均衡(order_ledger_unbalanced > 0、PROM があるとき)なら failed。
#
# ファイル(JOURNEY_DIR=~/loadtest/journey): <UTC 日付>.json(その日の計画 · 段階別結果 · 問題) · runs.jsonl(すべての実行を 1 行ずつ) · state.json(合成アカウント ·
#   日をまたぐ注文 — パスワードなし) · salt(シードのソルト — 最初に作る、600) · products.txt(合成商品 id を 1 行に一つ — 管理者が印を付けたもの、docs/133 §5-3) ·
#   runs/<時刻>/(計画 · k6 ログ · 要約)。KEEP_DAYS(90)日を過ぎた日のファイルは消す。
# 指標: TEXTFILE_DIR(/var/lib/node_exporter)/synthetic_journey.prom — synthetic_journey_step_total{step,outcome} ·
#   synthetic_journey_last_outcome{result} · synthetic_journey_last_run_failed_steps · synthetic_journey_last_success_timestamp ·
#   synthetic_journey_last_run_timestamp_seconds{result}。アラートは alert-rules.yml の synthetic-journey グループ(SyntheticJourneyFailed · …Missing)。
#
# 環境変数: NS=ecommerce · GATEWAY=https://gateway-server.<NS>.svc.cluster.local:8000 · K6=ops/tools/k6-job.sh · PROM · ALERTMANAGER(運用の既定は localhost) ·
#   JOURNEY_DIR · TEXTFILE_DIR(- なら指標を書かない) · JOURNEY_PRODUCTS(カンマ — products.txt の代わり) · ONLY · ACCOUNT_CAP=300 · WITHDRAW_AGE_DAYS=7 ·
#   DATE(実習で次の日をまねるとき — 運用では拒否) · PACE(歩みの間の休みの倍率 — 実習だけ) · CUSTOMER_MAX_RPS=5 · KEEP_DAYS=90
#
# 🔒 鍵はこのスクリプトが読まない — 長さだけ確かめ、k6 の Pod には secretKeyRef で渡る(Job の仕様に値がない)。アカウントのパスワードは k6 が鍵とアドレスから
#    作り、どこにも残らない。ソルトは出力しない。結果には合成アドレス(@synthetic.invalid) · 注文番号 · 数字だけ。
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/.." && pwd)"
NS="${NS:-ecommerce}"
JOURNEY_DIR="${JOURNEY_DIR:-$HOME/loadtest/journey}"
TEXTFILE_DIR="${TEXTFILE_DIR:-/var/lib/node_exporter}"
GATEWAY="${GATEWAY:-https://gateway-server.$NS.svc.cluster.local:8000}"
K6="${K6:-$HERE/tools/k6-job.sh}"
PLANNER="$HERE/tools/journey_plan.py"
SECRET="${SECRET:-ecommerce-secrets}"
CUSTOMER_MAX_RPS="${CUSTOMER_MAX_RPS:-5}"
DEPLOY_QUIET_MINUTES="${DEPLOY_QUIET_MINUTES:-30}"
DEPLOY_STALE_HOURS="${DEPLOY_STALE_HOURS:-3}"
KEEP_DAYS="${KEEP_DAYS:-90}"
ACCOUNT_CAP="${ACCOUNT_CAP:-300}"
WITHDRAW_AGE_DAYS="${WITHDRAW_AGE_DAYS:-7}"
ONLY="${ONLY:-}"
PACE="${PACE:-1}"
SYSTEMD_USER_DIR="${SYSTEMD_USER_DIR:-$HOME/.config/systemd/user}"
UNIT="daily-journey"
PROM_FILE="synthetic_journey.prom"

die()  { echo "ERROR: $1" >&2; exit 1; }
say()  { echo ">>> $*"; }
ok()   { echo "  ✓ $*"; }
warn() { echo "  ⚠️  $*" >&2; }

usage() { awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "$0"; exit 1; }

[[ "$CUSTOMER_MAX_RPS" =~ ^[0-9]+(\.[0-9]+)?$ ]] || die "CUSTOMER_MAX_RPS は数値"
[[ "$DEPLOY_QUIET_MINUTES" =~ ^[0-9]+$ ]] && [[ "$DEPLOY_STALE_HOURS" =~ ^[1-9][0-9]*$ ]] && [[ "$KEEP_DAYS" =~ ^[1-9][0-9]*$ ]] || die "DEPLOY_QUIET_MINUTES · DEPLOY_STALE_HOURS · KEEP_DAYS は整数"
[[ "$ACCOUNT_CAP" =~ ^[0-9]+$ ]] && [ "$ACCOUNT_CAP" -le 300 ] || die "ACCOUNT_CAP は 300 以下の整数(docs/133 §5-6 — 合成アカウントの上限)"
[[ "$WITHDRAW_AGE_DAYS" =~ ^[0-9]+$ ]] || die "WITHDRAW_AGE_DAYS は整数"
[[ "$ONLY" =~ ^([a-z]+=[0-9]+(,[a-z]+=[0-9]+)*)?$ ]] || die "ONLY は 名前=数(カンマ区切り) — 例 signups=1,purchases=1"
[[ "$PACE" =~ ^[0-9]+(\.[0-9]+)?$ ]] || die "PACE は数値"

now_epoch() { echo "${NOW_EPOCH:-$(date -u +%s)}"; }
utc() { date -u -d "@$(now_epoch)" "+$1"; }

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
        [ -z "${DATE:-}" ] || die "運用では DATE を渡さない — 日付を変えるとその日の計画 · アカウント名がずれる"
        [ "$PACE" = 1 ] || die "運用では PACE を変えない(登録ルートは毎秒 1 — docs/133 §6)"
    else
        PROM="${PROM:-}"
        ALERTMANAGER="${ALERTMANAGER:-}"
    fi
    TODAY="${DATE:-$(utc %F)}"
    [[ "$TODAY" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || die "DATE は YYYY-MM-DD"
}

lock() {
    mkdir -p "$JOURNEY_DIR"
    command -v flock >/dev/null 2>&1 || die "flock がない(util-linux) — 二重に走りうるので止まる"
    exec 9>"$JOURNEY_DIR/.lock"
    flock -n 9 || die "別の ops/80 が動いている($JOURNEY_DIR/.lock)"
}

# ── 開始前の点検 — ① ~ ⑤ は ops/70 と同じもの(ops/tools/run-preflight.sh) ──────────────────
PREFLIGHT_OWN_ALERTS="SyntheticJourney"
PREFLIGHT_RUNS="$JOURNEY_DIR/runs.jsonl"
PREFLIGHT_ACK="./ops/80-daily-journey.sh ack"
# shellcheck source=tools/run-preflight.sh
source "$HERE/tools/run-preflight.sh"

check_switch() {   # ⓪ — スイッチ · 鍵。鍵は長さだけ見る(値を変数に入れない)
    local on len
    on="$(kubectl -n "$NS" get configmap ecommerce-config -o jsonpath='{.data.SYNTHETIC_JOURNEY_ENABLED}' 2>/dev/null || true)"
    if [ "$on" != "true" ]; then
        skip_if "switch: SYNTHETIC_JOURNEY_ENABLED が true でない(${on:-なし}) — 合成の登録 · 決済が切られている"; return 0
    fi
    len="$(kubectl -n "$NS" get secret "$SECRET" -o jsonpath='{.data.SYNTHETIC_JOURNEY_KEY}' 2>/dev/null | base64 -d 2>/dev/null | wc -c || true)"
    [ "${len:-0}" -ge 32 ] || skip_if "switch: 鍵(Secret $SECRET の SYNTHETIC_JOURNEY_KEY)がないか短い(長さ ${len:-0}、32 以上)"
}

check_once() {   # ⓪ — 1 日に 1 回: 同じ日にもう一度回すと同じ名前でまた登録する(409)
    [ -f "$JOURNEY_DIR/$TODAY.json" ] || return 0
    local prev
    prev="$(python3 -I -c 'import json, sys; print(json.load(open(sys.argv[1], encoding="utf-8")).get("result", ""))' "$JOURNEY_DIR/$TODAY.json" 2>/dev/null || true)"
    case "$prev" in
        ok|failed|aborted) skip_if "once: $TODAY のジャーニーはすでに回った($prev) — 1 日に 1 回(同じ計画でまた登録しない)" ;;
    esac
}

# ── 計画 ─────────────────────────────────────────────────────────
products() {   # 合成商品 id — カンマ区切り
    if [ -n "${JOURNEY_PRODUCTS:-}" ]; then
        printf '%s' "$JOURNEY_PRODUCTS"
    elif [ -f "$JOURNEY_DIR/products.txt" ]; then
        grep -Ev '^\s*(#|$)' "$JOURNEY_DIR/products.txt" | tr -d ' \t\r' | paste -sd, -
    fi
}

salt_file() {   # シードのソルト — リポジトリの外、最初に一度作る。出力しない
    local f="$JOURNEY_DIR/salt"
    if [ ! -s "$f" ]; then
        mkdir -p "$JOURNEY_DIR"
        ( umask 077; head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$f" )
        ok "ソルトを作った($f — 600、消すとその日の計画が変わる)" >&2
    fi
    printf '%s' "$f"
}

build_plan() {   # build_plan <出力ファイル>
    local list count
    list="$(products)"
    [[ "$list" =~ ^([A-Za-z0-9_-]+(,[A-Za-z0-9_-]+)*)?$ ]] || die "合成商品 id は英字 · 数字 · - · _ (カンマ区切り) — products.txt · JOURNEY_PRODUCTS"
    count=0
    [ -z "$list" ] || count="$(printf '%s' "$list" | tr ',' '\n' | grep -c .)"
    python3 -I "$PLANNER" plan --date "$TODAY" --salt-file "$(salt_file)" --state "$JOURNEY_DIR/state.json" --products "$count" \
        --cap "$ACCOUNT_CAP" --withdraw-age "$WITHDRAW_AGE_DAYS" --only "$ONLY" > "$1"
    PRODUCT_LIST="$list"
}

show_plan() {
    python3 -I - "$1" <<'PY'
import json, sys
p = json.load(open(sys.argv[1], encoding="utf-8"))
names = {"signups": "登録", "withdrawals": "退会", "searches": "検索", "purchases": "購入", "reviews": "レビュー"}
print("  · %s — シード %s" % (p["date"], p["seed"]))
print("  · 引いた数: " + " · ".join("%s %d" % (names[k], v) for k, v in p["drawn"].items()))
print("  · 行う数:   " + " · ".join("%s %d" % (names[k], v) for k, v in p["counts"].items()))
for r in p["reduced"]:
    print("  · %s: %s %d → %d (%s)" % ("減らした" if r["to"] < r["from"] else "変えた", names[r["step"]], r["from"], r["to"], r["why"]))
ends = {}
for x in p["purchases"]:
    ends[x["ending"]] = ends.get(x["ending"], 0) + 1
if ends:
    print("  · 結末: " + " · ".join("%s %d" % (k, ends[k]) for k in sorted(ends)))
print("  · 追う注文 %d · レビュー候補 %d" % (len(p["followups"]), len(p["reviews"]["candidates"])))
PY
}

cmd_plan() {
    detect_env
    local tmp; tmp="$(mktemp)"
    build_plan "$tmp"
    say "今日の計画 — 何も送らない"
    show_plan "$tmp"
    [ -n "$PRODUCT_LIST" ] || warn "合成商品がない($JOURNEY_DIR/products.txt) — 購入 · レビューは行わない"
    rm -f "$tmp"
}

# record <result> <理由> [要約ファイル]
record() {
    local textfile="-"
    if [ "$TEXTFILE_DIR" != "-" ]; then
        if [ -d "$TEXTFILE_DIR" ]; then textfile="$TEXTFILE_DIR"; else warn "textfile ディレクトリがない($TEXTFILE_DIR) — 指標は書かない(実習なら TEXTFILE_DIR=-)"; fi
    fi
    python3 -I "$PLANNER" record --dir "$JOURNEY_DIR" --textfile "$textfile" --result "$1" --reason "$2" --summary "${3:-}" \
        --now "$(now_epoch)" --git "$(git -C "$REPO" rev-parse --short=12 HEAD 2>/dev/null || echo '?')" --prod "$PROD" --keep "$KEEP_DAYS"
}

ledger_unbalanced() {   # 終わった後 — 元帳の均衡が崩れていればその数(ないか問い合わせられなければ 0)
    [ -n "$PROM" ] || { echo 0; return 0; }
    curl -fsS --max-time 10 -G "$PROM/api/v1/query" --data-urlencode 'query=max(order_ledger_unbalanced)' 2>/dev/null \
        | python3 -I -c '
import json, sys
try:
    res = json.load(sys.stdin).get("data", {}).get("result", [])
    print(int(float(res[0]["value"][1])) if res else 0)
except Exception:
    print(0)' 2>/dev/null || echo 0
}

cmd_run() {
    detect_env
    lock
    say "毎日の合成顧客ジャーニー — $([ "$PROD" = 1 ] && echo 運用 || echo 実習) · $TODAY · $(utc '%H:%M') UTC"
    check_switch
    check_once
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
    ok "点検通過"
    local run_dir="$JOURNEY_DIR/runs/$(utc %Y%m%dT%H%M%S)"
    mkdir -p "$run_dir"
    build_plan "$run_dir/journey-plan.json"
    show_plan "$run_dir/journey-plan.json"
    [ -n "$PRODUCT_LIST" ] || warn "合成商品がない($JOURNEY_DIR/products.txt) — 購入 · レビューは行わない"

    local rc=0
    set +e
    K6_SECRET_ENV="SYNTHETIC_JOURNEY_KEY" K6_SECRET_NAME="$SECRET" K6_EXTRA_FILES="$run_dir/journey-plan.json" APP_NS="$NS" \
        "$K6" run --summary-export "$run_dir/summary.json" -e "GATEWAY=$GATEWAY" -e "SYNTHETIC=daily-journey" \
        -e "PRODUCTS=$PRODUCT_LIST" -e "PACE=$PACE" "$HERE/k6/journey.js" > "$run_dir/k6.log" 2>&1
    rc=$?
    set -e
    grep -v 'JOURNEY %7B' "$run_dir/k6.log" | tail -n 15 | sed 's/^/    /' || true

    python3 -I "$PLANNER" apply --date "$TODAY" --state "$JOURNEY_DIR/state.json" --plan "$run_dir/journey-plan.json" \
        --log "$run_dir/k6.log" --k6-exit "$rc" > "$run_dir/result.json" || { record failed "判定ツールが失敗した(k6 終了 $rc)" || true; return 1; }
    local result="ok" reason="" bad
    bad="$(ledger_unbalanced)"
    if [ "${bad:-0}" -gt 0 ]; then
        result="failed"; reason="元帳の均衡が崩れた(order_ledger_unbalanced $bad) — docs/127"
    fi
    record "$result" "$reason" "$run_dir/result.json" || return 1
}

unit_service() {
    cat <<EOF
[Unit]
Description=ecommerce-msa — 毎日の合成顧客ジャーニー(ops/80 run, docs/133)
[Service]
Type=oneshot
WorkingDirectory=$REPO
Environment=KUBECONFIG=$1
Environment=PATH=$HOME/.local/bin:/usr/local/bin:/usr/bin:/bin
Environment=JOURNEY_DIR=$JOURNEY_DIR
Environment=TEXTFILE_DIR=$TEXTFILE_DIR
ExecStart=$HERE/80-daily-journey.sh run
TimeoutStartSec=4500
EOF
}

unit_timer() {
    cat <<'EOF'
[Unit]
Description=ecommerce-msa — 毎日の合成顧客ジャーニー 21:00 UTC(ops/80, docs/133 §6)
[Timer]
OnCalendar=*-*-* 21:00:00 UTC
Persistent=false
AccuracySec=1min
[Install]
WantedBy=timers.target
EOF
}

cmd_timer_on() {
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
    ok "タイマー $UNIT.timer — 毎日 21:00 UTC($SYSTEMD_USER_DIR)"
    if command -v loginctl >/dev/null 2>&1; then
        loginctl enable-linger "$(id -un)" 2>/dev/null && ok "linger 有効(ログアウトしても動く)" || warn "loginctl enable-linger 失敗 — ログインしている間だけ動く"
    fi
    systemctl --user list-timers "$UNIT.timer" --no-pager 2>/dev/null || true
}

cmd_timer_off() {
    systemctl --user disable --now "$UNIT.timer" && ok "タイマーを止めた — 再開は ./ops/80-daily-journey.sh timer-on"
    warn "タイマーを止めたまま 1 日たつと SyntheticJourneyMissing が鳴る — 長引くなら指標ファイルも片付ける($TEXTFILE_DIR/$PROM_FILE)"
}

cmd_report() {
    systemctl --user list-timers "$UNIT.timer" --no-pager 2>/dev/null || echo "  (タイマーなし)"
    if [ -f "$JOURNEY_DIR/runs.jsonl" ]; then
        say "直近 7 回($JOURNEY_DIR/runs.jsonl)"
        tail -n 7 "$JOURNEY_DIR/runs.jsonl" | python3 -I -c '
import json, sys
for line in sys.stdin:
    r = json.loads(line)
    print("  %s  %s" % (r.get("at", "?"), "ack" if r.get("ack") else "%-8s %s" % (r.get("result", "?"), r.get("reason") or "")))'
    else
        echo "  (まだ実行なし)"
    fi
    local latest; latest="$(ls -1 "$JOURNEY_DIR" 2>/dev/null | grep -E '^[0-9]{4}-[0-9]{2}-[0-9]{2}\.json$' | sort | tail -1 || true)"
    if [ -n "$latest" ]; then
        say "最後の日($JOURNEY_DIR/$latest)"
        python3 -I - "$JOURNEY_DIR/$latest" <<'PY'
import json, sys
r = json.load(open(sys.argv[1], encoding="utf-8"))
print("  · %s — %s %s" % (r.get("date"), r.get("result"), r.get("reason") or ""))
for step, by in (r.get("steps") or {}).items():
    if sum(by.values()):
        print("  · %-10s 成功 %d · 失敗 %d · 遅い %d · 不足 %d" % (step, by.get("ok", 0), by.get("failed", 0), by.get("slow", 0), by.get("short", 0)))
for p in (r.get("problems") or [])[:10]:
    print("  ✗ " + p)
if "accounts" in r:
    print("  · 合成アカウント %d · 追っている注文 %d" % (r["accounts"], r.get("open_orders", 0)))
PY
    fi
    [ ! -f "$TEXTFILE_DIR/$PROM_FILE" ] || { say "指標($TEXTFILE_DIR/$PROM_FILE)"; grep -v '^#' "$TEXTFILE_DIR/$PROM_FILE" | grep -v ' 0$' | sed 's/^/  /'; }
}

cmd_ack() {
    mkdir -p "$JOURNEY_DIR"
    python3 -I -c 'import json, sys, datetime; print(json.dumps({"ack": True, "at": datetime.datetime.fromtimestamp(int(sys.argv[1]), datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")}))' \
        "$(now_epoch)" >> "$JOURNEY_DIR/runs.jsonl"
    ok "失敗の記録を確認済みにした — 次の実行からまた回る"
}

case "${1:-}" in
    plan) cmd_plan ;;
    run) cmd_run ;;
    report) cmd_report ;;
    timer-on) cmd_timer_on ;;
    timer-off) cmd_timer_off ;;
    ack) cmd_ack ;;
    *) usage ;;
esac
