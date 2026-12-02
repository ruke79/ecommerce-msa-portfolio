#!/usr/bin/env bash
# 運用アクション ⑩ — MongoDB バックアップ + 復元検証 (docs/15 §3、C3 等級)
#
# 対象: chat-service の会話記録。損失許容(RPO) 24 時間、復旧目標(RTO) 8 時間 — C1(金銭)より
#       緩いが **再生成できない** データだ。Elasticsearch のインデックスのように作り直せない。
#
# このスクリプトはバックアップだけをしない。取ったダンプを **空のインスタンスに実際に復元してドキュメント数を照合** する。
# 復元してみていないダンプはバックアップではない(ops/09 と同じ原則)。
#
# 使い方:
#   MONGO_URI='mongodb://admin:pw@localhost:27017/?authSource=admin' \
#     BACKUP_ROOT=/var/backups/mongo ./ops/10-backup-mongo.sh
#   ACTION=restore RESTORE_FROM=/var/backups/mongo/20260728T031500Z TARGET_URI=... ./ops/10-backup-mongo.sh
#   VERIFY=0 ...        # 復元検証を省略(速いが推奨しない)
#   DRY_RUN=1 ...
set -euo pipefail

ACTION="${ACTION:-backup}"          # backup | restore
MONGO_URI="${MONGO_URI:?MONGO_URI を指定してください}"
DB_NAME="${DB_NAME:-chat}"
BACKUP_ROOT="${BACKUP_ROOT:-/var/backups/mongodb}"
RETENTION_DAYS="${RETENTION_DAYS:-30}"
VERIFY="${VERIFY:-1}"
DRY_RUN="${DRY_RUN:-0}"
METRICS_DIR="${METRICS_DIR:-}"
# 検証用の一時インスタンス。docker がなければ VERIFY=0 にして別の環境で確認する必要がある。
MONGO_IMAGE="${MONGO_IMAGE:-${TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX:-}mongo:7}"

RESTORE_FROM="${RESTORE_FROM:-}"
TARGET_URI="${TARGET_URI:-}"

