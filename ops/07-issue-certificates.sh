#!/usr/bin/env bash
# 運用アクション ⑦ — 証明書の発行 + 注入 (docs/18)
#
# 背景: docs/15 §0 で「証明書/キーストア = ❌ リポジトリ外の手動管理 = 🔴」として残っていた項目。
#       サービスは LOCAL_KEY_STORE_PATH(PKCS12) · LOCAL_TRUST_STORE_PATH · LOCAL_CACERT_PATH ·
#       LOCAL_CRT_PATH · LOCAL_KEY_PATH · KAFKA_SSL_*_LOCATION を要求するが、これらのファイルを
#       **どう作るかがどこにも書かれていなかった**。開発者 PC の E:/github/... というパスが
#       yml にそのまま埋め込まれていたのも同じ理由だ(docs/18 §1)。
#
#       このスクリプトがその空白を埋める: 発行 → Java が読めるストアに変換 →
#       env ファイル / k8s Secret に**注入**まで。手で keytool を叩くことがあってはならない。
#
# モード:
#   MODE=dev          ローカル CA を作り、その CA でサービス証明書を発行(既定値、無料・オフライン)
#   MODE=letsencrypt  certbot で実ドメインの証明書を無料発行(ACME)
#   MODE=import       すでに持っている証明書/鍵をストアに変換するだけ
#   MODE=verify       既存の成果物の検証だけ(有効期限・チェーン・SAN・ストアの読み込み)
#
# 使用例:
#   ./ops/07-issue-certificates.sh                                   # 開発用の一式
#   MODE=letsencrypt LE_DOMAIN=api.example.com LE_EMAIL=me@example.com \
#       ./ops/07-issue-certificates.sh
#   MODE=import IMPORT_CERT=fullchain.pem IMPORT_KEY=privkey.pem IMPORT_CHAIN=chain.pem \
#       ./ops/07-issue-certificates.sh
#   MODE=verify ./ops/07-issue-certificates.sh
#   DRY_RUN=1 ./ops/07-issue-certificates.sh                         # 計画だけ出力
#   EXTRA_SANS=shop.lab ./ops/07-issue-certificates.sh               # 既定の SAN に名前を足す(例: 実習の Ingress 名)
set -euo pipefail

MODE="${MODE:-dev}"
OUT_DIR="${OUT_DIR:-./certs}"
DRY_RUN="${DRY_RUN:-0}"
FORCE="${FORCE:-0}"
WARN_DAYS="${WARN_DAYS:-30}"

# ストアのパスワード。
#
# ⚠️ 3 つの値(キーストア・鍵・トラストストア)は**同じでなければならない**。選択ではなく設定上の制約だ:
#   - gateway-server/application-local.yml:54  trust-store-password: ${LOCAL_KEY_STORE_PASSWORD}
#   - */application-local.yml                  key-password: ${LOCAL_KEY_PASSWORD}
#   - RedisCacheConfig                         storePassword: ${LOCAL_KEY_PASSWORD}
# つまりすでに複数の設定が 2 つの名前を混ぜて使っており、違う値にすると必ずどこかが壊れる。
# (PKCS12 はそもそも鍵ごとのパスワードを分けても Java 側のサポートが完全ではない。)
STORE_PASSWORD="${STORE_PASSWORD:-}"

CA_DAYS="${CA_DAYS:-3650}"
LEAF_DAYS="${LEAF_DAYS:-825}"
KEY_ALG="${KEY_ALG:-RSA}"        # RSA | EC
KEY_BITS="${KEY_BITS:-2048}"
CERT_ALIAS="${CERT_ALIAS:-ecommerce}"
ORG="${ORG:-ecommerce-msa}"

