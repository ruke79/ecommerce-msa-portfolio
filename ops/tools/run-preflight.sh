#!/usr/bin/env bash
# 毎日回る試験の開始前の点検五つ — ops/70(毎日のトラフィック試験、docs/106 §3) · ops/80(毎日の合成顧客ジャーニー、docs/133 §6)が共用する。
#
# source して使う(単独では回さない)。引っかかれば SKIP に最初の理由を残す — スキップは失敗ではない。
# 呼ぶ側が決めておくもの: NS · REPO · PROM · ALERTMANAGER · CUSTOMER_MAX_RPS · DEPLOY_QUIET_MINUTES · DEPLOY_STALE_HOURS ·
#   now_epoch · utc(関数) · PREFLIGHT_OWN_ALERTS(自分のアラート名の先頭 — そのアラートでは飛ばさない、停止が続くのは ④ が受け持つ) ·
#   PREFLIGHT_RUNS(実行記録 runs.jsonl — ④ が読む) · PREFLIGHT_ACK(④ を解くコマンド — 案内文に使う)

# ── 開始前の点検 — 引っかかれば SKIP に理由 ─────────────────────────────────────
SKIP=""
skip_if() { [ -n "$SKIP" ] || SKIP="$1"; }

check_window() {   # ⑤
    local hhmm; hhmm="${UTC_HHMM:-$(utc %H%M)}"
    if [ "$((10#$hhmm))" -ge 200 ] && [ "$((10#$hhmm))" -lt 600 ]; then
        skip_if "window: バックアップ · 整理 · 自動補完ビルドの静かな窓(02:00 ~ 06:00 UTC) — 現在 ${hhmm:0:2}:${hhmm:2:2}"
    fi
}

check_deploy() {   # ①
    # 生きている ops/28 — 止まった(Ctrl+Z)実行 · 古い実行は別に知らせる(docs/93 §0-5 ⑦): 2026-12-12 に 12-07 の止まった実行が
    # 5 日目も「回っている」と見えて理由が分からなかった。どちらでもスキップ — 続けるとデプロイが続くので人が片付ける。
    local d_pid d_pg d_st d_et d_args
    if read -r d_pid d_pg d_st d_et d_args < <(bash "$REPO/ops/tools/deploy-running.sh" | head -1) && [ -n "$d_pid" ]; then
        if [[ "$d_st" == *T* ]]; then
            skip_if "deploy: 止まった(Ctrl+Z) ops/28 — PID $d_pid · $(( d_et / 3600 )) 時間前に開始、片付け: kill -KILL -- -$d_pg (続けるとデプロイが続く)"
        elif [ "$d_et" -ge $(( DEPLOY_STALE_HOURS * 3600 )) ]; then
            skip_if "deploy: ops/28 が $(( d_et / 3600 )) 時間回っている(PID $d_pid、${DEPLOY_STALE_HOURS} 時間超)— 引っかかっていないか確認"
        else
            skip_if "deploy: ops/28 が回っている(PID $d_pid · $(( d_et / 60 )) 分目)"
        fi
        return 0
    fi
    local newest age
    newest="$(git -C "$REPO" tag -l 'prod/*' 2>/dev/null | sed -nE 's#^prod/([0-9]{8})-([0-9]{4})-.*#\1 \2#p' | sort | tail -1)"
    if [ -n "$newest" ]; then
        local e; e="$(date -u -d "${newest:0:8} ${newest:9:2}:${newest:11:2}" +%s 2>/dev/null || echo 0)"
        age=$(( ($(now_epoch) - e) / 60 ))
        if [ "$e" -gt 0 ] && [ "$age" -ge 0 ] && [ "$age" -lt "$DEPLOY_QUIET_MINUTES" ]; then
            skip_if "deploy: デプロイタグが ${age} 分前(${DEPLOY_QUIET_MINUTES} 分以内) — 新しい Pod がウォームアップ中"; return 0
        fi
    fi
    if kubectl -n "$NS" get configmap hpa-trial >/dev/null 2>&1; then   # ops/68 の MARKER_CM と同じ名前(HpaTrialScriptTest)
        skip_if "deploy: HPA 実験中(ConfigMap hpa-trial — ops/68 down の後にもう一度)"; return 0
    fi
    local rolling
    # 名前|世代|観測した世代|望む数|新しい版の数|使える数 — 空欄(0 個)があるので区切り文字で切る
    rolling="$(kubectl -n "$NS" get deploy -o jsonpath='{range .items[*]}{.metadata.name}|{.metadata.generation}|{.status.observedGeneration}|{.spec.replicas}|{.status.updatedReplicas}|{.status.availableReplicas}{"\n"}{end}' 2>/dev/null \
        | awk -F'|' 'NF == 6 && ($2 != $3 || ($4 + 0) != ($5 + 0) || ($4 + 0) != ($6 + 0)) { printf "%s ", $1 }')"
    [ -z "$rolling" ] || skip_if "deploy: 準備ができていない · ロールアウト中の Deployment — ${rolling% }"
}