log()  { printf '\n>>> %s\n' "$*"; }
info() { printf '    %s\n' "$*"; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
run()  { if [ "$DRY_RUN" = "1" ]; then printf '[DRY_RUN] %s\n' "$*"; else eval "$@"; fi; }

command -v mongodump  >/dev/null || die "mongodump が必要です (mongodb-database-tools)"
command -v mongorestore >/dev/null || die "mongorestore が必要です"

mongo_count() {
    # mongosh がない環境もあるので、--eval の結果を最小限にパースする。
    local uri="$1" db="$2"
    mongosh "$uri" --quiet --eval \
        "db.getSiblingDB('$db').getCollectionNames().reduce((n,c)=>n+db.getSiblingDB('$db')[c].countDocuments({}),0)" \
        2>/dev/null | tr -d '[:space:]'
}

write_metric() {
    [ -n "$METRICS_DIR" ] || return 0
    [ "$DRY_RUN" = "1" ] && return 0
    mkdir -p "$METRICS_DIR"
    local tmp="$METRICS_DIR/.mongo_backup.prom.$$"
    {
        echo "# HELP ecommerce_mongo_backup_last_success_timestamp 最後の mongodump 成功時刻"
        echo "# TYPE ecommerce_mongo_backup_last_success_timestamp gauge"
        echo "ecommerce_mongo_backup_last_success_timestamp $1"
        echo "# HELP ecommerce_mongo_backup_documents バックアップされたドキュメント数"
        echo "# TYPE ecommerce_mongo_backup_documents gauge"
        echo "ecommerce_mongo_backup_documents $2"
    } > "$tmp"
    mv "$tmp" "$METRICS_DIR/mongo_backup.prom"
}

do_restore() {
    [ -n "$RESTORE_FROM" ] || die "ACTION=restore には RESTORE_FROM が必要です"
    [ -n "$TARGET_URI" ]   || die "ACTION=restore には TARGET_URI が必要です"
    [ -d "$RESTORE_FROM" ] || die "$RESTORE_FROM がありません"

    # 復元は元に戻せない。本番 URI で誤って実行する事故を防ぐ。
    if [ "$DRY_RUN" != "1" ]; then
        printf '対象: %s\n' "$(printf '%s' "$TARGET_URI" | sed -E 's#://[^@]*@#://***@#')"
        read -r -p "このインスタンスの '$DB_NAME' データを上書きします。続けますか? (yes を入力): " ok
        [ "$ok" = "yes" ] || die "キャンセルしました"
    fi
    run "mongorestore --uri='$TARGET_URI' --drop --gzip --dir='$RESTORE_FROM'"
    log "復元完了"
}

if [ "$ACTION" = "restore" ]; then do_restore; exit 0; fi

# ---------------------------------------------------------------- バックアップ

stamp="$(date -u +%Y%m%dT%H%M%SZ)"
target="$BACKUP_ROOT/$stamp"

log "1/4  mongodump → $target"
run "mkdir -p '$target'"
# --oplog: ダンプ中の変更を oplog で一緒に受け取り **時点の一貫性** を確保する。
#          なければコレクションごとに違う時刻のスナップショットが混ざり、復元した会話の前後が合わないことがある。
#          (単独インスタンスには oplog がないので、失敗したら --oplog なしで再試行する)
if ! run "mongodump --uri='$MONGO_URI' --db='$DB_NAME' --gzip --oplog --out='$target' 2>/dev/null"; then
    info "oplog を使えません(レプリカセットではない) — 時点の一貫性なしでダンプします"
    info "  → 本番ではレプリカセット構成を推奨します(docs/15 §3)"
    run "mongodump --uri='$MONGO_URI' --db='$DB_NAME' --gzip --out='$target'"
fi

if [ "$DRY_RUN" = "1" ]; then log "[DRY_RUN] 検証/整理を省略"; exit 0; fi

log "2/4  ダンプ内容の確認"
files="$(find "$target" -name '*.bson.gz' | wc -l)"
[ "$files" -gt 0 ] || die "bson ファイルが一つもありません — ダンプが空です"
info "コレクション ${files} 個、サイズ $(du -sh "$target" | cut -f1)"
# gzip の整合性。壊れたダンプを「成功」と記録すると、肝心なときに使えない。
find "$target" -name '*.gz' -exec gzip -t {} \; || die "ダンプが破損しています"
info "gzip 整合性 OK"

SOURCE_DOCS="$(mongo_count "$MONGO_URI" "$DB_NAME")"
info "元のドキュメント数: ${SOURCE_DOCS:-確認不可}"

# ---------------------------------------------------------------- 復元検証

if [ "$VERIFY" = "1" ] && command -v docker >/dev/null 2>&1; then
    log "3/4  空のインスタンスに実際に復元して照合"
    probe="mongo-restore-probe-$$"
    trap 'docker rm -f "$probe" >/dev/null 2>&1 || true' EXIT
    docker run -d --name "$probe" -P "$MONGO_IMAGE" >/dev/null
    port="$(docker port "$probe" 27017/tcp | head -1 | sed 's/.*://')"
    for i in $(seq 1 60); do
        docker exec "$probe" mongosh --quiet --eval 'db.runCommand({ping:1})' >/dev/null 2>&1 && break
        sleep 1
    done

    mongorestore --uri="mongodb://localhost:$port" --gzip --dir="$target" --quiet
    RESTORED_DOCS="$(mongo_count "mongodb://localhost:$port" "$DB_NAME")"
    info "復元されたドキュメント数: ${RESTORED_DOCS:-確認不可}"

    if [ -n "$SOURCE_DOCS" ] && [ -n "$RESTORED_DOCS" ]; then
        [ "$SOURCE_DOCS" = "$RESTORED_DOCS" ] \
            && info "OK  ドキュメント数一致 — このダンプは復元可能です" \
            || die "ドキュメント数不一致 ($SOURCE_DOCS ≠ $RESTORED_DOCS) — このバックアップは信頼できません"
    else
        info "mongosh がないので件数の照合をスキップします (復元自体は成功)"
    fi
    docker rm -f "$probe" >/dev/null 2>&1 || true
    trap - EXIT
else
    log "3/4  復元検証を省略 (VERIFY=$VERIFY, docker が必要)"
fi

# ---------------------------------------------------------------- 整理

log "4/4  保持期間(${RETENTION_DAYS} 日)の整理"
find "$BACKUP_ROOT" -maxdepth 1 -mindepth 1 -type d -mtime "+$RETENTION_DAYS" -exec rm -rf {} + 2>/dev/null || true
kept="$(find "$BACKUP_ROOT" -maxdepth 1 -mindepth 1 -type d | wc -l)"
info "残りのバックアップ ${kept} 個"
[ "$kept" -eq 0 ] && die "バックアップが一つも残っていません — 保持設定を確認してください"

echo "$stamp" > "$BACKUP_ROOT/LATEST"
write_metric "$(date +%s)" "${SOURCE_DOCS:-0}"
log "完了: $target"