# 証明書に入れる名前(SAN)。ここにない名前で接続するとハンドシェイクが壊れる。
# カンマ区切り。IPv4/IPv6 は自動で IP SAN に、それ以外は DNS SAN に分類する。
DEFAULT_SANS="localhost,127.0.0.1,::1,host.docker.internal"
# コンテナ/Compose ネットワークのサービス名
DEFAULT_SANS="$DEFAULT_SANS,eureka-server,gateway-server,config-server"
DEFAULT_SANS="$DEFAULT_SANS,user-service,catalog-service,cart-service,order-service"
DEFAULT_SANS="$DEFAULT_SANS,pay-service,coupon-service,chat-service"
DEFAULT_SANS="$DEFAULT_SANS,kafka,redis,postgres,mongodb,elasticsearch"
# k8s クラスター DNS(ワイルドカードが <サービス>.ecommerce.svc.cluster.local をすべて覆う)
DEFAULT_SANS="$DEFAULT_SANS,*.ecommerce.svc.cluster.local,*.ecommerce.svc,*.ecommerce"
SANS="${SANS:-$DEFAULT_SANS}"
# 既定のリストを**変えずに足す** — 実習の Ingress 名(shop.lab)のようなもの。SANS を丸ごと与えると上のリストを手で写して
# 書く必要があり、リストが変わったときにその写しだけが古くなる。
EXTRA_SANS="${EXTRA_SANS:-}"
[ -z "$EXTRA_SANS" ] || SANS="$SANS,$EXTRA_SANS"

# Let's Encrypt
LE_DOMAIN="${LE_DOMAIN:-}"
LE_EMAIL="${LE_EMAIL:-}"
LE_STAGING="${LE_STAGING:-0}"
LE_LIVE_DIR="${LE_LIVE_DIR:-}"
CERTBOT_ARGS="${CERTBOT_ARGS:---standalone}"

# import
IMPORT_CERT="${IMPORT_CERT:-}"
IMPORT_KEY="${IMPORT_KEY:-}"
IMPORT_CHAIN="${IMPORT_CHAIN:-}"

EMIT_K8S="${EMIT_K8S:-1}"
K8S_NAMESPACE="${K8S_NAMESPACE:-ecommerce}"

# ---------------------------------------------------------------- ユーティリティ

log()  { printf '>>> %s\n' "$*"; }
warn() { printf 'WARN: %s\n' "$*" >&2; }
die()  { printf 'ERROR: %s\n' "$*" >&2; exit 1; }
run()  {
    if [ "$DRY_RUN" = "1" ]; then
        # DRY_RUN の出力はログに残ったり CI コンソールに出たりする。パスワードをそのまま流さない。
        printf '[DRY_RUN] %s\n' "$*" | sed -E "s/(pass:|-storepass |-passout pass:)[^ ']*/\1****/g"
    else
        eval "$@"
    fi
}

need() { command -v "$1" >/dev/null 2>&1 || die "'$1' 가 필요합니다. 설치 후 다시 실행하세요."; }

need openssl
need keytool

is_ip() {
    # IPv4 または IPv6(コロンを含む)なら真
    case "$1" in
        *:*) return 0 ;;
        [0-9]*.[0-9]*.[0-9]*.[0-9]*)
            # 各オクテットが数字かまで確認
            printf '%s' "$1" | grep -Eq '^([0-9]{1,3}\.){3}[0-9]{1,3}$' && return 0 || return 1 ;;
        *) return 1 ;;
    esac
}

# ---------------------------------------------------------------- 準備

mkdir -p "$OUT_DIR"
OUT_DIR="$(cd "$OUT_DIR" && pwd)"

CA_KEY="$OUT_DIR/ca.key"
CA_CRT="$OUT_DIR/ca.crt"
LEAF_KEY="$OUT_DIR/tls.key"
LEAF_CRT="$OUT_DIR/tls.crt"          # leaf + 中間チェーン(fullchain)
LEAF_CSR="$OUT_DIR/tls.csr"
KEYSTORE="$OUT_DIR/keystore.p12"
TRUSTSTORE_P12="$OUT_DIR/truststore.p12"
TRUSTSTORE_JKS="$OUT_DIR/truststore.jks"
KAFKA_KEYSTORE="$OUT_DIR/kafka-keystore.p12"
KAFKA_TRUSTSTORE="$OUT_DIR/kafka-truststore.jks"
ENV_FILE="$OUT_DIR/certs.env"
K8S_SECRET="$OUT_DIR/k8s-tls-keystore.secret.yaml"
RENEW_HOOK="$OUT_DIR/renew-deploy-hook.sh"

