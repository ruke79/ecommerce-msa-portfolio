#!/usr/bin/env bash
# 運用アクション ⑫ — ステージング配備のリハーサル(インフラ 5 種 + サービス 9 種 + スモーク)
#
# docs/00 §10 の推奨順序の最終段階 —「ステージングに全体を配備した後 ops/06 スモーク」— を
# 一台のマシンで再現する。個別サービスの起動(docs/14)や Testcontainers(docs/17)では見えないもの、
# つまり**すべてが同時に起動して互いを見つけられるか**(Eureka 登録 → ゲートウェイ lb:// ルーティング → レートリミッター)を
# 配備前に確認するのが目的だ。
#
# 起動するもの:
#   PostgreSQL(SSL, DB 8 種) · Redis(requirepass) · Kafka(KRaft) · MongoDB · Elasticsearch
#   eureka → gateway + サービス 7 種(ビルド済みの bootJar を ops/07 の証明書で HTTPS 起動)
#   DLT トピック 9 種(ops/02) → ops/06 スモークテスト
#
# 使い方:
# 全体: 起動 → スモーク → 片付け
# スモーク後もスタックを残す(調査/開発用)
# 残しておいたスタックを片付ける
# 起動までのみ
#
# 要件: docker、ビルド済みの bootJar(./gradlew bootJar)、certs/(なければ ops/07 を自動実行)
set -uo pipefail

cd "$(dirname "$0")/.."
ROOT="$PWD"
RUN="${RUN_DIR:-$ROOT/.staging}"
CERTS="$ROOT/certs"
KEEP="${KEEP:-0}"
ACTION="${ACTION:-up}"
PW="${STAGING_PASSWORD:-staging-rehearsal-pw}"
JWT="${JWT_SECRET_KEY:-0123456789012345678901234567890123456789012345678901234567890123}"
IMG_PREFIX="${TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX:-}"
HEAP="${SERVICE_HEAP:-320m}"

INFRA="staging-pg staging-redis staging-kafka staging-mongo staging-es"

