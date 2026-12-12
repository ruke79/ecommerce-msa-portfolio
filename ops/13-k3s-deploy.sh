#!/usr/bin/env bash
# 運用アクション ⑬ — k3s 実クラスタでのデプロイ検証
#
# ops/12 が「すべて同時に起動するか」をホストで確認したなら、このスクリプトは残っていた最後の問い —
# **「k8s/ マニフェストが本物のクラスタで動作するか」** — に答える。Docker さえあればよい:
# k3s をコンテナで起動し、イメージをビルド・インポートし、90-dev-infra + サービスマニフェスト全体を
# 適用したあと、NodePort で公開したゲートウェイに ops/06 のスモークを回す。
#
# 使い方:
#   ./ops/13-k3s-deploy.sh                # 全体: クラスタ → イメージ → デプロイ → スモーク → (KEEP=1 でなければ) 後片付け
#   KEEP=1 ...                            # クラスタを維持 (kubectl: docker exec k3s-ecommerce kubectl ...)
#   ACTION=down ...                       # 後片付け
#   SKIP_BUILD=1 ...                      # bootJar/イメージのビルドを省略(再実行時)
#
# 要件: docker・Linux(privileged コンテナ)・ops/07 の証明書(なければ自動発行)
set -uo pipefail

cd "$(dirname "$0")/.."
ROOT="$PWD"
CERTS="$ROOT/certs"
CLUSTER="k3s-ecommerce"
K3S_IMAGE="${K3S_IMAGE:-${TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX:-}rancher/k3s:v1.31.4-k3s1}"
REGISTRY="k3s.local"                       # マニフェストの REGISTRY_PLACEHOLDER の置換値
PW="${STAGING_PASSWORD:-staging-rehearsal-pw}"
JWT="${JWT_SECRET_KEY:-0123456789012345678901234567890123456789012345678901234567890123}"
JRE_IMAGE="${JRE_IMAGE:-$(sed -n 's/^ARG JRE_IMAGE=//p' "$ROOT/ops/Dockerfile.runtime")}"   # 固定値(B-98)
KEEP="${KEEP:-0}"
ACTION="${ACTION:-up}"
IMG="${TESTCONTAINERS_HUB_IMAGE_NAME_PREFIX:-}"

# ⚠️ 新しいサービスを追加したらここにも入れなければならない。抜かすとマニフェスト(k8s/4x-*.yaml)は
# イメージを参照するのにそのイメージを誰も作らず ImagePullBackOff で終わる。
# notification-service(8188)・delivery-service(8189)が実際にそうして抜けていた。
SERVICES="eureka-server gateway-server config-server user-service catalog-service cart-service order-service pay-service coupon-service chat-service notification-service delivery-service saga-projection autocomplete-service"
INFRA_IMAGES="${IMG}postgres:16-alpine ${IMG}redis:7-alpine ${IMG}confluentinc/cp-kafka:7.6.1 ${IMG}mongo:7 ${IMG}elasticsearch:8.15.5"
# k3s がすべての Pod のサンドボックスとして使う pause イメージ。これまでインポートしないとレジストリが
# ふさがれた環境で**すべての Pod が FailedCreatePodSandBox** で止まる(4 ラウンドで実測)。
PAUSE_IMAGE="rancher/mirrored-pause:3.6"
# k3s が自分で取ってくる kube-system のイメージ群。pause と同じ理由で先に入れておく必要がある。
# 特に**CoreDNS がないとクラスタ DNS そのものがなく**、すべての Pod が DB・Kafka・互いを
# 見つけられない — 症状はアプリケーションのエラー(Flyway "connection attempt failed")として現れ、
# 原因を見当違いの所で探すことになる(k3s 検証で実測)。
SYSTEM_IMAGES="rancher/mirrored-coredns-coredns:1.12.0"