# 成果物が誤ってコミットされないよう確認する。秘密鍵が git 履歴に入ると
# DB パスワードのときとまったく同じこと(ops/01)が繰り返される — ファイルを消しても履歴には残る。
if git -C "$OUT_DIR" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    if ! git -C "$OUT_DIR" check-ignore -q "$OUT_DIR" 2>/dev/null; then
        warn "$OUT_DIR 는 git 추적 대상입니다. .gitignore 에 추가하지 않으면 개인키가 커밋됩니다."
        warn "  echo 'certs/' >> .gitignore"
        [ "$FORCE" = "1" ] || die "중단합니다. 의도한 것이라면 FORCE=1 로 다시 실행하세요."
    fi
fi

if [ -z "$STORE_PASSWORD" ]; then
    if [ -f "$ENV_FILE" ]; then
        # 再実行/更新時には既存のパスワードを再利用しないと、デプロイ済みの Secret とずれる。
        STORE_PASSWORD="$(grep -E '^export LOCAL_KEY_STORE_PASSWORD=' "$ENV_FILE" 2>/dev/null \
                          | head -1 | sed -E 's/^[^=]+=//; s/^"//; s/"$//')" || true
        [ -n "$STORE_PASSWORD" ] && log "기존 $ENV_FILE 의 스토어 비밀번호를 재사용합니다."
    fi
fi
if [ -z "$STORE_PASSWORD" ]; then
    STORE_PASSWORD="$(openssl rand -base64 24 | tr -d '\n/+=' | cut -c1-24)"
    log "스토어 비밀번호를 새로 생성했습니다 (certs.env 에 기록됨)."
fi

log "모드=$MODE  출력=$OUT_DIR"

# ---------------------------------------------------------------- 検証関数

verify_artifacts() {
    local failed=0

    log "검증 ①  인증서 체인"
    if [ -f "$CA_CRT" ]; then
        if openssl verify -CAfile "$CA_CRT" "$LEAF_CRT" >/dev/null 2>&1; then
            echo "    OK  leaf 가 CA 로 검증됨"
        else
            # fullchain は leaf+中間がつながっているので -untrusted が必要な場合がある
            if openssl verify -CAfile "$CA_CRT" -untrusted "$LEAF_CRT" "$LEAF_CRT" >/dev/null 2>&1; then
                echo "    OK  leaf 가 중간 인증서를 거쳐 CA 로 검증됨"
            else
                echo "    FAIL 체인 검증 실패"; failed=1
            fi
        fi
    else
        echo "    SKIP CA 파일 없음(공인 인증서는 시스템 신뢰 저장소를 사용)"
    fi

    log "검증 ②  키와 인증서가 같은 쌍인가"
    local c k
    c="$(openssl x509 -noout -pubkey -in "$LEAF_CRT" | openssl sha256)"
    k="$(openssl pkey -pubout -in "$LEAF_KEY" | openssl sha256)"
    if [ "$c" = "$k" ]; then echo "    OK  공개키 일치"; else echo "    FAIL 인증서와 개인키가 다른 쌍입니다"; failed=1; fi

    log "검증 ③  SAN"
    local san
    san="$(openssl x509 -noout -ext subjectAltName -in "$LEAF_CRT" 2>/dev/null | tail -n +2 | tr -d ' ')"
    if [ -n "$san" ]; then
        echo "    $san"
        case "$san" in
            *DNS:localhost*|*localhost*) echo "    OK  localhost 포함" ;;
            *) warn "    localhost 가 SAN 에 없습니다 — 로컬 기동 시 핸드셰이크가 실패합니다" ;;
        esac
    else
        echo "    FAIL SAN 이 없습니다. CN 만 있는 인증서는 자바 17 이 거부합니다"; failed=1
    fi

    log "검증 ④  만료일"
    local end days
    end="$(openssl x509 -noout -enddate -in "$LEAF_CRT" | cut -d= -f2)"
    days="$(( ( $(date -d "$end" +%s) - $(date +%s) ) / 86400 ))"
    echo "    만료: $end (${days}일 남음)"
    if [ "$days" -lt 0 ]; then
        echo "    FAIL 이미 만료되었습니다"; failed=1
    elif [ "$days" -lt "$WARN_DAYS" ]; then
        warn "    ${WARN_DAYS}일 이내에 만료됩니다 — 갱신하세요"
    fi

    log "검증 ⑤  자바가 실제로 스토어를 읽는가"
    # サービスが起動中に通るのと同じ経路を前もって踏んでみる。
    # (ここで失敗すると 'Invalid keystore format' / 'password was incorrect' で起動が死ぬ)
    local s
    for s in "$KEYSTORE:PKCS12" "$TRUSTSTORE_P12:PKCS12" "$TRUSTSTORE_JKS:JKS" \
             "$KAFKA_KEYSTORE:PKCS12" "$KAFKA_TRUSTSTORE:JKS"; do
        local path="${s%:*}" type="${s##*:}"
        [ -f "$path" ] || { echo "    SKIP $(basename "$path") 없음"; continue; }
        if keytool -list -keystore "$path" -storetype "$type" -storepass "$STORE_PASSWORD" >/dev/null 2>&1; then
            echo "    OK  $(basename "$path") ($type)"
        else
            echo "    FAIL $(basename "$path") ($type) 를 열 수 없습니다"; failed=1
        fi
    done

    log "검증 ⑥  개인키 파일 권한"
    local f
    for f in "$LEAF_KEY" "$CA_KEY"; do
        [ -f "$f" ] || continue
        local perm; perm="$(stat -c '%a' "$f")"
        if [ "$perm" = "600" ]; then echo "    OK  $(basename "$f") 600"
        else warn "    $(basename "$f") 권한이 $perm 입니다 (600 권장)"; fi
    done

    return $failed
}

