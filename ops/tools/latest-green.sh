#!/usr/bin/env bash
#
# 既定ブランチの最も新しい「緑」のコミット — build.yml の push 実行が成功で終わったもの(= イメージ発行 · リリース候補まで、docs/36)の SHA 12 文字。
# ops/28 の `latest` が呼ぶ(4 段階 ② — デプロイする SHA を Actions 画面で探して書き写す手作業をなくす)。
#
#   ops/tools/latest-green.sh                 # → a1b2c3d4e5f6
#   BRANCH=… WORKFLOW=build.yml API=https://api.github.com ops/tools/latest-green.sh
#
# トークン: GITHUB_TOKEN、なければ git の資格情報ストア(github.com) — 本番ノードは git fetch に使うその資格情報。**出力しない**。
# 必要な権限: Actions の読み取り(非公開リポジトリ)。失敗すると終了コード 1 · 理由は stderr。
set -euo pipefail

BRANCH="${BRANCH:-main}"
WORKFLOW="${WORKFLOW:-build.yml}"
API="${API:-https://api.github.com}"

die() { printf 'latest-green: %s\n' "$*" >&2; exit 1; }

remote="$(git remote get-url origin 2>/dev/null)" || die "origin リモートがない"
# https://github.com/owner/repo(.git) · git@github.com:owner/repo(.git) · https://user@github.com/owner/repo
repo="$(printf '%s' "$remote" | sed -E 's#^(https?://([^@/]+@)?github\.com/|git@github\.com:)##; s#\.git$##; s#/+$##')"
case "$repo" in */*) ;; *) die "origin が GitHub リポジトリではない: $remote" ;; esac

token="${GITHUB_TOKEN:-}"
if [ -z "$token" ]; then
    token="$(printf 'protocol=https\nhost=github.com\n\n' | GIT_TERMINAL_PROMPT=0 git credential fill 2>/dev/null \
        | sed -n 's/^password=//p' || true)"
fi
[ -n "$token" ] || die "GitHub トークンがない — GITHUB_TOKEN を渡すか git の資格情報(github.com)を置く"

branch_q="$(python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$BRANCH")"
url="$API/repos/$repo/actions/workflows/$WORKFLOW/runs?branch=$branch_q&event=push&status=success&per_page=1"

# トークンは curl の設定(標準入力)でだけ渡す — コマンドライン(ps)に残さない。
body="$(printf 'header = "Authorization: Bearer %s"\n' "$token" \
    | curl -fsS --max-time 20 -K - -H "Accept: application/vnd.github+json" -H "X-GitHub-Api-Version: 2022-11-28" "$url")" \
    || die "GitHub API 呼び出し失敗(権限 · ネットワーク) — $API/repos/$repo/actions/workflows/$WORKFLOW"

sha="$(printf '%s' "$body" | python3 -c '
import json, re, sys
runs = json.load(sys.stdin).get("workflow_runs") or []
s = runs[0].get("head_sha", "") if runs else ""
print(s[:12] if re.fullmatch(r"[0-9a-f]{40}", s) else "")
')"
[ -n "$sha" ] || die "$BRANCH に成功した $WORKFLOW push 実行がない"
printf '%s\n' "$sha"