log()  { printf '\n>>> %s\n' "$*"; }
info() { printf '    %s\n' "$*"; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

stop_services() {
    # 自分たちが記録した PID だけを殺す — pkill のパターンマッチは自分自身を捕まえる事故があった。
    if [ -f "$RUN/pids" ]; then
        while read -r pid name; do
            kill "$pid" 2>/dev/null && info "stop $name (pid $pid)"
        done < "$RUN/pids"
        rm -f "$RUN/pids"
    fi
}

down() {
    log "後片付け"
    stop_services
    for c in $INFRA; do docker rm -f "$c" >/dev/null 2>&1 && info "rm $c"; done
    rm -rf "$RUN/pg-certs"   # リハーサル用の鍵のコピー
}

[ "$ACTION" = "down" ] && { down; rm -rf "$RUN/lock"; exit 0; }

command -v docker >/dev/null || die "docker が必要です"
mkdir -p "$RUN/logs" "$RUN/bin"

# 同時実行の防止。コンテナ名と PID ファイルが固定なので、二つのリハーサルが重なると
# 遅く終わったほうの down() が先に起動したほうのスタックを一掃してしまう — 実際に経験した。
if ! mkdir "$RUN/lock" 2>/dev/null; then
    die "すでにリハーサルが実行中です ($RUN/lock)。強制的な後片付け: ACTION=down $0"
fi
trap 'rm -rf "$RUN/lock"' EXIT

# ---------------------------------------------------------------- 0. 証明書

if [ ! -f "$CERTS/certs.env" ]; then
    log "0/6  証明書がないので ops/07 で発行"
    ./ops/07-issue-certificates.sh >/dev/null || die "証明書発行失敗"
fi
set -a; . "$CERTS/certs.env"; set +a
STORE_PW="$LOCAL_KEY_STORE_PASSWORD"

# ---------------------------------------------------------------- 1. インフラ

log "1/6  インフラコンテナ起動"
down >/dev/null 2>&1   # 以前の残骸を片付ける

# PostgreSQL — サービスの yml が sslmode=require なので SSL を有効にしたまま起動する。
# 証明書は ops/07 の成果物をそのまま使う(全区間が同じ CA を信頼しているかも一緒に検証される)。
#
# ⚠️ SSL 設定はコンテナのコマンドライン(-c ssl=on)ではなく init スクリプトで postgresql.conf に書く。
# コマンドライン引数はエントリポイントが初期化用の**一時サーバー**にもそのまま渡すが、証明書のコピーは
# init スクリプトで初めて起こるので、'could not load server certificate' で初期化そのものが死ぬ。
# 秘密鍵はホストで 600(root)なので、コンテナの postgres(uid 70)が読めない。
# リハーサル専用のコピーを作ってマウントする — down のとき削除され、どのみち開発用ローカル CA の鍵だ。
mkdir -p "$RUN/pg-certs"
cp "$CERTS/tls.crt" "$CERTS/tls.key" "$RUN/pg-certs/"
chmod 644 "$RUN/pg-certs/tls.crt" "$RUN/pg-certs/tls.key"

mkdir -p "$RUN/pg-init"
cat > "$RUN/pg-init/00-certs-and-dbs.sh" <<EOF
#!/bin/bash
set -e
mkdir -p /var/lib/postgresql/tls
cp /certs-src/tls.crt /certs-src/tls.key /var/lib/postgresql/tls/
chown postgres:postgres /var/lib/postgresql/tls/*
chmod 600 /var/lib/postgresql/tls/tls.key
cat >> "\$PGDATA/postgresql.conf" <<'CONF'
ssl = on
ssl_cert_file = '/var/lib/postgresql/tls/tls.crt'
ssl_key_file = '/var/lib/postgresql/tls/tls.key'
CONF
psql -v ON_ERROR_STOP=1 -U postgres <<'SQL'
CREATE ROLE product LOGIN PASSWORD '$PW';
SQL
for db in userdb productdb cartdb orderdb paydb coupondb chatdb metadb; do
    psql -v ON_ERROR_STOP=1 -U postgres -c "CREATE DATABASE \$db OWNER product"
done
EOF
chmod 755 "$RUN/pg-init/00-certs-and-dbs.sh"

docker run -d --name staging-pg -p 5435:5432 \
    -e POSTGRES_PASSWORD=staging-admin \
    -v "$RUN/pg-certs:/certs-src:ro" -v "$RUN/pg-init:/docker-entrypoint-initdb.d:ro" \
    "${IMG_PREFIX}postgres:16-alpine" >/dev/null

docker run -d --name staging-redis -p 6379:6379 \
    "${IMG_PREFIX}redis:7-alpine" redis-server --requirepass "$PW" >/dev/null

# Kafka — KRaft の単一ノード、ホスト 29092(サービス yml の既定値と一致)
docker run -d --name staging-kafka -p 29092:29092 \
    -e KAFKA_NODE_ID=1 \
    -e KAFKA_PROCESS_ROLES=broker,controller \
    -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093 \
    -e KAFKA_LISTENERS=PLAINTEXT://0.0.0.0:29092,CONTROLLER://0.0.0.0:9093 \
    -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://localhost:29092 \
    -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT \
    -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER \
    -e KAFKA_INTER_BROKER_LISTENER_NAME=PLAINTEXT \
    -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 \
    -e KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1 \
    -e KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1 \
    -e CLUSTER_ID=MkU3OEVBNTcwNTJENDM2Qk \
    "${IMG_PREFIX}confluentinc/cp-kafka:7.6.1" >/dev/null

docker run -d --name staging-mongo -p 27017:27017 \
    -e MONGO_INITDB_ROOT_USERNAME=admin -e MONGO_INITDB_ROOT_PASSWORD="$PW" \
    "${IMG_PREFIX}mongo:7" >/dev/null

docker run -d --name staging-es -p 9200:9200 \
    -e discovery.type=single-node -e xpack.security.enabled=false \
    -e ES_JAVA_OPTS="-Xms512m -Xmx512m" \
    "${IMG_PREFIX}elasticsearch:8.15.5" >/dev/null

info "PostgreSQL 待機"
for i in $(seq 1 60); do
    PGPASSWORD="$PW" psql -h localhost -p 5435 -U product -d productdb -tAc "SELECT 1" >/dev/null 2>&1 && break
    sleep 2
    [ "$i" = 60 ] && { docker logs --tail 20 staging-pg; die "PostgreSQL 準備失敗"; }
done
info "Kafka 待機"
for i in $(seq 1 60); do
    docker exec staging-kafka kafka-topics --bootstrap-server localhost:29092 --list >/dev/null 2>&1 && break
    sleep 2
    [ "$i" = 60 ] && { docker logs --tail 20 staging-kafka; die "Kafka 準備失敗"; }
done
info "Elasticsearch 待機"
for i in $(seq 1 90); do
    curl -s http://localhost:9200/_cluster/health >/dev/null 2>&1 && break
    sleep 2
    [ "$i" = 90 ] && { docker logs --tail 20 staging-es; die "ES 準備失敗"; }
done
info "インフラ 5 種準備完了"

# ---------------------------------------------------------------- 2. DLT トピック

log "2/6  DLT トピック 9 種 (ops/02)"
# cp-kafka は kafka-topics(.sh なし) — ops/02 が期待する名前でシムを置く。
# ⚠️ --user root 必須: cp-kafka は appuser で動くので /usr/local/bin への書き込みが静かに拒否される。
docker exec --user root staging-kafka bash -c \
    'command -v kafka-topics.sh >/dev/null 2>&1 || { printf "#!/bin/bash\nexec kafka-topics \"\$@\"\n" > /usr/local/bin/kafka-topics.sh && chmod 755 /usr/local/bin/kafka-topics.sh; }' \
    || die "kafka-topics.sh シム作成失敗"
KAFKA_CONTAINER=staging-kafka BOOTSTRAP=localhost:29092 ./ops/02-create-dlt-topics.sh >/dev/null \
    && info "DLT トピック作成/確認完了" || die "DLT トピック作成失敗"

# スモークテストの DLT 点検が使うホスト側のシム
cat > "$RUN/bin/kafka-topics.sh" <<'EOF'
#!/bin/sh
exec docker exec staging-kafka kafka-topics.sh "$@"
EOF
chmod +x "$RUN/bin/kafka-topics.sh"

# ---------------------------------------------------------------- 3. サービス起動

# サービス JVM の共通オプション。JVM 既定のトラストストアを自分たちの CA のトラストストアに替える —
# サービス間呼び出し(Eureka 登録、Feign)が互いの証明書を信頼するようにする最も単純な方法。
# パスワードは JAVA_TOOL_OPTIONS に入れない — JVM が起動のたびにその変数を丸ごと stderr に出す。アプリが JAVAX_NET_SSL_TRUST_STORE_PASSWORD を移す(B-83)。
JTO="-Xms64m -Xmx$HEAP -Djavax.net.ssl.trustStore=$CERTS/truststore.p12 -Djavax.net.ssl.trustStoreType=PKCS12"

boot() {
    local module="$1" name="$1"; shift
    local jar
    jar=$(ls "$ROOT/$module"/build/libs/*.jar 2>/dev/null | grep -v plain | head -1)
    [ -n "$jar" ] || die "$module bootJar がありません — 先に ./gradlew bootJar"
    (
        export JAVA_TOOL_OPTIONS="$JTO" JAVAX_NET_SSL_TRUST_STORE_PASSWORD="$STORE_PW"
        export LOCAL_DB_PASSWORD="$PW" JWT_SECRET_KEY="$JWT"
        export EUREKA_CLIENT_SERVICEURL_DEFAULTZONE="https://localhost:8761/eureka"
        # 証明書の SAN がカバーする名前で登録しなければならない。yml の既定(prefer-ip-address: true)のままだと
        # ホスト IP で登録され、ゲートウェイの TLS 検証が 'No subject alternative names matching
        # IP address ...' で正当に拒否する — insecureTrustManager を外した代償であり目的でもある。
        # 単一ホストのリハーサルでは localhost が正確な名前だ(k8s ではサービス DNS)。
        export EUREKA_INSTANCE_PREFER_IP_ADDRESS=false
        export EUREKA_INSTANCE_HOSTNAME=localhost
        export KAFKA_URL="localhost:29092" KAFKA_SECURITY_PROTOCOL="PLAINTEXT"
        export SPRING_DATA_MONGODB_CLIENT="mongodb://admin:$PW@localhost:27017/?ssl=false&authSource=admin"
        export SPRING_ELASTICSEARCH_URIS="http://localhost:9200"
        export LOCAL_ELASTICSEARCH_USERNAME=elastic LOCAL_ELASTICSEARCH_PASSWORD=unused
        export AMAZON_ACCESS_KEY=dummy AMAZON_SECRET_KEY=dummy AMAZON_BUCKET_NAME=dummy AMAZON_REGION=ap-northeast-2
        export MAIL_HOST=localhost MAIL_PORT=25 MAIL_USERNAME=dummy MAIL_PASSWORD=dummy
        # ダミー SMTP をヘルスインジケータが ping すると総合 health が DOWN になる — リハーサルでは切る
        export MANAGEMENT_HEALTH_MAIL_ENABLED=false
        export APP_PUBLIC_URL="https://localhost:8000"
        nohup java -jar "$jar" --spring.profiles.active=local \
            > "$RUN/logs/$name.log" 2>&1 &
        echo "$! $name" >> "$RUN/pids"
    )
    info "boot $name"
}

wait_ready() {
    local name="$1" port="$2" path="${3:-/actuator/health/readiness}" limit="${4:-90}"
    for i in $(seq 1 "$limit"); do
        local code
        code=$(curl -sk --max-time 3 -o /dev/null -w '%{http_code}' -H 'X-Synthetic: ops' "https://localhost:$port$path" 2>/dev/null)
        [ "$code" = "200" ] && { info "ready $name (:$port, ${i}s)"; return 0; }
        sleep 3
    done
    printf '    ❌ %s 準備失敗 — ログ末尾:\n' "$name"
    tail -5 "$RUN/logs/$name.log" | sed 's/^/       /'
    return 1
}

log "3/6  eureka → サービス 7 種 → gateway"
rm -f "$RUN/pids"
failed=0

boot eureka-server
wait_ready eureka-server 8761 /actuator/health 60 || die "eureka なしでは進行不可"

for m in user-service catalog-service cart-service order-service pay-service coupon-service chat-service; do
    boot "$m"
done
boot gateway-server

declare -A PORTS=( [user-service]=8080 [catalog-service]=8081 [cart-service]=8082
                   [order-service]=8084 [chat-service]=8086 [pay-service]=8087
                   [coupon-service]=8183 [gateway-server]=8000 )
for m in "${!PORTS[@]}"; do
    wait_ready "$m" "${PORTS[$m]}" || failed=$((failed+1))
done
[ "$failed" -gt 0 ] && { [ "$KEEP" = "1" ] || down; die "${failed} 個のサービスが起動できませんでした — $RUN/logs/ を確認"; }

# ---------------------------------------------------------------- 4. 登録の伝播待ち

log "4/6  Eureka 登録の伝播待ち (ゲートウェイ lb:// ルーティングの前提)"
for i in $(seq 1 40); do
    n=$(curl -sk -H 'Accept: application/json' https://localhost:8761/eureka/apps 2>/dev/null | grep -o '"app"' | wc -l)
    [ "$n" -ge 8 ] && { info "登録インスタンス ${n} 個"; break; }
    sleep 3
done
# ⚠️ eureka サーバーに登録が見えることと、**ゲートウェイがルーティングできること**は違う。
# ゲートウェイは自分のローカルレジストリキャッシュ(既定 30 秒周期)でルーティングするので、登録直後は
# 'Unable to find instance' 503 が出る — リハーサル 7 ラウンド目で実測。実際のルーティングが通るまで待つ。
for i in $(seq 1 40); do
    code=$(curl -sk --max-time 5 -o /dev/null -w '%{http_code}' -H 'X-Synthetic: ops' \
        "https://localhost:8000/catalog-service/api/category/categories" 2>/dev/null)
    [ "$code" = "200" ] && { info "ゲートウェイのルーティング確認 (${i} 回目, catalog 200)"; break; }
    sleep 3
    [ "$i" = 40 ] && info "⚠️ ゲートウェイのルーティングがまだ $code — スモークで失敗として現れるだろう"
done

# ---------------------------------------------------------------- 5. スモーク

if [ "${SKIP_SMOKE:-0}" = "1" ]; then
    log "5/6  SKIP_SMOKE=1 — スモーク省略"
else
    log "5/6  ops/06 スモークテスト"
    PATH="$RUN/bin:$PATH" INSECURE=1 SKIP_SAGA=1 \
        GATEWAY=https://localhost:8000 EUREKA=https://localhost:8761 \
        KAFKA_BOOTSTRAP=localhost:29092 \
        ./ops/06-smoke-test.sh
    smoke=$?
fi

# ---------------------------------------------------------------- 6. 片付け

log "6/6  仕上げ"
if [ "$KEEP" = "1" ]; then
    info "KEEP=1 — スタック維持。後片付け: ACTION=down $0"
    info "ログ: $RUN/logs/  ·  ゲートウェイ: https://localhost:8000"
else
    down
fi
exit "${smoke:-0}"
