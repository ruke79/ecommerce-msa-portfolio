#!/usr/bin/env bash
# 運用アクション 63 — デプロイ前の手動バックアップ(~/backups/pre-<バージョン>-<UTC>)の保管整理 (4 段階 ⑥, docs/22 §2-2)
#
# デプロイ前バックアップ(docs/72 §3・docs/85 — 物理・論理・Mongo、一つ約 5.5G)はこれまで誰も消さなかった — '毎月整理' は実際にはなく
# 2026-11-21 に 9 個・34G が溜まってディスクが 87% だった。方針は人が決め、削除は自動で(Google SRE — トイル・データ完全性の章):
#
#   残す    · 最新 KEEP(既定 2)個 — 経過日数に関係なく(取ったばかりのもの・直前のもの)
#           · MIN_AGE_DAYS(既定 7)日に満たないもの — ノード外への取得(毎日)がその間に何度も取得する
#           · 名前が pre-<バージョン>-<YYYYMMDDTHHMMSSZ> でないもの・シンボリックリンク・ディレクトリでないもの — 知らないものは消さない
#   消す    · それ以外(古く、最新 KEEP 個の外)
#
# 本番ノードはノード外のコピーを直接確認できない — 受け取る側のキーはわざと読み取り専用だ(本番ノードが破られてもコピーを消せないように)。
# 代わりに受け取る側の失敗が見える(systemd タイマーの失敗・'status') — 7 日あればその間に毎日の取得が何度も回る。
#
#   ./ops/63-predeploy-backups.sh list             # 何があり何を消すか(消さない)
#   ./ops/63-predeploy-backups.sh prune            # 計算だけ(dry-run)
#   APPLY=1 ./ops/63-predeploy-backups.sh prune    # 消す — ops/28 が本番デプロイ成功後に呼ぶ(PREDEPLOY_PRUNE=0 なら呼ばない)
#
# 環境変数: PREDEPLOY_ROOT=~/backups · KEEP=2(1 以上) · MIN_AGE_DAYS=7(1 以上) · APPLY= · NOW_EPOCH(試験)
#
set -euo pipefail

ACTION="${1:-list}"
ROOT="${PREDEPLOY_ROOT:-$HOME/backups}"
KEEP="${KEEP:-2}"
MIN_AGE_DAYS="${MIN_AGE_DAYS:-7}"
NOW="${NOW_EPOCH:-$(date -u +%s)}"

die() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

[[ "$KEEP" =~ ^[0-9]+$ ]] && [ "$KEEP" -ge 1 ] || die "KEEP は 1 以上 — 最新のバックアップは常に残す"
[[ "$MIN_AGE_DAYS" =~ ^[0-9]+$ ]] && [ "$MIN_AGE_DAYS" -ge 1 ] || die "MIN_AGE_DAYS は 1 以上"
[ -d "$ROOT" ] || { echo "デプロイ前バックアップのディレクトリがない: $ROOT — 整理するものなし"; exit 0; }

NAME_RE='^pre-[A-Za-z0-9._-]+-(20[0-9]{2})([0-9]{2})([0-9]{2})T([0-9]{2})([0-9]{2})([0-9]{2})Z$'

# "<epoch> <名前>" — 形の合うディレクトリだけ(シンボリックリンクは -type d に掛からない)、古いものから
entries() {
    local d name
    while IFS= read -r d; do
        name="$(basename "$d")"
        if [[ "$name" =~ $NAME_RE ]]; then
            printf '%s %s\n' "$(date -u -d "${BASH_REMATCH[1]}-${BASH_REMATCH[2]}-${BASH_REMATCH[3]}T${BASH_REMATCH[4]}:${BASH_REMATCH[5]}:${BASH_REMATCH[6]}Z" +%s)" "$name"
        fi
    done < <(find "$ROOT" -mindepth 1 -maxdepth 1 -type d -name 'pre-*' 2>/dev/null)
}

plan() {   # 一行に "<決定> <名前> <経過日数>" — 決定: keep-newest · keep-young · delete
    local list n i=0 epoch name age
    list="$(entries | sort -n)"
    [ -n "$list" ] || return 0
    n="$(printf '%s\n' "$list" | wc -l | tr -d ' ')"
    while read -r epoch name; do
        i=$((i + 1))
        age=$(( (NOW - epoch) / 86400 ))
        if [ $((n - i)) -lt "$KEEP" ]; then
            echo "keep-newest $name $age"
        elif [ "$age" -lt "$MIN_AGE_DAYS" ]; then
            echo "keep-young $name $age"
        else
            echo "delete $name $age"
        fi
    done <<< "$list"
}

show() {
    local decision name age size
    printf '%-12s %-48s %5s %8s\n' "決定" "名前" "経過(日)" "サイズ"
    while read -r decision name age; do
        size="$(du -sh "$ROOT/$name" 2>/dev/null | cut -f1)"
        printf '%-12s %-48s %5s %8s\n' "$decision" "$name" "$age" "${size:--}"
    done < <(plan)
}

prune() {
    local decision name age removed=0 kept=0
    show
    while read -r decision name age; do
        if [ "$decision" != "delete" ]; then kept=$((kept + 1)); continue; fi
        if [ "${APPLY:-}" = "1" ]; then
            # もう一度 — 名前の形・ディレクトリ・リンクでない・ROOT の直下(パス操作の防止)
            [[ "$name" =~ $NAME_RE ]] && [ -d "$ROOT/$name" ] && [ ! -L "$ROOT/$name" ] || { echo "スキップ(形が違う): $name" >&2; continue; }
            rm -rf -- "${ROOT:?}/$name"
            removed=$((removed + 1))
        fi
    done < <(plan)
    if [ "${APPLY:-}" = "1" ]; then
        echo "デプロイ前バックアップ整理: 削除 $removed · 保持 $kept (最新 $KEEP 個 · ${MIN_AGE_DAYS}日経っていないもの) — ディスク $(df -h "$ROOT" | awk 'NR==2 {print $5}')"
    else
        echo "dry-run — 削除しなかった。削除するには APPLY=1"
    fi
}

case "$ACTION" in
    list)  show ;;
    prune) prune ;;
    help|-h|--help) sed -n '2,24p' "$0" ;;
    *) die "不明な動作: $ACTION (list · prune)" ;;
esac
