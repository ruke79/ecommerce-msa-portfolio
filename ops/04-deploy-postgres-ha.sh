#!/usr/bin/env bash
# 運用アクション ④ — PostgreSQL プライマリ-レプリカの配備 + 検証 (docs/13 §2)
#
# 使い方:
#   POSTGRES_PASSWORD=... REPLICATION_PASSWORD=... ./ops/04-deploy-postgres-ha.sh
#   DRY_RUN=1 → コマンドだけ出力
# 昇格(failover)は別の ops/promote-replica.sh を使う。
set -euo pipefail

: "${POSTGRES_PASSWORD:?POSTGRES_PASSWORD が必要}"
: "${REPLICATION_PASSWORD:?REPLICATION_PASSWORD が必要}"
DRY_RUN="${DRY_RUN:-0}"
COMPOSE=(docker compose -f docker-compose-postgres-ha.yml)
DBS=(userdb cartdb productdb metadb coupondb orderdb paydb chatdb)

run() { if [ "$DRY_RUN" = "1" ]; then echo "[DRY_RUN] $*"; else "$@"; fi }

echo ">>> 1) 起動"
run "${COMPOSE[@]}" up -d

if [ "$DRY_RUN" != "1" ]; then
    echo ">>> 2) プライマリの healthy を待機"
    for _ in $(seq 1 30); do
        docker exec postgres-primary pg_isready -U product >/dev/null 2>&1 && break
        sleep 2
    done
    docker exec postgres-primary pg_isready -U product

    echo ">>> 3) サービス別データベース作成(冪等)"
    for db in "${DBS[@]}"; do
        docker exec postgres-primary psql -U product -tAc \
            "SELECT 1 FROM pg_database WHERE datname='$db'" | grep -q 1 || \
            docker exec postgres-primary psql -U product -c "CREATE DATABASE $db OWNER product"
        echo "  OK: $db"
    done

    echo ">>> 4) レプリケーション状態の検証"
    echo "  - プライマリ pg_stat_replication (state=streaming であること):"
    docker exec postgres-primary psql -U product -c \
        "SELECT application_name, state, sync_state FROM pg_stat_replication"
    echo "  - レプリカ recovery モード (t であること):"
    docker exec postgres-replica psql -U product -tAc "SELECT pg_is_in_recovery()"

    echo ">>> 5) 往復検証: プライマリ書き込み → レプリカ読み取り"
    docker exec postgres-primary psql -U product -q -c \
        "CREATE TABLE IF NOT EXISTS _ha_check(ts timestamptz); INSERT INTO _ha_check VALUES (now());"
    sleep 2
    docker exec postgres-replica psql -U product -tAc "SELECT count(*) FROM _ha_check" \
        && echo "OK: ストリーミングレプリケーション動作確認"
    docker exec postgres-primary psql -U product -q -c "DROP TABLE _ha_check;"

    cat <<'NEXT'

>>> 次のステップ:
 - サービス接続: 書き込み/一般 → 5435(プライマリ)、読み取り専用の分散 → 5436(レプリカ)
   ⚠️ 書いた直後のデータを読む経路(read-your-writes)は必ず 5435 へ (docs/09 §5.2)
 - レプリケーション遅延の監視: SELECT now()-pg_last_xact_replay_timestamp() (レプリカで)
 - 障害時の昇格: ./ops/promote-replica.sh
NEXT
fi