if [ "$MODE" = "verify" ]; then
    [ -f "$LEAF_CRT" ] || die "$LEAF_CRT 가 없습니다. 먼저 발급하세요."
    verify_artifacts && { log "검증 통과"; exit 0; } || die "검증 실패 — 위 FAIL 항목을 확인하세요."
fi

# ---------------------------------------------------------------- 発行

write_san_config() {
    # openssl 拡張設定を生成。DNS/IP を分類して SAN に入れる。
    local cfg="$1" dns=0 ip=0 entry
    {
        echo "[req]"
        echo "distinguished_name = dn"
        echo "req_extensions = v3_req"
        echo "prompt = no"
        echo "[dn]"
        echo "CN = ${CN:-localhost}"
        echo "O = $ORG"
        echo "[v3_req]"
        echo "basicConstraints = critical, CA:FALSE"
        echo "keyUsage = critical, digitalSignature, keyEncipherment"
        # サービスは互いに**クライアントとしても**接続する(Kafka mTLS、Feign、Eureka)。
        # serverAuth だけを入れると mTLS で相手が我々の証明書を拒否する。
        echo "extendedKeyUsage = serverAuth, clientAuth"
        echo "subjectAltName = @alt_names"
        echo "[alt_names]"
    } > "$cfg"

    local IFS=','
    for entry in $SANS; do
        entry="$(printf '%s' "$entry" | tr -d '[:space:]')"
        [ -n "$entry" ] || continue
        if is_ip "$entry"; then
            ip=$((ip + 1)); echo "IP.$ip = $entry" >> "$cfg"
        else
            dns=$((dns + 1)); echo "DNS.$dns = $entry" >> "$cfg"
        fi
    done
    log "SAN: DNS ${dns}개, IP ${ip}개"
}

issue_dev() {
    local cfg="$OUT_DIR/openssl-san.cnf"

    if [ -f "$CA_CRT" ] && [ -f "$CA_KEY" ] && [ "$FORCE" != "1" ]; then
        log "기존 로컬 CA 를 재사용합니다 ($CA_CRT). 새로 만들려면 FORCE=1."
    else
        log "로컬 CA 생성 (${CA_DAYS}일)"
        run "openssl req -x509 -newkey $KEY_ALG:$KEY_BITS -sha256 -days $CA_DAYS -nodes \
             -keyout '$CA_KEY' -out '$CA_CRT' \
             -subj '/O=$ORG/CN=$ORG local development CA' \
             -addext 'basicConstraints=critical,CA:TRUE,pathlen:0' \
             -addext 'keyUsage=critical,keyCertSign,cRLSign' 2>/dev/null"
    fi

    write_san_config "$cfg"

    log "서비스 인증서 발급 (${LEAF_DAYS}일)"
    run "openssl req -new -newkey $KEY_ALG:$KEY_BITS -nodes \
         -keyout '$LEAF_KEY' -out '$LEAF_CSR' -config '$cfg' 2>/dev/null"
    run "openssl x509 -req -in '$LEAF_CSR' -CA '$CA_CRT' -CAkey '$CA_KEY' -CAcreateserial \
         -out '$LEAF_CRT' -days $LEAF_DAYS -sha256 \
         -extfile '$cfg' -extensions v3_req 2>/dev/null"
    run "rm -f '$LEAF_CSR'"
}

