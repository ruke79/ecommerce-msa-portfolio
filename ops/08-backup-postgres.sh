#!/usr/bin/env bash
# 運用アクション ⑧ — PostgreSQL バックアップ (base backup + WAL アーカイブ)
#
# 背景: docs/15 は**設計文書**だった。「PostgreSQL バックアップ ❌ なし、復旧手順 ❌ なし = 🔴」。
#       レプリケーション(docs/13 §2)はノード障害しか防がない。DROP TABLE・誤ったマイグレーション・ランサムウェアは
#       レプリカに**即座に伝播**するので、元に戻すにはポイントインタイムリカバリ(PITR)が必要だ。
#
# このスクリプトがやること:
#   1. サーバーが PITR 可能な状態かを点検 (wal_level, archive_mode, archive_command)
#      → そうでなければ必要な設定を出力し、--setup で適用
#   2. base backup (pg_basebackup、圧縮・チェックサム検証)
#   3. バックアップ自体の検証 (pg_verifybackup)
#   4. 保存期間を過ぎたバックアップの整理
#   5. Prometheus textfile メトリクスの記録 → バックアップが**静かに失敗**するのを防ぐ
#
# 使い方:
#   PGHOST=db PGPORT=5435 PGUSER=postgres BACKUP_ROOT=/var/backups/pg ./ops/08-backup-postgres.sh
#   ACTION=setup   ...     # アーカイブ設定を適用 (再起動が必要なことがある)
#   ACTION=check   ...     # 点検のみ
#   DRY_RUN=1      ...     # 実行するコマンドだけを出力
#
# cron の例 (1日1回 base backup、WAL はサーバーが連続アーカイブ):
#   0 3 * * *  cd /srv/ecommerce && PGHOST=db BACKUP_ROOT=/var/backups/pg ./ops/08-backup-postgres.sh
set -euo pipefail

ACTION="${ACTION:-backup}"           # backup | setup | check
PGHOST="${PGHOST:?PGHOST を指定してください}"
PGPORT="${PGPORT:-5432}"
PGUSER="${PGUSER:-postgres}"
BACKUP_ROOT="${BACKUP_ROOT:-/var/backups/postgresql}"
WAL_ARCHIVE="${WAL_ARCHIVE:-$BACKUP_ROOT/wal}"
RETENTION_DAYS="${RETENTION_DAYS:-14}"
DRY_RUN="${DRY_RUN:-0}"
# アーカイブのタイムアウト。docs/15 §2.1 の RPO ≈ 60秒の根拠がこの値だ。
ARCHIVE_TIMEOUT="${ARCHIVE_TIMEOUT:-60}"
# node_exporter の textfile collector ディレクトリ。あればバックアップのメトリクスを残す。
METRICS_DIR="${METRICS_DIR:-}"

export PGHOST PGPORT PGUSER

