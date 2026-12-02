#!/usr/bin/env bash
# 運用アクション ⑨ — PITR 復元訓練 (docs/15 §4)
#
# なぜ必要か: **検証していないバックアップはバックアップではない。** バックアップスクリプトが毎日静かに回っていても、
# いざ必要な日に復旧できないことがほとんどだ — WAL が途中で途切れていたり、archive_command が
# 失敗を成功と報告していたり、保持ポリシーが必要な WAL を消していたり。
#
# このスクリプトは事故を 1 つ**実際に再現して元に戻す**:
#
#   1. アーカイブを有効にした PostgreSQL を起動する
#   2. 注文データを入れる                      ← 守りたいもの
#   3. base backup を取る
#   4. 注文をさらに入れる → 時刻 T を記録          ← ここまでは復旧されなければならない
#   5. DROP TABLE で事故を起こす                 ← これは取り消されなければならない
#   6. base backup + WAL で時刻 T に復旧する
#   7. 検証: テーブルが生きていて、行数が T 時点と正確に同じで、事故以降のデータはない
#   8. RTO(復旧所要時間)を実測して出力する
#
# レプリケーション(docs/13 §2)では 5 番を元に戻せない — DROP TABLE はレプリカにも即座に伝播する。
# だから PITR が必要で、だからこの訓練が必要だ。
#
# 使い方:
#   ./ops/09-restore-drill.sh                  # コンテナで全過程を再現(既定)
#   PG_IMAGE=postgres:16-alpine ./ops/09-restore-drill.sh
#   KEEP=1 ./ops/09-restore-drill.sh           # 失敗原因の調査用にコンテナを残す
#
# 失敗すると exit 1 — CI に入れて定期訓練を自動化できる(docs/15 §5「四半期の定期訓練」)。
set -euo pipefail

PG_IMAGE="${PG_IMAGE:-${TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX:-}postgres:16-alpine}"
PGPASSWORD_DRILL="${PGPASSWORD_DRILL:-drillpw}"
WORK="${WORK:-$(mktemp -d -t pitr-drill-XXXXXX)}"
KEEP="${KEEP:-0}"
PRIMARY="pitr-drill-primary-$$"
RESTORED="pitr-drill-restored-$$"
ROWS_BEFORE_BACKUP="${ROWS_BEFORE_BACKUP:-500}"
ROWS_AFTER_BACKUP="${ROWS_AFTER_BACKUP:-300}"

