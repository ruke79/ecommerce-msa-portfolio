#!/usr/bin/env bash
# 今生きている ops/28 の実行一覧 — ops/28 の開始時の検査 · ops/70 の「デプロイ中」点検が共に使う(docs/93 §0-5 ⑦)
#
# なぜ: 2026-12-07 11:57 UTC の `ops/28 local latest` がイメージ確認の段階で Ctrl+Z で止まったまま 5 日残った。ops/28 にはロックが
#   なく 12:07 の二つ目の実行が警告なく起動し(最初の実行が適用前なので事故はなかった)、12-12 の ops/70 はその止まったプロセスを
#   「デプロイ中」と見て試験をスキップした。デプロイ記録 · prod/* タグは適用後にだけ残り、止まった実行は痕跡がない。
#
# 使い方: ops/tools/deploy-running.sh [--exclude-pgid <PGID>]
#   一行に一つ: <PID> <PGID> <STAT> <経過秒> <コマンドライン>   — STAT に T があれば止まった(Ctrl+Z)実行
#   --exclude-pgid: 呼ぶ側自身(同じプロセスグループ — $(…) のサブシェルも同じコマンドラインなので除く必要がある)
# 選ぶもの: インタープリター(bash · sh — `bash -x` のようなオプションも)がそのスクリプトを実行するプロセスだけ — `less ops/28-deploy.sh` · `vim …` · grep ではない。
# 環境変数: DEPLOY_SCRIPT_NAME=28-deploy.sh(試験は別の名前を使う)
# 試験: DeployConcurrentRunScriptTest · DailyLoadScriptTest
set -uo pipefail

NAME="${DEPLOY_SCRIPT_NAME:-28-deploy.sh}"
EXCLUDE=""
if [ "${1:-}" = "--exclude-pgid" ]; then EXCLUDE="${2:-}"; fi

re="^([^ ]*/)?(ba)?sh (-[^ ]+ )*([^ ]*/)?$(printf '%s' "$NAME" | sed 's/[.]/\\./g')( |\$)"
# 正規表現は ENVIRON で渡す — awk -v はバックスラッシュを解いて `\.` が任意の文字になってしまう
ps -eo pid=,pgid=,stat=,etimes=,args= 2>/dev/null | RE="$re" EX="$EXCLUDE" awk '
    { pid = $1; pg = $2; st = $3; et = $4
      a = $0; sub(/^ *[0-9]+ +[0-9]+ +[^ ]+ +[0-9]+ +/, "", a)
      if (a ~ ENVIRON["RE"] && pg != ENVIRON["EX"]) print pid, pg, st, et, a }'