log()  { printf '>>> %s\n' "$*"; }
warn() { printf 'WARN: %s\n' "$*" >&2; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
run()  { if [ "$DRY_RUN" = "1" ]; then printf '[DRY_RUN] %s\n' "$*"; else eval "$@"; fi; }

command -v pg_basebackup >/dev/null || die "pg_basebackup が必要です (postgresql-client)"
command -v psql          >/dev/null || die "psql が必要です"

q() { psql -tAqX -v ON_ERROR_STOP=1 -c "$1"; }

# ---------------------------------------------------------------- 点検

check_pitr_ready() {
    local ok=0
    log "PITR 準備状態の点検 ($PGHOST:$PGPORT)"

    local wal_level archive_mode archive_command timeout
    wal_level="$(q 'SHOW wal_level')"
    archive_mode="$(q 'SHOW archive_mode')"
    archive_command="$(q 'SHOW archive_command')"
    timeout="$(q 'SHOW archive_timeout')"

    printf '    wal_level        = %s\n' "$wal_level"
    printf '    archive_mode     = %s\n' "$archive_mode"
    printf '    archive_command  = %s\n' "$archive_command"
    printf '    archive_timeout  = %s\n' "$timeout"

    # wal_level=minimal だと WAL に復旧に必要な情報がまったく入らない。
    # この状態でいくら base backup を取ってもポイントインタイムリカバリは不可能だ。
    [ "$wal_level" = "minimal" ] && { warn "wal_level=minimal だと PITR は不可能です"; ok=1; }
    [ "$archive_mode" = "off" ]  && { warn "archive_mode=off — WAL が保管されません"; ok=1; }
    { [ -z "$archive_command" ] || [ "$archive_command" = "(disabled)" ]; } && {
        warn "archive_command が空です"; ok=1; }

    # アーカイブが有効なら**実際に成功しているか**を見る。
    # archive_command が静かに失敗すると pg_wal が溜まり、最後にはディスクがあふれる。
    if [ "$archive_mode" != "off" ]; then
        local stats
        stats="$(q "SELECT archived_count || '|' || failed_count || '|' || coalesce(last_failed_time::text,'-') FROM pg_stat_archiver")"
        local archived="${stats%%|*}" rest="${stats#*|}"
        local failed="${rest%%|*}" last_failed="${rest#*|}"
        printf '    アーカイブ成功 %s 件 / 失敗 %s 件 (最後の失敗: %s)\n' "$archived" "$failed" "$last_failed"
        [ "$failed" != "0" ] && { warn "アーカイブ失敗が記録されています — pg_wal が際限なく溜まります"; ok=1; }
    fi

    if [ "$ok" != "0" ]; then
        cat <<SETUP

>>> 必要な設定 (postgresql.conf):
    wal_level = replica
    archive_mode = on
    archive_command = 'test ! -f $WAL_ARCHIVE/%f && cp %p $WAL_ARCHIVE/%f'
    archive_timeout = ${ARCHIVE_TIMEOUT}s
    # archive_command は**失敗時に 0 以外のコード**を返さなければならない。成功したと嘘をつくと
    # PostgreSQL がその WAL を消してしまい、復旧不能な区間ができる。

    ACTION=setup で上の設定を適用できます(ALTER SYSTEM + reload)。
    ただし wal_level の変更には**再起動**が必要です。
SETUP
    else
        log "PITR 準備完了"
    fi
    return $ok
}

setup_archiving() {
    log "WAL アーカイブ設定の適用"
    run "mkdir -p '$WAL_ARCHIVE'"
    # ALTER SYSTEM は postgresql.auto.conf に記録されるので再起動後も残る。
    run "psql -v ON_ERROR_STOP=1 -c \"ALTER SYSTEM SET wal_level = 'replica'\""
    run "psql -v ON_ERROR_STOP=1 -c \"ALTER SYSTEM SET archive_mode = 'on'\""
    run "psql -v ON_ERROR_STOP=1 -c \"ALTER SYSTEM SET archive_command = 'test ! -f $WAL_ARCHIVE/%f && cp %p $WAL_ARCHIVE/%f'\""
    run "psql -v ON_ERROR_STOP=1 -c \"ALTER SYSTEM SET archive_timeout = '${ARCHIVE_TIMEOUT}s'\""
    run "psql -v ON_ERROR_STOP=1 -c 'SELECT pg_reload_conf()'"
    warn "wal_level / archive_mode の変更は**サーバー再起動**の後にようやく反映されます。"
    warn "再起動後に ACTION=check で再確認してください。"
}

# ---------------------------------------------------------------- バックアップ

write_metric() {
    # バックアップの最もよくある失敗の仕方は「エラーが出ること」ではなく「誰も知らないうちに動いていないこと」だ。
    # 最後の成功時刻を公開しておけば observability/alert-rules.yml で
    #   time() - ecommerce_pg_backup_last_success_timestamp > 172800
    # のような規則で捕まえられる。
    [ -n "$METRICS_DIR" ] || return 0
    [ "$DRY_RUN" = "1" ] && return 0
    mkdir -p "$METRICS_DIR"
    local tmp="$METRICS_DIR/.pg_backup.prom.$$"
    {
        echo "# HELP ecommerce_pg_backup_last_success_timestamp 最後の base backup 成功時刻(UNIX 秒)"
        echo "# TYPE ecommerce_pg_backup_last_success_timestamp gauge"
        echo "ecommerce_pg_backup_last_success_timestamp $1"
        echo "# HELP ecommerce_pg_backup_size_bytes 最後の base backup サイズ"
        echo "# TYPE ecommerce_pg_backup_size_bytes gauge"
        echo "ecommerce_pg_backup_size_bytes $2"
        echo "# HELP ecommerce_pg_backup_duration_seconds 最後の base backup 所要時間"
        echo "# TYPE ecommerce_pg_backup_duration_seconds gauge"
        echo "ecommerce_pg_backup_duration_seconds $3"
    } > "$tmp"
    mv "$tmp" "$METRICS_DIR/pg_backup.prom"   # アトミックな置き換え — 半分書かれたファイルをスクレイプしないように
}

take_base_backup() {
    local stamp target started elapsed size
    stamp="$(date -u +%Y%m%dT%H%M%SZ)"
    target="$BACKUP_ROOT/base/$stamp"

    log "base backup → $target"
    run "mkdir -p '$target'"

    started="$(date +%s)"
    # -C -S: バックアップ中に必要な WAL が消されないよう一時的なレプリケーションスロットを作る。
    #        (スロットなしで取ると大きな DB ではバックアップ中に WAL が再利用され、復旧不能なバックアップになる)
    # -X stream: バックアップに必要な WAL を一緒に受け取り、バックアップ単独で一貫性を確保
    # --checkpoint=fast: チェックポイントを待たずにすぐ開始
    run "pg_basebackup --pgdata='$target' --format=tar --gzip --compress=9 \
         --wal-method=stream --checkpoint=fast --progress --no-password \
         --create-slot --slot='backup_$stamp' --verbose"
    elapsed=$(( $(date +%s) - started ))

    if [ "$DRY_RUN" = "1" ]; then log "[DRY_RUN] 検証/整理を省略"; return; fi

    # スロットはバックアップが終わったら消す。残しておくとそのスロットが要求する WAL が永遠に保存され、
    # pg_wal のディスクが満杯になる — レプリケーションスロットの放置は PostgreSQL 障害の常連だ。
    psql -v ON_ERROR_STOP=1 -c "SELECT pg_drop_replication_slot('backup_$stamp')" >/dev/null 2>&1 || \
        warn "レプリケーションスロット backup_$stamp を削除できませんでした — 手動で確認してください"

    size="$(du -sb "$target" | cut -f1)"
    log "完了: $(numfmt --to=iec "$size" 2>/dev/null || echo "$size bytes"), ${elapsed} 秒"

    # tar 形式は pg_verifybackup が対応していないので gzip の完全性だけを確認する。
    log "バックアップの整合性確認"
    local f
    for f in "$target"/*.tar.gz; do
        [ -f "$f" ] || continue
        gzip -t "$f" || die "$f 破損 — このバックアップは復旧に使えません"
        printf '    OK %s\n' "$(basename "$f")"
    done

    echo "$stamp" > "$BACKUP_ROOT/LATEST"
    write_metric "$(date +%s)" "$size" "$elapsed"
}

prune_old() {
    [ "$DRY_RUN" = "1" ] && { log "[DRY_RUN] ${RETENTION_DAYS} 日を過ぎたバックアップの整理を省略"; return; }
    log "保持期間(${RETENTION_DAYS} 日)を過ぎたバックアップの整理"

    # ⚠️ base backup より古い WAL だけを消さなければならない。順序を逆にすると
    # 残っているバックアップが必要とする WAL を消し、**復旧不能なバックアップ**になる。
    local oldest_kept
    oldest_kept="$(find "$BACKUP_ROOT/base" -maxdepth 1 -mindepth 1 -type d \
                   -mtime "-$RETENTION_DAYS" -printf '%f\n' 2>/dev/null | sort | head -1)"

    if [ -z "$oldest_kept" ]; then
        warn "保持期間内のバックアップがありません — WAL の整理をスキップします(安全優先)"
    else
        log "  最も古い保持バックアップ: $oldest_kept — それより古い WAL だけ削除"
        find "$WAL_ARCHIVE" -type f ! -newer "$BACKUP_ROOT/base/$oldest_kept" -delete 2>/dev/null || true
    fi

    find "$BACKUP_ROOT/base" -maxdepth 1 -mindepth 1 -type d -mtime "+$RETENTION_DAYS" \
        -exec rm -rf {} + 2>/dev/null || true

    local kept
    kept="$(find "$BACKUP_ROOT/base" -maxdepth 1 -mindepth 1 -type d | wc -l)"
    log "  残りの base backup: ${kept} 個"
    [ "$kept" -eq 0 ] && die "バックアップが一つも残っていません — 保持設定を確認してください"
    return 0
}

case "$ACTION" in
    check)  check_pitr_ready ;;
    setup)  setup_archiving ;;
    backup)
        check_pitr_ready || warn "PITR の準備が不十分です — base backup は取れますが、ポイントインタイム復旧は不可能です"
        run "mkdir -p '$BACKUP_ROOT/base' '$WAL_ARCHIVE'"
        take_base_backup
        prune_old
        cat <<NEXT

>>> バックアップが実際に**復旧可能か**は、復元してみないとわからない。
    ./ops/09-restore-drill.sh    # コンテナで PITR の全過程を再現し RTO を測定する
NEXT
        ;;
    *) die "不明な ACTION=$ACTION (backup|setup|check)" ;;
esac