log()  { printf '\n>>> %s\n' "$*"; }
info() { printf '    %s\n' "$*"; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

command -v docker >/dev/null || die "docker 가 필요합니다"

cleanup() {
    if [ "$KEEP" = "1" ]; then
        printf '\nKEEP=1 — 컨테이너와 %s 를 남겨 둡니다.\n' "$WORK"
        return
    fi
    docker rm -f "$PRIMARY" "$RESTORED" >/dev/null 2>&1 || true
    # コンテナが postgres uid で作ったファイルがあり、host の権限では消せないことがある。
    docker run --rm -v "$WORK:/w" "$PG_IMAGE" sh -c 'rm -rf /w/*' >/dev/null 2>&1 || true
    rm -rf "$WORK" 2>/dev/null || true
}
trap cleanup EXIT

mkdir -p "$WORK/wal" "$WORK/base" "$WORK/restore"
# コンテナの postgres ユーザー(uid 70)が書けなければならない。
chmod 777 "$WORK" "$WORK/wal" "$WORK/base" "$WORK/restore"

psql_primary() { docker exec -e PGPASSWORD="$PGPASSWORD_DRILL" "$PRIMARY" psql -U postgres -tAqX -v ON_ERROR_STOP=1 "$@"; }
psql_restored() { docker exec -e PGPASSWORD="$PGPASSWORD_DRILL" "$RESTORED" psql -U postgres -tAqX -v ON_ERROR_STOP=1 "$@"; }

wait_ready() {
    # ⚠️ pg_isready だけでは足りない。公式イメージは初期化用の一時サーバーを先に起動してから
    # 止めて再起動するので、その一時サーバーにつなぐとすぐに "the database system is shutting down" を
    # 食らう(-c オプションもまだ効いていない状態だ)。「初期化完了」ログを見てから判断する。
    local name="$1" limit="${2:-90}" i
    for i in $(seq 1 "$limit"); do
        if docker logs "$name" 2>&1 | grep -q "init process complete"; then
            break   # 初期化段階があるコンテナ — ここから本物のサーバーを待つ
        fi
        if docker exec "$name" test -f /var/lib/postgresql/data/recovery.signal 2>/dev/null \
           || docker logs "$name" 2>&1 | grep -q "database system is ready to accept connections"; then
            break   # 復元コンテナのように初期化段階がない場合
        fi
        sleep 1
    done
    for i in $(seq 1 "$limit"); do
        if docker exec "$name" pg_isready -U postgres -q 2>/dev/null \
           && docker exec -e PGPASSWORD="$PGPASSWORD_DRILL" "$name" \
                psql -U postgres -tAqX -c 'SELECT 1' >/dev/null 2>&1; then
            return 0
        fi
        sleep 1
    done
    printf '\n--- %s 로그 ---\n' "$name" >&2
    docker logs --tail 40 "$name" >&2 || true
    die "$name 가 ${limit}초 안에 준비되지 않았습니다"
}

# ---------------------------------------------------------------- 1. アーカイブを有効にして起動

log "1/7  아카이빙이 켜진 PostgreSQL 기동"
docker rm -f "$PRIMARY" >/dev/null 2>&1 || true
docker run -d --name "$PRIMARY" \
    -e POSTGRES_PASSWORD="$PGPASSWORD_DRILL" \
    -v "$WORK/wal:/wal" -v "$WORK/base:/base" \
    "$PG_IMAGE" \
    -c wal_level=replica \
    -c archive_mode=on \
    -c "archive_command=test ! -f /wal/%f && cp %p /wal/%f" \
    -c archive_timeout=10 \
    -c max_wal_senders=4 \
    -c wal_keep_size=64MB >/dev/null
wait_ready "$PRIMARY"
info "archive_command = $(psql_primary -c 'SHOW archive_command')"

# ---------------------------------------------------------------- 2. 守るべきデータ

log "2/7  주문 데이터 적재 (${ROWS_BEFORE_BACKUP}건)"
psql_primary -c "CREATE DATABASE orderdb" >/dev/null
psql_primary -d orderdb -c "
    CREATE TABLE orders (
        id          bigserial PRIMARY KEY,
        order_no    text NOT NULL,
        amount      numeric(12,2) NOT NULL,
        created_at  timestamptz NOT NULL DEFAULT now()
    );
    INSERT INTO orders (order_no, amount)
    SELECT 'ORD-' || lpad(g::text, 8, '0'), (g * 1000)::numeric
    FROM generate_series(1, $ROWS_BEFORE_BACKUP) g;" >/dev/null
info "적재 완료: $(psql_primary -d orderdb -c 'SELECT count(*) FROM orders')건"

# ---------------------------------------------------------------- 3. base backup

log "3/7  base backup"
backup_started="$(date +%s)"
docker exec -e PGPASSWORD="$PGPASSWORD_DRILL" "$PRIMARY" \
    pg_basebackup --pgdata=/base --format=plain --wal-method=stream \
                  --checkpoint=fast -U postgres --no-password
info "소요 $(( $(date +%s) - backup_started ))초, 크기 $(du -sh "$WORK/base" 2>/dev/null | cut -f1)"

# ---------------------------------------------------------------- 4. バックアップ以降のデータ + 目標時刻

log "4/7  백업 이후 주문 ${ROWS_AFTER_BACKUP}건 추가 → 이 시점까지 복구되어야 한다"
psql_primary -d orderdb -c "
    INSERT INTO orders (order_no, amount)
    SELECT 'ORD-' || lpad((g + $ROWS_BEFORE_BACKUP)::text, 8, '0'), (g * 1000)::numeric
    FROM generate_series(1, $ROWS_AFTER_BACKUP) g;" >/dev/null

EXPECTED_ROWS="$(psql_primary -d orderdb -c 'SELECT count(*) FROM orders')"
EXPECTED_SUM="$(psql_primary -d orderdb -c 'SELECT coalesce(sum(amount),0)::text FROM orders')"
# 目標時刻は**サーバーの時計**で取る。ホストとコンテナの時計/タイムゾーンがずれていると
# 復旧が見当違いの地点で止まる — 実際の復旧失敗によくある原因だ。
TARGET_TIME="$(psql_primary -c 'SELECT now()')"
info "목표 시각 T = $TARGET_TIME"
info "T 시점 상태: ${EXPECTED_ROWS}건, 합계 $EXPECTED_SUM"

sleep 2   # T と事故の間に確かな間隔を置く

# ---------------------------------------------------------------- 5. 事故

log "5/7  사고 재현 — DROP TABLE orders"
psql_primary -d orderdb -c "DROP TABLE orders" >/dev/null
psql_primary -d orderdb -c "CREATE TABLE orders (id bigint); INSERT INTO orders VALUES (-1)" >/dev/null
info "사고 후 상태: $(psql_primary -d orderdb -c 'SELECT count(*) FROM orders')건 (쓰레기 데이터)"

# 事故時点までの WAL をアーカイブに押し出す。実務では archive_timeout が勝手にやるが
# 訓練では待つ理由がない。
psql_primary -c "SELECT pg_switch_wal()" >/dev/null
psql_primary -c "CHECKPOINT" >/dev/null
sleep 3
info "아카이브된 WAL: $(find "$WORK/wal" -type f | wc -l)개"

log "     프라이머리 정지 (사고 난 서버는 더 이상 진실의 원본이 아니다)"
docker stop "$PRIMARY" >/dev/null

# ---------------------------------------------------------------- 6. 復旧

log "6/7  base backup + WAL 로 T 시점 복구"
rto_started="$(date +%s)"

# base backup を復元先ディレクトリに移す。元のバックアップには手を付けない —
# 復旧に失敗したときにもう一度試せなければならない。
docker run --rm -v "$WORK:/w" "$PG_IMAGE" sh -c 'cp -a /w/base/. /w/restore/ && chmod 700 /w/restore'

# 復旧設定。PostgreSQL 12+ から recovery.conf はなくなり、postgresql.auto.conf に書く。
#   recovery_target_action=promote : 目標時刻に到達したら読み取り専用に留まらず昇格
#   restore_command                : アーカイブから WAL を取ってくる方法
docker run --rm -v "$WORK:/w" "$PG_IMAGE" sh -c "cat >> /w/restore/postgresql.auto.conf <<'CONF'
restore_command = 'cp /wal/%f %p'
recovery_target_time = '$TARGET_TIME'
recovery_target_action = 'promote'
CONF
touch /w/restore/recovery.signal"

info "recovery_target_time = $TARGET_TIME"

docker rm -f "$RESTORED" >/dev/null 2>&1 || true
docker run -d --name "$RESTORED" \
    -e POSTGRES_PASSWORD="$PGPASSWORD_DRILL" \
    -v "$WORK/restore:/var/lib/postgresql/data" \
    -v "$WORK/wal:/wal" \
    "$PG_IMAGE" >/dev/null
wait_ready "$RESTORED" 120

# 昇格が終わるまで待つ。復旧中は読み取り専用なので検証結果が変わりうる。
for i in $(seq 1 60); do
    [ "$(psql_restored -c 'SELECT pg_is_in_recovery()')" = "f" ] && break
    sleep 1
done
RTO=$(( $(date +%s) - rto_started ))
info "복구 완료 — RTO ${RTO}초"

# ---------------------------------------------------------------- 7. 検証

log "7/7  검증"
failed=0

actual_rows="$(psql_restored -d orderdb -c 'SELECT count(*) FROM orders' 2>/dev/null || echo 'ERROR')"
actual_sum="$(psql_restored -d orderdb -c 'SELECT coalesce(sum(amount),0)::text FROM orders' 2>/dev/null || echo 'ERROR')"

if [ "$actual_rows" = "$EXPECTED_ROWS" ]; then
    info "OK   행 수 $actual_rows = T 시점과 일치"
else
    printf '    FAIL 행 수 %s (기대 %s)\n' "$actual_rows" "$EXPECTED_ROWS"; failed=1
fi

if [ "$actual_sum" = "$EXPECTED_SUM" ]; then
    info "OK   합계 $actual_sum = T 시점과 일치"
else
    printf '    FAIL 합계 %s (기대 %s)\n' "$actual_sum" "$EXPECTED_SUM"; failed=1
fi

# 事故(DROP + ゴミの挿入)が取り消されたか。行数だけを見ても足りない —
# ゴミのテーブルも 1 件なので、元のスキーマが生きているかを直接確かめる。
if [ "$(psql_restored -d orderdb -c "SELECT count(*) FROM information_schema.columns WHERE table_name='orders'")" -ge 4 ]; then
    info "OK   원래 스키마(4개 컬럼) 복원 — DROP TABLE 이 되돌려졌다"
else
    printf '    FAIL orders 테이블이 사고 이후 형태입니다 — 복구가 T 를 지나쳤습니다\n'; failed=1
fi

if [ "$(psql_restored -d orderdb -c 'SELECT count(*) FROM orders WHERE order_no IS NULL')" = "0" ]; then
    info "OK   사고 이후 쓰레기 데이터 없음"
else
    printf '    FAIL 사고 이후 데이터가 남아 있습니다\n'; failed=1
fi

cat <<SUMMARY

────────────────────────────────────────────────
  복원 훈련 결과
    목표 시각(T)     : $TARGET_TIME
    복구된 행 수     : $actual_rows / $EXPECTED_ROWS
    RTO(실측)        : ${RTO}초
    사용한 WAL       : $(find "$WORK/wal" -type f | wc -l)개
────────────────────────────────────────────────
SUMMARY

if [ "$failed" != "0" ]; then
    die "복원 훈련 실패 — 위 FAIL 항목을 확인하세요. 이 상태면 실제 사고 때도 복구되지 않습니다."
fi
log "복원 훈련 통과 — 백업이 실제로 복구 가능함을 확인했습니다."
