#!/usr/bin/env bash
# 検証モード — 本番と同じノード 4 台を月に決めた時間だけ立てて消す(docs/143 §6)。
# 常時起動だと月 約 $530 ~ 580 なので、起動した時間だけ払う(1 時間 約 $0.7 — ソウル定価の概算) · 月 100 時間 ≈ $70。
#
# 使い方:
#   ./ops/aws-prod/verify.sh status   # 今月(UTC)使った時間 · 概算金額 · 起動中か
#   ./ops/aws-prod/verify.sh up       # 上限内なら apply(確認は terraform が聞く) — 開始時刻を先に記録する
#   ./ops/aws-prod/verify.sh down     # トークンパラメータ削除 → destroy — 終了時刻を記録する
#
# 環境変数: VARS(既定 verify.tfvars) · HOURS_LIMIT(100) · HOURLY_USD(0.70) · HOURS_LOG(~/.ecommerce-msa/aws-prod-verify-hours.log)
#           TERRAFORM(terraform) · TF_VERIFY_WORKSPACE(verify — 本番の状態ファイルと混ざらないように、default は拒否)
# 時間は保守的に数える: up は apply を始める前に、down は destroy が成功した後に記録する。
# 記録はこの機械のファイルだけ — 別の PC で立てた時間は分からない(そのときは AWS 予算アラート · Cost Explorer を見る)。
set -euo pipefail
cd "$(dirname "$0")"

ACTION="${1:-status}"
VARS="${VARS:-verify.tfvars}"
LIMIT="${HOURS_LIMIT:-100}"
RATE="${HOURLY_USD:-0.70}"
LOG="${HOURS_LOG:-$HOME/.ecommerce-msa/aws-prod-verify-hours.log}"
TF="${TERRAFORM:-terraform}"
WS="${TF_VERIFY_WORKSPACE:-verify}"
NOW="${NOW_EPOCH:-$(date -u +%s)}" # テストが時刻を決める

die() { echo "verify: ✗ $*" >&2; exit 1; }
[ "$WS" != "default" ] || die "ワークスペース default は本番の状態 — 検証は別のワークスペースで"
mkdir -p "$(dirname "$LOG")"
touch "$LOG"

# 今月(UTC)使った秒 · 今起動中か — 'epoch up' · 'epoch down' の行を対にし、月初で切る(macOS にもある python3 で)
read -r USED_SEC RUNNING < <(python3 - "$LOG" "$NOW" <<'PY'
import sys, datetime
log, now = sys.argv[1], int(sys.argv[2])
d = datetime.datetime.fromtimestamp(now, datetime.timezone.utc)
start = int(datetime.datetime(d.year, d.month, 1, tzinfo=datetime.timezone.utc).timestamp())
used, opened = 0, None
for line in open(log):
    parts = line.split()
    if len(parts) != 2 or not parts[0].isdigit():
        continue
    t, ev = int(parts[0]), parts[1]
    if ev == "up" and opened is None:
        opened = t
    elif ev == "down" and opened is not None:
        used += max(0, t - max(opened, start)) if t > start else 0
        opened = None
if opened is not None:
    used += max(0, now - max(opened, start))
print(used, 1 if opened is not None else 0)
PY
)
USED_H=$(python3 -c "print(f'{$USED_SEC/3600:.1f}')")
COST=$(python3 -c "print(f'{$USED_SEC/3600*$RATE:.0f}')")
OVER=$(python3 -c "print(1 if $USED_SEC >= $LIMIT*3600 else 0)")

tf_ready() {
  [ -d .terraform ] || "$TF" init -input=false >/dev/null
  "$TF" workspace select -or-create "$WS" >/dev/null
}

case "$ACTION" in
  status)
    echo "verify: 今月 $USED_H / $LIMIT 時間 · 概算 \$$COST(1 時間 \$$RATE) · $([ "$RUNNING" = 1 ] && echo '今起動中 — 終わったら down' || echo '停止している')"
    ;;
  up)
    [ -f "$VARS" ] || die "$VARS がない — cp verify.tfvars.example verify.tfvars"
    [ "$RUNNING" = 0 ] || die "既に起動している(記録上) — 先に down"
    [ "$OVER" = 0 ] || die "今月の上限 $LIMIT 時間を使い切った($USED_H 時間) — 来月に、または HOURS_LIMIT を上げる"
    echo "verify: 今月 $USED_H / $LIMIT 時間 — apply を始める(開始時刻を先に記録する)"
    echo "$NOW up" >>"$LOG"
    tf_ready
    "$TF" apply -var-file="$VARS"
    echo "verify: ✓ 起動した — 使い終わったら ./ops/aws-prod/verify.sh down"
    ;;
  down)
    [ -f "$VARS" ] || die "$VARS がない"
    tf_ready
    # 参加トークンのパラメータは Terraform の管理外(サーバーが書く) — 名前は出力から、値は読まない
    PARAM=$("$TF" output -raw token_parameter 2>/dev/null || true)
    if [ -n "$PARAM" ] && command -v aws >/dev/null 2>&1; then
      REGION=$(sed -n 's/^region *= *"\(.*\)"/\1/p' "$VARS" | head -1)
      aws ssm delete-parameter --region "${REGION:-ap-northeast-2}" --name "$PARAM" >/dev/null 2>&1 \
        && echo "verify: トークンパラメータを削除" || echo "verify: トークンパラメータは既にない(または消せなかった) — $PARAM"
    fi
    "$TF" destroy -var-file="$VARS"
    if [ "$RUNNING" = 1 ]; then echo "${NOW_DOWN_EPOCH:-$(date -u +%s)} down" >>"$LOG"; fi
    echo "verify: ✓ 停止した — $(./verify.sh status 2>/dev/null | sed 's/^verify: //')"
    ;;
  *)
    die "使い方: $0 status|up|down"
    ;;
esac