issue_letsencrypt() {
    need certbot
    [ -n "$LE_DOMAIN" ] || die "MODE=letsencrypt 에는 LE_DOMAIN 이 필요합니다 (예: api.example.com)"
    [ -n "$LE_EMAIL" ]  || die "MODE=letsencrypt 에는 LE_EMAIL 이 필요합니다 (만료 알림 수신용)"

    local staging=""
    [ "$LE_STAGING" = "1" ] && staging="--staging"

    # 注意: --standalone は 80 番ポートを一時的に占有する。ゲートウェイが 80 を使っていれば
    # CERTBOT_ARGS を --webroot -w <パス> や DNS-01 プラグインに替える必要がある。
    # ワイルドカード証明書は DNS-01 でしか取れない。
    log "certbot 으로 $LE_DOMAIN 인증서 발급 (staging=$LE_STAGING)"
    run "certbot certonly --non-interactive --agree-tos \
         -m '$LE_EMAIL' -d '$LE_DOMAIN' $staging $CERTBOT_ARGS"

    local live="${LE_LIVE_DIR:-/etc/letsencrypt/live/$LE_DOMAIN}"
    if [ "$DRY_RUN" = "1" ]; then
        log "[DRY_RUN] $live/{fullchain,privkey,chain}.pem 을 $OUT_DIR 로 복사"
        return
    fi
    [ -d "$live" ] || die "$live 이 없습니다. certbot 출력 경로를 LE_LIVE_DIR 로 지정하세요."

    cp "$live/fullchain.pem" "$LEAF_CRT"
    cp "$live/privkey.pem"   "$LEAF_KEY"
    # 公的な証明書はシステムの信頼ストアで検証されるが、Java トラストストアを別に使う
    # 構成(Kafka mTLS)では発行者チェーンが必要だ。
    [ -f "$live/chain.pem" ] && cp "$live/chain.pem" "$CA_CRT"

    write_renew_hook
}

import_existing() {
    [ -n "$IMPORT_CERT" ] || die "MODE=import 에는 IMPORT_CERT 가 필요합니다"
    [ -n "$IMPORT_KEY" ]  || die "MODE=import 에는 IMPORT_KEY 가 필요합니다"
    log "기존 인증서 가져오기"
    run "cp '$IMPORT_CERT' '$LEAF_CRT'"
    run "cp '$IMPORT_KEY'  '$LEAF_KEY'"
    if [ -n "$IMPORT_CHAIN" ]; then run "cp '$IMPORT_CHAIN' '$CA_CRT'"; fi
}

write_renew_hook() {
    # Let's Encrypt は 90 日ごとに更新される。更新は PEM だけを替えるので、キーストアを作り直さ
    # ないと**サービスは古い証明書を使い続ける**。このフックがその隙間を埋める。
    cat > "$RENEW_HOOK" <<HOOK
#!/usr/bin/env bash
# certbot 갱신 후 자동 실행되는 훅. 아래 위치에 심볼릭 링크로 걸어 두세요:
#   sudo ln -sf "$RENEW_HOOK" /etc/letsencrypt/renewal-hooks/deploy/rebuild-java-stores.sh
set -euo pipefail
MODE=import \\
IMPORT_CERT="\${RENEWED_LINEAGE:-/etc/letsencrypt/live/$LE_DOMAIN}/fullchain.pem" \\
IMPORT_KEY="\${RENEWED_LINEAGE:-/etc/letsencrypt/live/$LE_DOMAIN}/privkey.pem" \\
IMPORT_CHAIN="\${RENEWED_LINEAGE:-/etc/letsencrypt/live/$LE_DOMAIN}/chain.pem" \\
OUT_DIR="$OUT_DIR" \\
STORE_PASSWORD="\${STORE_PASSWORD:-}" \\
  "$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"

# 새 스토어를 클러스터에 반영 (k8s 를 쓰는 경우)
if command -v kubectl >/dev/null 2>&1; then
    kubectl apply -f "$K8S_SECRET"
    # Secret 볼륨은 kubelet 이 갱신하지만, 자바는 기동 시 한 번만 키스토어를 읽는다.
    kubectl -n "$K8S_NAMESPACE" rollout restart deployment
fi
HOOK
    chmod +x "$RENEW_HOOK"
    log "갱신 훅 생성: $RENEW_HOOK"
}