log()  { printf '\n>>> %s\n' "$*"; }
info() { printf '    %s\n' "$*"; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
K()    { docker exec -i "$CLUSTER" kubectl "$@"; }

[ "$ACTION" = "down" ] && { docker rm -f "$CLUSTER" >/dev/null 2>&1; echo "後片付け完了"; exit 0; }
command -v docker >/dev/null || die "docker が必要です"

# ---------------------------------------------------------------- 0. 証明書

if [ ! -f "$CERTS/certs.env" ]; then
    log "0/7  証明書発行 (ops/07)"
    ./ops/07-issue-certificates.sh >/dev/null || die "証明書発行失敗"
fi
set -a; . "$CERTS/certs.env"; set +a
STORE_PW="$LOCAL_KEY_STORE_PASSWORD"

# Elasticsearch Pod のブートストラップ要件 (k3s はホストのカーネルを共有する)
if [ "$(sysctl -n vm.max_map_count)" -lt 262144 ]; then
    sysctl -w vm.max_map_count=262144 >/dev/null || die "vm.max_map_count を上げられません(root が必要)"
fi

# ---------------------------------------------------------------- 1. イメージビルド

if [ "${SKIP_BUILD:-0}" != "1" ]; then
    log "1/7  bootJar ビルド"
    sh gradlew bootJar -q 2>/dev/null || ./gradlew bootJar -q || die "gradle ビルド失敗"
    sh gradlew --stop >/dev/null 2>&1 || true   # デーモンのメモリを返す — Pod 9 個と共存できない

    log "     サービスイメージ ${SERVICES// /, } ビルド"
    # ビルドしたばかりの jar を同じランタイム(JRE + 同じ起動引数 — ops/Dockerfile.runtime と同じ)で包む。レジストリなしで k3s に
    # 直接入れるので ops/19 は使わない。(モジュールごとにあった Dockerfile はビルダーで gradle を再実行していて、使われていなかったので消した。)
    # 起動引数(--spring.profiles.active, optional configserver import)は元のイメージと同じに保つ。
    for m in $SERVICES; do
        jar=$(ls "$m"/build/libs/*.jar | grep -v plain | head -1)
        [ -n "$jar" ] || die "$m jar なし"
        docker build -q -t "$REGISTRY/ecommerce-msa/$m:1.0.0" -f - "$(dirname "$jar")" <<EOF >/dev/null || die "$m イメージビルド失敗"
FROM $JRE_IMAGE
COPY $(basename "$jar") /app.jar
ENV SPRING_PROFILES_ACTIVE=local
# 9 個の JVM が一つのノードで同時に起動する。ヒープを縛らないと Pod の limit(768Mi)×9 まで膨らみ、
# 単一ノードの検証環境で k3s コンテナごと OOM で死ぬ(11 ラウンドで実測)。
ENV JAVA_TOOL_OPTIONS="-Xms48m -Xmx280m"
# マニフェストの runAsNonRoot は**数値 UID** でないと検証されない — 以前のモジュール Dockerfile のように名前(spring)だけ
# 書くと kubelet が 'image will run as root' で拒否する(10 ラウンドで実測)。
RUN useradd --system --uid 1000 spring
USER 1000
ENTRYPOINT ["sh","-c","java -jar /app.jar --spring.profiles.active=\${SPRING_PROFILES_ACTIVE} \${CONFIG_SERVER_URL:+--spring.config.import=optional:configserver:\${CONFIG_SERVER_URL}}"]
EOF
        info "built $m"
    done
fi

# ---------------------------------------------------------------- 2. k3s クラスタ

log "2/7  k3s クラスタ起動"
if [ "${REUSE_CLUSTER:-0}" = "1" ] && K get nodes 2>/dev/null | grep -q " Ready"; then
    info "既存クラスタを再利用 (REUSE_CLUSTER=1)"
else
docker rm -f "$CLUSTER" >/dev/null 2>&1
# NodePort をホストに公開しておけばスモークをホストからそのまま回せる。
# eviction 閾値の緩和: 既定値(空き <10%)はクォータの大きい CI/サンドボックスのディスクで割合だけを見て
# disk-pressure の taint を掛け、**すべての Pod が Pending** になる(3 ラウンドで実測)。
# 検証用の使い捨てクラスタなので絶対量の基準に下げる。
docker run -d --name "$CLUSTER" --privileged \
    -p 8000:30800 -p 8761:30761 \
    "$K3S_IMAGE" server --disable=traefik \
    --kubelet-arg=eviction-hard=imagefs.available\<1Gi,nodefs.available\<1Gi \
    --kubelet-arg=image-gc-high-threshold=100 \
    --kubelet-arg=eviction-pressure-transition-period=30s >/dev/null || die "k3s 起動失敗"
for i in $(seq 1 60); do
    K get nodes 2>/dev/null | grep -q " Ready" && break
    sleep 2
    [ "$i" = 60 ] && { docker logs --tail 20 "$CLUSTER"; die "k3s ノードが Ready になりません"; }
done
info "node Ready"
fi

# 一部のサンドボックス型実行環境(user namespace)では oom_score_adj を**下げる**書き込みが拒否される。
# CRI はすべての Pod サンドボックスに oomScoreAdj=-998 を強制するので、そうしたホストでは ctr は動くのに
# Pod だけがすべて 'runc create failed: can't get final child's PID from pipe: EOF' で死ぬ —
# 本当の原因は bundle の log.json にだけ残る: 'failed to update /proc/self/oom_score_adj:
# Permission denied' (6 ラウンドで実測)。runc ラッパーで該当フィールドを無効化する。
# 一般のホストでは書き込みが許されるのでこのラッパーは無害だ。
# 冪等ガードはシバンで判別する — 本物の runc バイナリにも "oomScoreAdj" という文字列が
# 含まれていて、grep のガードではインストールを飛ばしてしまう(7 ラウンドで実測)。
docker exec "$CLUSTER" sh -c '
if [ "$(head -c 2 /bin/runc)" != "#!" ]; then
    cp /bin/runc /bin/runc.real
    cat > /bin/runc <<"WRAP"
#!/bin/sh
bundle=""; prev=""
for a in "$@"; do
  { [ "$prev" = "--bundle" ] || [ "$prev" = "-b" ]; } && bundle="$a"
  prev="$a"
done
if [ -n "$bundle" ] && [ -f "$bundle/config.json" ]; then
  sed -i "s/\"oomScoreAdj\":-\{0,1\}[0-9]*/\"oomScoreAdj\":0/g" "$bundle/config.json"
fi
exec /bin/runc.real "$@"
WRAP
    chmod +x /bin/runc
fi' || die "runc ラッパーのインストール失敗"
info "runc oomScoreAdj ラッパーをインストール"

# ---------------------------------------------------------------- 3. イメージのインポート

log "3/7  イメージのインポート (クラスタは外部レジストリにアクセスしない)"
# 落とし穴二つ (実測):
#   · -n k8s.io 必須 — k3s の kubelet は k8s.io 名前空間だけを見る。既定の名前空間に
#     インポートすると成功したように見えるが Pod は永遠に ImagePullBackOff だ。
#   · --platform linux/amd64 必須 — docker v29 の save はマルチプラットフォームのマニフェストを書くが、
#     tar にない変種まで参照して ctr が 'content digest not found' で死ぬ。
if ! docker image inspect "$PAUSE_IMAGE" >/dev/null 2>&1; then
    if docker pull "${IMG}$PAUSE_IMAGE" >/dev/null 2>&1; then
        docker tag "${IMG}$PAUSE_IMAGE" "$PAUSE_IMAGE"
    else
        # レジストリがまったく使えない環境の最後の手段: pause は「起動してさえいればよい」
        # サンドボックスの保持役なので、すでに持っている任意のイメージの上に sleep を載せるだけで同等に動く。
        info "pause の元イメージを取得できないので、ローカルの代替イメージをビルドします"
        docker build -q -t "$PAUSE_IMAGE" - <<EOF >/dev/null || die "pause 代替イメージのビルド失敗"
FROM ${IMG}redis:7-alpine
ENTRYPOINT ["sleep","infinity"]
EOF
    fi
fi
for img in $PAUSE_IMAGE $SYSTEM_IMAGES $INFRA_IMAGES $(for m in $SERVICES; do echo "$REGISTRY/ecommerce-msa/$m:1.0.0"; done); do
    if ! docker image inspect "$img" >/dev/null 2>&1; then
        docker pull "$img" >/dev/null 2>&1 || docker pull "${IMG}$img" >/dev/null 2>&1 \
            && docker tag "${IMG}$img" "$img" 2>/dev/null || die "$img を取得できません"
    fi
    docker save --platform linux/amd64 "$img" 2>/dev/null \
        | docker exec -i "$CLUSTER" ctr -n k8s.io images import - >/dev/null \
        || die "$img インポート失敗"
    info "imported $img"
done

# ---------------------------------------------------------------- 4. シークレット + マニフェスト

log "4/7  名前空間 · シークレット · インフラ"
K apply -f - < k8s/00-namespace.yaml >/dev/null

# インフラの資格情報 (90-dev-infra が参照)
# ⚠️ K() はコンテナ内の kubectl なので、ファイルは必ず stdin で渡す —
# -f <パス> はコンテナ内で解釈されて静かに失敗する(2 ラウンドで実測)。
# 名前空間を先に — ファイル全体を先に適用するとシークレットよりデプロイメントが先にできて
# Pod が FailedMount で数分を無駄にする。
for ns in postgres redis kafka mongodb elasticsearch; do
    K create namespace "$ns" --dry-run=client -o yaml | K apply -f - >/dev/null
done
K -n postgres create secret generic pg-credentials --from-literal=password="$PW" \
    --dry-run=client -o yaml | K apply -f - >/dev/null
docker cp "$CERTS/tls.crt" "$CLUSTER:/tmp/tls.crt" && docker cp "$CERTS/tls.key" "$CLUSTER:/tmp/tls.key"
K -n postgres create secret generic pg-tls \
    --from-file=tls.crt=/tmp/tls.crt --from-file=tls.key=/tmp/tls.key \
    --dry-run=client -o yaml | K apply -f - >/dev/null
K -n redis create secret generic redis-auth --from-literal=password="$PW" \
    --dry-run=client -o yaml | K apply -f - >/dev/null
K -n mongodb create secret generic mongo-auth \
    --from-literal=username=admin --from-literal=password="$PW" \
    --dry-run=client -o yaml | K apply -f - >/dev/null
K apply -f - < k8s/90-dev-infra.yaml >/dev/null || die "90-dev-infra 適用失敗"

# アプリケーションのシークレット (20-secret.example.yaml の実値版)
for f in keystore.p12 truststore.p12 truststore.jks kafka-keystore.p12 kafka-truststore.jks ca.crt tls.crt tls.key; do
    docker cp "$CERTS/$f" "$CLUSTER:/tmp/$f"
done
K -n ecommerce create secret generic tls-keystore \
    --from-file=keystore.p12=/tmp/keystore.p12 --from-file=truststore.p12=/tmp/truststore.p12 \
    --from-file=truststore.jks=/tmp/truststore.jks --from-file=kafka-keystore.p12=/tmp/kafka-keystore.p12 \
    --from-file=kafka-truststore.jks=/tmp/kafka-truststore.jks --from-file=ca.crt=/tmp/ca.crt \
    --from-file=tls.crt=/tmp/tls.crt --from-file=tls.key=/tmp/tls.key \
    --dry-run=client -o yaml | K apply -f - >/dev/null
K -n ecommerce create secret generic ecommerce-secrets \
    --from-literal=JWT_SECRET_KEY="$JWT" \
    --from-literal=LOCAL_DB_PASSWORD="$PW" \
    --from-literal=LOCAL_KEY_STORE_PASSWORD="$STORE_PW" \
    --from-literal=LOCAL_KEY_PASSWORD="$STORE_PW" \
    --from-literal=KAFKA_SSL_TRUST_STORE_PASSWORD="$STORE_PW" \
    --from-literal=KAFKA_SSL_KEY_STORE_PASSWORD="$STORE_PW" \
    --from-literal=AMAZON_ACCESS_KEY=dummy --from-literal=AMAZON_SECRET_KEY=dummy \
    --from-literal=AMAZON_BUCKET_NAME=dummy --from-literal=AMAZON_REGION=ap-northeast-2 \
    --from-literal=LOCAL_ELASTICSEARCH_USERNAME=elastic \
    --from-literal=LOCAL_ELASTICSEARCH_PASSWORD=unused \
    --from-literal=SPRING_DATA_MONGODB_CLIENT="mongodb://admin:$PW@mongodb.mongodb.svc.cluster.local:27017/chat?ssl=false&authSource=admin" \
    --from-literal=SPRING_DATA_MONGODB_PASSWORD="$PW" \
    --from-literal=MAIL_HOST=localhost --from-literal=MAIL_PORT=25 \
    --from-literal=MAIL_USERNAME=dummy --from-literal=MAIL_PASSWORD=dummy \
    --from-literal=REACT_APP_PAYPAL_CLIENT_ID=dummy \
    --dry-run=client -o yaml | K apply -f - >/dev/null
info "secrets 適用"

# ConfigMap — dev インフラに合わせた上書き:
#   · Kafka は 90-dev-infra が PLAINTEXT リスナーなので SSL→PLAINTEXT
#   · ダミー SMTP が総合 health を DOWN にしないよう mail ヘルスを無効化
sed -e 's/KAFKA_SECURITY_PROTOCOL: "SSL"/KAFKA_SECURITY_PROTOCOL: "PLAINTEXT"/' \
    -e 's|APP_PUBLIC_URL: .*|APP_PUBLIC_URL: "https://localhost:8000"|' \
    -e '/^data:/a\  MANAGEMENT_HEALTH_MAIL_ENABLED: "false"' \
    k8s/10-configmap.yaml | K apply -f - >/dev/null
info "configmap 適用 (Kafka PLAINTEXT オーバーライド)"

log "     インフラ rollout 待機"
for d in postgres/postgres redis/redis kafka/kafka mongodb/mongodb elasticsearch/elasticsearch; do
    ns="${d%%/*}"; name="${d##*/}"
    K -n "$ns" rollout status deploy/"$name" --timeout=300s >/dev/null \
        && info "ready $ns/$name" \
        || { K -n "$ns" describe pod -l app="$name" | tail -15; die "$d 起動失敗"; }
done

# ---------------------------------------------------------------- 5. サービスのデプロイ

RUN_STATUS="$(mktemp -d)"
trap 'rm -rf "$RUN_STATUS"' EXIT
log "5/7  サービス 9 種デプロイ"
for f in k8s/30-eureka-server.yaml k8s/31-gateway-server.yaml k8s/32-config-server.yaml k8s/4*.yaml; do
    sed "s|REGISTRY_PLACEHOLDER|$REGISTRY|" "$f" | K apply -f - >/dev/null
    info "applied $(basename "$f")"
done
# frontend(ビルドが重い)と ingress(traefik 無効)はこの検証の範囲外 — 60/50 は適用しない。

# 単一ノードの検証ではローリングのサージを切る。maxSurge=1 だと再デプロイ時に Pod が 18 個になり
# 新しい Pod が資源を得られず、旧 Pod は新しい Pod が Ready になるまで残って**デッドロック**する(実測)。
for m in $SERVICES; do
    K -n ecommerce patch deploy "$m" -p \
      '{"spec":{"strategy":{"rollingUpdate":{"maxSurge":0,"maxUnavailable":1}}}}' >/dev/null 2>&1
    # マニフェストの JAVA_TOOL_OPTIONS(トラストストア)がイメージ ENV のヒープ上限を上書きする。
    # 単一ノードで 9 個の JVM が共存するには両方必要なので連結する。
    K -n ecommerce set env deploy/"$m" \
      JAVA_TOOL_OPTIONS="-Xms48m -Xmx280m -Djavax.net.ssl.trustStore=/app/resources/truststore.p12 -Djavax.net.ssl.trustStoreType=PKCS12" \
      JAVAX_NET_SSL_TRUST_STORE_PASSWORD="$STORE_PW" >/dev/null 2>&1   # パスワードは JAVA_TOOL_OPTIONS の外 — JVM がその変数をログに出す(B-83)
done

# ゲートウェイ/Eureka を NodePort で公開 (docker run の -p と噛み合う)
K -n ecommerce patch svc gateway-server -p \
    '{"spec":{"type":"NodePort","ports":[{"port":8000,"targetPort":8000,"nodePort":30800}]}}' >/dev/null
K -n ecommerce patch svc eureka-server -p \
    '{"spec":{"type":"NodePort","ports":[{"port":8761,"targetPort":8761,"nodePort":30761}]}}' >/dev/null

log "     サービス rollout 待機 (startupProbe の余裕込みで最大 5 分/個)"
# ⚠️ 順番に待つのは不公平だ。9 個の Pod は**同時に**起動するのに待ちは順番に行うので、
# リスト前方のサービスはノードが最も混んでいるときに自分の予算を使い切り、後方は前の待ち時間の分だけ
# おまけをもらう。実際に 17 ラウンドで先頭の user/catalog だけがタイムアウトで失敗し
# 残り 7 個は通った — サービスの問題ではなく計測の問題だった。すべて並列に待つ。
failed=0
pids=""
for m in $SERVICES; do
    ( K -n ecommerce rollout status deploy/"$m" --timeout=600s >/dev/null 2>&1 \
        && echo "ready $m" > "$RUN_STATUS/$m" \
        || echo "FAILED" > "$RUN_STATUS/$m" ) &
    pids="$pids $!"
done
for p in $pids; do wait "$p"; done
for m in $SERVICES; do
    if grep -q "^ready" "$RUN_STATUS/$m" 2>/dev/null; then
        info "ready $m"
    else
        failed=$((failed+1)); printf '    ❌ %s\n' "$m"
        K -n ecommerce logs deploy/"$m" --tail=5 2>/dev/null | sed 's/^/       /'
    fi
done
[ "$failed" -gt 0 ] && { [ "$KEEP" = "1" ] || docker rm -f "$CLUSTER" >/dev/null; die "${failed} 個のサービス rollout 失敗"; }

# ---------------------------------------------------------------- 6. DLT トピック

log "6/7  DLT トピック 9 種"
for t in order payment product-update user-created cart-empty cart-rollback coupon-use coupon-rollback chat; do
    K -n kafka exec deploy/kafka -- kafka-topics --bootstrap-server localhost:9092 \
        --create --if-not-exists --topic "$t.DLT" --partitions 3 --replication-factor 1 \
        --config retention.ms=1209600000 >/dev/null 2>&1 || die "$t.DLT 作成失敗"
done
info "DLT 9 種 作成/確認"

# ---------------------------------------------------------------- 7. スモーク

log "7/7  スモーク (ゲートウェイ NodePort 経由)"
# ゲートウェイのローカルレジストリキャッシュ(30 秒周期)が満たされるまで — ops/12 と同じ理由
for i in $(seq 1 40); do
    code=$(curl -sk --max-time 5 -o /dev/null -w '%{http_code}' -H 'X-Synthetic: ops' \
        "https://localhost:8000/catalog-service/api/category/categories" 2>/dev/null)
    [ "$code" = "200" ] && { info "ゲートウェイのルーティング確認 (${i} 回目)"; break; }
    sleep 3
done

# 個別サービスへの直接アクセス(§1)はクラスタの外からは不可能だが、同じ検証を k8s の readiness プローブが
# すでに行った(rollout 通過 = 全員 readiness)。SKIP_DIRECT=1 で §1 だけを省略する。
SKIP_DIRECT=1 INSECURE=1 SKIP_SAGA=1 \
    GATEWAY=https://localhost:8000 EUREKA=https://localhost:8761 \
    ./ops/06-smoke-test.sh
smoke=$?

if [ "$KEEP" = "1" ]; then
    info "KEEP=1 — クラスタ維持。使い方: docker exec $CLUSTER kubectl get pods -A"
else
    docker rm -f "$CLUSTER" >/dev/null
    info "クラスタの後片付け完了"
fi
exit "$smoke"