check_alerts() {   # ②
    [ -n "$ALERTMANAGER" ] || return 0
    local body names
    if ! body="$(curl -fsS --max-time 10 "$ALERTMANAGER/api/v2/alerts?active=true&silenced=false&inhibited=false" 2>/dev/null)"; then
        skip_if "alerts: Alertmanager($ALERTMANAGER)に届かなかった — 警報の状態が分からずサイレンスもかけられない"; return 0
    fi
    names="$(printf '%s' "$body" | python3 -I -c '
import json, sys
try:
    alerts = json.load(sys.stdin)
except Exception:
    print("?"); sys.exit(0)
out = sorted({a.get("labels", {}).get("alertname", "?") for a in alerts
              # SloErrorBudgetHalfSpent: 14 日予算の半分 —「大きなデプロイを延ばす」という遅い信号で、数日 〜 2 週間鳴っている。今の不調は
              # 消費率アラートが捕まえる; これで止めるとその間毎日の試験が丸ごと抜けた(2026-11-29 最初の実行)。Exhausted はそのまま止める。
              # DailyLoad*: この試験自身のアラート — 中断した翌日に DailyLoadAborted が鳴ってその場で飛ばしていて、ack の後の手動実行も
              # 止められた(2026-12-01 A 回)。中断の連続は ④(直前 2 回 · ack)が受け持つ。
              # …Missing の二つ: その試験が一日以上成功していないというだけで、顧客の異常の信号ではない。片方のタイマーを切っておくと(ops/70 がそう)
              # 他方が永久にスキップされ(2026-12-29 の本番での最初の旅)、二つが互いを止め合うと自然には解けない。
              if a.get("labels", {}).get("alertname") not in ("Watchdog", "InfoInhibitor", "SloErrorBudgetHalfSpent",
                                                             "DailyLoadMissing", "SyntheticJourneyMissing")
              and not a.get("labels", {}).get("alertname", "").startswith(sys.argv[1])
              and a.get("labels", {}).get("severity") != "info"})
print(" ".join(out))' "$PREFLIGHT_OWN_ALERTS")"
    [ -z "$names" ] || skip_if "alerts: 鳴っている警報 — $names"
}

check_customers() {   # ③
    # 顧客だけ数える — 合成リクエスト(ほかの試験 · プローブ, docs/118)まで数えると試験が重なった時間を「顧客が多い」と誤ってスキップする。
    [ -n "$PROM" ] || return 0
    local v
    if ! v="$(curl -fsS --max-time 10 -G "$PROM/api/v1/query" --data-urlencode 'query=sum(rate(spring_cloud_gateway_requests_seconds_count{traffic!="synthetic"}[10m]))' 2>/dev/null \
        | python3 -I -c '
import json, sys
r = json.load(sys.stdin)
res = r.get("data", {}).get("result", []) if r.get("status") == "success" else None
if res is None:
    sys.exit(1)
print(float(res[0]["value"][1]) if res else 0.0)')"; then
        skip_if "customers: Prometheus($PROM)に問い合わせられなかった — 客の数が分からない"; return 0
    fi
    if python3 -I -c 'import sys; sys.exit(0 if float(sys.argv[1]) > float(sys.argv[2]) else 1)' "$v" "$CUSTOMER_MAX_RPS"; then
        skip_if "customers: 直近 10 分のゲートウェイ要求 毎秒 $(printf '%.1f' "$v") > $CUSTOMER_MAX_RPS — 客の多い時間"
    fi
}

check_aborts() {   # ④
    [ -f "$PREFLIGHT_RUNS" ] || return 0
    local n
    n="$(python3 -I -c '
import json, sys
bad = 0
for line in open(sys.argv[1], encoding="utf-8"):
    try:
        r = json.loads(line)
    except Exception:
        continue
    if r.get("ack"):
        bad = 0
    elif r.get("result") in ("aborted", "failed"):
        bad += 1
    elif r.get("result") == "ok":
        bad = 0
print(bad)' "$PREFLIGHT_RUNS")"
    [ "$n" -lt 2 ] || skip_if "aborts: 直前 $n 回が中断 — 原因を見た後 $PREFLIGHT_ACK"
}