case "$MODE" in
    dev)         issue_dev ;;
    letsencrypt) issue_letsencrypt ;;
    import)      import_existing ;;
    *)           die "알 수 없는 MODE=$MODE (dev|letsencrypt|import|verify)" ;;
esac

# ---------------------------------------------------------------- ストア変換

build_stores() {
    log "자바 키스토어/트러스트스토어 생성"

    local certfile=""
    [ -f "$CA_CRT" ] && certfile="-certfile '$CA_CRT'"

    run "rm -f '$KEYSTORE'"
    run "openssl pkcs12 -export -name '$CERT_ALIAS' \
         -in '$LEAF_CRT' -inkey '$LEAF_KEY' $certfile \
         -out '$KEYSTORE' -passout pass:'$STORE_PASSWORD'"

    if [ -f "$CA_CRT" ]; then
        # トラストストアは両方の形式で作る。**中身が違う** — 用途が違うからだ。
        #
        #   - PKCS12: JVM 全体のトラストストア。公的 CA + 内部 CA
        #   - JKS   : Kafka クライアント専用。内部 CA だけ
        run "rm -f '$TRUSTSTORE_P12' '$TRUSTSTORE_JKS'"

        # ── ⚠️ PKCS12 は必ず JDK の cacerts を**土台に**作る ──────────────
        #
        # マニフェストがこのファイルを `-Djavax.net.ssl.trustStore` で渡す(k8s/30·31·32 …)。
        # そのオプションは JDK 既定の cacerts に**足すのではなく置き換える。** だから以前のように
        # 内部 CA 1 つだけを入れると信頼リストが 1 個になり(既定の cacerts は 151 個)、
        # **公的証明書を使う外部通信がすべて死ぬ:**
        #
        #   · S3 画像アップロード  → PKIX path building failed(商品登録がここで止まった)
        #   · PayPal API       → 決済
        #   · Gmail SMTP       → 登録確認メール
        #   · OAuth トークンエンドポイント → ソーシャルログイン
        #
        # 症状が「証明書が見つからない」なので AWS キーの問題と誤解しやすい。キーを替えても
        # 同じだ — TLS ハンドシェイクで止まるので資格情報までたどり着きもしない。
        #
        # cacerts は実行する側の JDK のものを使う。コンテナの JRE と完全に同じではないが
        # 公的ルートはゆっくり変わるので実用上問題ない。変わったらこのスクリプトを再度
        # 回して Secret を更新する。
        local cacerts
        cacerts=$(java -XshowSettings:properties -version 2>&1 \
            | sed -n 's/.*java\.home = //p' | head -1)
        cacerts="${cacerts}/lib/security/cacerts"

        if [ -f "$cacerts" ]; then
            run "keytool -importkeystore -noprompt \
                 -srckeystore '$cacerts' -srcstorepass changeit \
                 -destkeystore '$TRUSTSTORE_P12' -deststoretype PKCS12 \
                 -deststorepass '$STORE_PASSWORD' 2>/dev/null"
        else
            warn "JDK cacerts 를 찾지 못했습니다($cacerts) — 트러스트스토어에 공인 CA 가 빠집니다."
            warn "  그러면 S3·PayPal·SMTP 같은 바깥 HTTPS 가 전부 PKIX 오류로 실패합니다."
        fi

        run "keytool -importcert -noprompt -alias ca -file '$CA_CRT' \
             -keystore '$TRUSTSTORE_P12' -storetype PKCS12 -storepass '$STORE_PASSWORD' 2>/dev/null"

        # Kafka は内部ブローカーとしか話さない。公的 CA を入れる理由がないので入れない —
        # 信頼範囲は必要な分だけ。
        run "keytool -importcert -noprompt -alias ca -file '$CA_CRT' \
             -keystore '$TRUSTSTORE_JKS' -storetype JKS -storepass '$STORE_PASSWORD' 2>/dev/null"

        if [ "${DRY_RUN:-0}" != "1" ] && [ -f "$TRUSTSTORE_P12" ]; then
            local n
            n=$(keytool -list -keystore "$TRUSTSTORE_P12" -storepass "$STORE_PASSWORD" 2>/dev/null \
                | grep -c 'trustedCertEntry' || true)
            # 1 個なら内部 CA だけが入ったということだ — 上の事故がそのまま再現される。
            if [ "${n:-0}" -le 1 ]; then
                warn "트러스트스토어 항목이 ${n}개뿐입니다 — 공인 CA 가 빠졌습니다."
                warn "  바깥 HTTPS(S3·PayPal·SMTP)가 PKIX 오류로 실패합니다."
            else
                printf '  신뢰 항목 %s개 (공인 CA + 내부 CA)\n' "$n"
            fi
        fi
    else
        warn "CA/체인 파일이 없어 트러스트스토어를 만들지 않았습니다(공인 인증서면 정상)."
    fi

    # Kafka は同じアイデンティティを使うがファイル名を分けておく。
    # k8s/10-configmap.yaml がこの名前を指している。
    run "cp '$KEYSTORE' '$KAFKA_KEYSTORE'"
    [ -f "$TRUSTSTORE_JKS" ] && run "cp '$TRUSTSTORE_JKS' '$KAFKA_TRUSTSTORE'"

    if [ "$DRY_RUN" != "1" ]; then
        chmod 600 "$LEAF_KEY" 2>/dev/null || true
        [ -f "$CA_KEY" ] && chmod 600 "$CA_KEY"
        chmod 600 "$KEYSTORE" "$KAFKA_KEYSTORE" 2>/dev/null || true
        chmod 644 "$LEAF_CRT" 2>/dev/null || true
    fi
}

