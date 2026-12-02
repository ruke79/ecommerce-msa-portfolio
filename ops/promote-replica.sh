#!/usr/bin/env bash
# プライマリ障害時のレプリカ昇格(手動 failover) — docs/13 §2
#
# ⚠️ 元に戻せない措置: 昇格後に旧プライマリが生き返るとスプリットブレインになるので、
#    旧プライマリは必ず停止状態を保ち、再利用するなら新しいレプリカとして再構成しなければならない。
#
# 使い方: CONFIRM=yes ./ops/promote-replica.sh
set -euo pipefail

[ "${CONFIRM:-}" = "yes" ] || {
    echo "このスクリプトは postgres-replica を新しいプライマリに昇格します。"
    echo "旧プライマリ(postgres-primary)が確実に停止した状態か確認した後"
    echo "CONFIRM=yes で再実行してください。"
    exit 1
}

echo ">>> 昇格を実行"
docker exec -u postgres postgres-replica pg_ctl promote -D /var/lib/postgresql/data

sleep 2
state=$(docker exec postgres-replica psql -U product -tAc "SELECT pg_is_in_recovery()")
[ "$state" = "f" ] && echo "OK: 昇格完了 (pg_is_in_recovery=f)" || { echo "ERROR: 昇格の確認に失敗"; exit 1; }

docker exec postgres-replica psql -U product -q -c \
    "CREATE TEMP TABLE _rw_check(x int); INSERT INTO _rw_check VALUES (1);" \
    && echo "OK: 書き込み検証成功"

cat <<'NEXT'

>>> 必ず続けて:
 1. 各サービスの POSTGRES_HOST/ポートを新しいプライマリ(旧 5436)に切り替えた後に再起動
    (k8s: ConfigMap POSTGRES_HOST のパッチ + rollout restart)
 2. 旧プライマリは起動禁止。復旧するにはデータディレクトリを空にし
    replica-entrypoint で新しいレプリカとして再編入
 3. Debezium コネクターの database.hostname も新しいプライマリに変更した後に再起動
NEXT