build_stores

# ---------------------------------------------------------------- 注入 ① env ファイル

emit_env() {
    if [ "$DRY_RUN" = "1" ]; then log "[DRY_RUN] $ENV_FILE 생성"; return; fi
    cat > "$ENV_FILE" <<ENV
# ops/07-issue-certificates.sh 가 생성. 직접 편집하지 말 것 — 재발급 시 덮어써진다.
# 사용:  set -a; source $ENV_FILE; set +a;  ./gradlew :user-service:bootRun
#
# ⚠️ 이 파일과 같은 디렉터리의 *.key / *.p12 는 개인키다. 커밋 금지, 공유 금지.

# ---- 서비스 HTTPS (server.ssl.*) ----
export LOCAL_KEY_STORE_PATH="$KEYSTORE"
export LOCAL_KEY_STORE_PASSWORD="$STORE_PASSWORD"
export LOCAL_KEY_PASSWORD="$STORE_PASSWORD"
export LOCAL_TRUST_STORE_PATH="$TRUSTSTORE_P12"

# ---- PEM (Redis SSL, Elasticsearch 트러스트 번들) ----
export LOCAL_CACERT_PATH="$CA_CRT"
export LOCAL_CRT_PATH="$LEAF_CRT"
export LOCAL_KEY_PATH="$LEAF_KEY"

# ---- Kafka mTLS ----
# 브로커가 SSL 리스너로 떠 있을 때만 SSL 로 바꾸세요. PLAINTEXT 로컬 브로커에 SSL 로 붙으면
# 'Connection to node -1 terminated during authentication' 으로 조용히 실패합니다.
export KAFKA_SECURITY_PROTOCOL="\${KAFKA_SECURITY_PROTOCOL:-PLAINTEXT}"
export KAFKA_SSL_KEY_STORE_LOCATION="$KAFKA_KEYSTORE"
export KAFKA_SSL_KEY_STORE_PASSWORD="$STORE_PASSWORD"
export KAFKA_SSL_KEY_STORE_TYPE="PKCS12"
export KAFKA_SSL_TRUST_STORE_LOCATION="$KAFKA_TRUSTSTORE"
export KAFKA_SSL_TRUST_STORE_PASSWORD="$STORE_PASSWORD"
export KAFKA_SSL_TRUST_STORE_TYPE="JKS"
ENV
    chmod 600 "$ENV_FILE"
    log "env 파일 생성: $ENV_FILE"
}

emit_env

# ---------------------------------------------------------------- 注入 ② k8s Secret

emit_k8s_secret() {
    [ "$EMIT_K8S" = "1" ] || return 0
    if [ "$DRY_RUN" = "1" ]; then log "[DRY_RUN] $K8S_SECRET 생성"; return; fi

    b64() { base64 -w0 < "$1"; }

    {
        cat <<HEAD
# ops/07-issue-certificates.sh 가 생성. **개인키가 들어 있으므로 커밋 금지.**
# 적용:  kubectl apply -f $(basename "$K8S_SECRET")
#
# 각 Deployment 는 이 Secret 을 /app/resources 에 마운트하고
# LOCAL_KEY_STORE_PATH=/app/resources/keystore.p12 로 참조한다(k8s/31-gateway-server.yaml 등).
apiVersion: v1
kind: Secret
metadata:
  name: tls-keystore
  namespace: $K8S_NAMESPACE
type: Opaque
data:
HEAD
        printf '  keystore.p12: %s\n' "$(b64 "$KEYSTORE")"
        [ -f "$TRUSTSTORE_P12" ] && printf '  truststore.p12: %s\n' "$(b64 "$TRUSTSTORE_P12")"
        [ -f "$TRUSTSTORE_JKS" ] && printf '  truststore.jks: %s\n' "$(b64 "$TRUSTSTORE_JKS")"
        [ -f "$KAFKA_KEYSTORE" ] && printf '  kafka-keystore.p12: %s\n' "$(b64 "$KAFKA_KEYSTORE")"
        [ -f "$KAFKA_TRUSTSTORE" ] && printf '  kafka-truststore.jks: %s\n' "$(b64 "$KAFKA_TRUSTSTORE")"
        [ -f "$CA_CRT" ] && printf '  ca.crt: %s\n' "$(b64 "$CA_CRT")"
        printf '  tls.crt: %s\n' "$(b64 "$LEAF_CRT")"
        printf '  tls.key: %s\n' "$(b64 "$LEAF_KEY")"
    } > "$K8S_SECRET"

    chmod 600 "$K8S_SECRET"
    log "k8s Secret 생성: $K8S_SECRET"
}

emit_k8s_secret

# ---------------------------------------------------------------- 検証

if [ "$DRY_RUN" = "1" ]; then
    log "DRY_RUN 이므로 검증을 건너뜁니다."
    exit 0
fi

verify_artifacts || die "산출물 검증에 실패했습니다 — 위 FAIL 항목을 확인하세요."

cat <<NEXT

>>> 완료. 다음 단계:

  1) 로컬 실행
       set -a; source $ENV_FILE; set +a
       ./gradlew :gateway-server:bootRun

  2) 브라우저/curl 이 로컬 CA 를 믿게 하려면 (MODE=dev 일 때만)
       curl --cacert $CA_CRT https://localhost:8000/actuator/health
       # 시스템 신뢰 저장소에 넣으려면:
       #   sudo cp $CA_CRT /usr/local/share/ca-certificates/${ORG}-dev.crt && sudo update-ca-certificates

  3) k8s 주입
       kubectl apply -f $K8S_SECRET
       kubectl -n $K8S_NAMESPACE patch secret ecommerce-secrets --type merge -p \\
         '{"stringData":{"LOCAL_KEY_STORE_PASSWORD":"<위 비밀번호>","LOCAL_KEY_PASSWORD":"<위 비밀번호>","KAFKA_SSL_KEY_STORE_PASSWORD":"<위 비밀번호>","KAFKA_SSL_TRUST_STORE_PASSWORD":"<위 비밀번호>"}}'
       kubectl -n $K8S_NAMESPACE rollout restart deployment
     (비밀번호는 $ENV_FILE 안에 있습니다. 화면에 출력하지 않았습니다.)

  4) 만료 감시
       MODE=verify ./ops/07-issue-certificates.sh     # cron 에 걸어 두면 만료 ${WARN_DAYS}일 전에 경고

NEXT
