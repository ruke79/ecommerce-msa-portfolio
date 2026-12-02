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

need() { command -v "$1" >/dev/null 2>&1 || die "'$1' が必要です。インストール後に再実行してください。"; }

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
        warn "$OUT_DIR は git の追跡対象です。.gitignore に追加しないと秘密鍵がコミットされます。"
        warn "  echo 'certs/' >> .gitignore"
        [ "$FORCE" = "1" ] || die "中断します。意図したものなら FORCE=1 で再実行してください。"
    fi
fi

if [ -z "$STORE_PASSWORD" ]; then
    if [ -f "$ENV_FILE" ]; then
        # 再実行/更新時には既存のパスワードを再利用しないと、デプロイ済みの Secret とずれる。
        STORE_PASSWORD="$(grep -E '^export LOCAL_KEY_STORE_PASSWORD=' "$ENV_FILE" 2>/dev/null \
                          | head -1 | sed -E 's/^[^=]+=//; s/^"//; s/"$//')" || true
        [ -n "$STORE_PASSWORD" ] && log "既存の $ENV_FILE のストアパスワードを再利用します。"
    fi
fi
if [ -z "$STORE_PASSWORD" ]; then
    STORE_PASSWORD="$(openssl rand -base64 24 | tr -d '\n/+=' | cut -c1-24)"
    log "ストアパスワードを新たに生成しました (certs.env に記録済み)。"
fi

log "モード=$MODE  出力=$OUT_DIR"

# ---------------------------------------------------------------- 検証関数

verify_artifacts() {
    local failed=0

    log "検証 ①  証明書チェーン"
    if [ -f "$CA_CRT" ]; then
        if openssl verify -CAfile "$CA_CRT" "$LEAF_CRT" >/dev/null 2>&1; then
            echo "    OK  leaf が CA で検証された"
        else
            # fullchain は leaf+中間がつながっているので -untrusted が必要な場合がある
            if openssl verify -CAfile "$CA_CRT" -untrusted "$LEAF_CRT" "$LEAF_CRT" >/dev/null 2>&1; then
                echo "    OK  leaf が中間証明書を経て CA で検証された"
            else
                echo "    FAIL チェーン検証失敗"; failed=1
            fi
        fi
    else
        echo "    SKIP CA ファイルなし(公的証明書はシステムの信頼ストアを使用)"
    fi

    log "検証 ②  鍵と証明書が同じペアか"
    local c k
    c="$(openssl x509 -noout -pubkey -in "$LEAF_CRT" | openssl sha256)"
    k="$(openssl pkey -pubout -in "$LEAF_KEY" | openssl sha256)"
    if [ "$c" = "$k" ]; then echo "    OK  公開鍵一致"; else echo "    FAIL 証明書と秘密鍵が別のペアです"; failed=1; fi

    log "検証 ③  SAN"
    local san
    san="$(openssl x509 -noout -ext subjectAltName -in "$LEAF_CRT" 2>/dev/null | tail -n +2 | tr -d ' ')"
    if [ -n "$san" ]; then
        echo "    $san"
        case "$san" in
            *DNS:localhost*|*localhost*) echo "    OK  localhost を含む" ;;
            *) warn "    localhost が SAN にありません — ローカル起動時にハンドシェイクが失敗します" ;;
        esac
    else
        echo "    FAIL SAN がありません。CN だけの証明書は Java 17 が拒否します"; failed=1
    fi

    log "検証 ④  有効期限"
    local end days
    end="$(openssl x509 -noout -enddate -in "$LEAF_CRT" | cut -d= -f2)"
    days="$(( ( $(date -d "$end" +%s) - $(date +%s) ) / 86400 ))"
    echo "    有効期限: $end (残り ${days} 日)"
    if [ "$days" -lt 0 ]; then
        echo "    FAIL すでに期限切れです"; failed=1
    elif [ "$days" -lt "$WARN_DAYS" ]; then
        warn "    ${WARN_DAYS} 日以内に期限切れになります — 更新してください"
    fi

    log "検証 ⑤  Java が実際にストアを読めるか"
    # サービスが起動中に通るのと同じ経路を前もって踏んでみる。
    # (ここで失敗すると 'Invalid keystore format' / 'password was incorrect' で起動が死ぬ)
    local s
    for s in "$KEYSTORE:PKCS12" "$TRUSTSTORE_P12:PKCS12" "$TRUSTSTORE_JKS:JKS" \
             "$KAFKA_KEYSTORE:PKCS12" "$KAFKA_TRUSTSTORE:JKS"; do
        local path="${s%:*}" type="${s##*:}"
        [ -f "$path" ] || { echo "    SKIP $(basename "$path") なし"; continue; }
        if keytool -list -keystore "$path" -storetype "$type" -storepass "$STORE_PASSWORD" >/dev/null 2>&1; then
            echo "    OK  $(basename "$path") ($type)"
        else
            echo "    FAIL $(basename "$path") ($type) を開けません"; failed=1
        fi
    done

    log "検証 ⑥  秘密鍵ファイルの権限"
    local f
    for f in "$LEAF_KEY" "$CA_KEY"; do
        [ -f "$f" ] || continue
        local perm; perm="$(stat -c '%a' "$f")"
        if [ "$perm" = "600" ]; then echo "    OK  $(basename "$f") 600"
        else warn "    $(basename "$f") の権限が $perm です (600 推奨)"; fi
    done

    return $failed
}

if [ "$MODE" = "verify" ]; then
    [ -f "$LEAF_CRT" ] || die "$LEAF_CRT がありません。先に発行してください。"
    verify_artifacts && { log "検証合格"; exit 0; } || die "検証失敗 — 上の FAIL 項目を確認してください。"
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
    log "SAN: DNS ${dns} 個、IP ${ip} 個"
}

issue_dev() {
    local cfg="$OUT_DIR/openssl-san.cnf"

    if [ -f "$CA_CRT" ] && [ -f "$CA_KEY" ] && [ "$FORCE" != "1" ]; then
        log "既存のローカル CA を再利用します ($CA_CRT). 新しく作るなら FORCE=1。"
    else
        log "ローカル CA 作成 (${CA_DAYS} 日)"
        run "openssl req -x509 -newkey $KEY_ALG:$KEY_BITS -sha256 -days $CA_DAYS -nodes \
             -keyout '$CA_KEY' -out '$CA_CRT' \
             -subj '/O=$ORG/CN=$ORG local development CA' \
             -addext 'basicConstraints=critical,CA:TRUE,pathlen:0' \
             -addext 'keyUsage=critical,keyCertSign,cRLSign' 2>/dev/null"
    fi

    write_san_config "$cfg"

    log "サービス証明書の発行 (${LEAF_DAYS} 日)"
    run "openssl req -new -newkey $KEY_ALG:$KEY_BITS -nodes \
         -keyout '$LEAF_KEY' -out '$LEAF_CSR' -config '$cfg' 2>/dev/null"
    run "openssl x509 -req -in '$LEAF_CSR' -CA '$CA_CRT' -CAkey '$CA_KEY' -CAcreateserial \
         -out '$LEAF_CRT' -days $LEAF_DAYS -sha256 \
         -extfile '$cfg' -extensions v3_req 2>/dev/null"
    run "rm -f '$LEAF_CSR'"
}

issue_letsencrypt() {
    need certbot
    [ -n "$LE_DOMAIN" ] || die "MODE=letsencrypt には LE_DOMAIN が必要です (例: api.example.com)"
    [ -n "$LE_EMAIL" ]  || die "MODE=letsencrypt には LE_EMAIL が必要です (期限切れ通知の受信用)"

    local staging=""
    [ "$LE_STAGING" = "1" ] && staging="--staging"

    # 注意: --standalone は 80 番ポートを一時的に占有する。ゲートウェイが 80 を使っていれば
    # CERTBOT_ARGS を --webroot -w <パス> や DNS-01 プラグインに替える必要がある。
    # ワイルドカード証明書は DNS-01 でしか取れない。
    log "certbot で $LE_DOMAIN の証明書を発行 (staging=$LE_STAGING)"
    run "certbot certonly --non-interactive --agree-tos \
         -m '$LE_EMAIL' -d '$LE_DOMAIN' $staging $CERTBOT_ARGS"

    local live="${LE_LIVE_DIR:-/etc/letsencrypt/live/$LE_DOMAIN}"
    if [ "$DRY_RUN" = "1" ]; then
        log "[DRY_RUN] $live/{fullchain,privkey,chain}.pem を $OUT_DIR へコピー"
        return
    fi
    [ -d "$live" ] || die "$live がありません。certbot の出力パスを LE_LIVE_DIR で指定してください。"

    cp "$live/fullchain.pem" "$LEAF_CRT"
    cp "$live/privkey.pem"   "$LEAF_KEY"
    # 公的な証明書はシステムの信頼ストアで検証されるが、Java トラストストアを別に使う
    # 構成(Kafka mTLS)では発行者チェーンが必要だ。
    [ -f "$live/chain.pem" ] && cp "$live/chain.pem" "$CA_CRT"

    write_renew_hook
}

import_existing() {
    [ -n "$IMPORT_CERT" ] || die "MODE=import には IMPORT_CERT が必要です"
    [ -n "$IMPORT_KEY" ]  || die "MODE=import には IMPORT_KEY が必要です"
    log "既存証明書のインポート"
    run "cp '$IMPORT_CERT' '$LEAF_CRT'"
    run "cp '$IMPORT_KEY'  '$LEAF_KEY'"
    if [ -n "$IMPORT_CHAIN" ]; then run "cp '$IMPORT_CHAIN' '$CA_CRT'"; fi
}

write_renew_hook() {
    # Let's Encrypt は 90 日ごとに更新される。更新は PEM だけを替えるので、キーストアを作り直さ
    # ないと**サービスは古い証明書を使い続ける**。このフックがその隙間を埋める。
    cat > "$RENEW_HOOK" <<HOOK
#!/usr/bin/env bash
# certbot の更新後に自動実行されるフック。次の場所にシンボリックリンクを張っておいてください:
#   sudo ln -sf "$RENEW_HOOK" /etc/letsencrypt/renewal-hooks/deploy/rebuild-java-stores.sh
set -euo pipefail
MODE=import \\
IMPORT_CERT="\${RENEWED_LINEAGE:-/etc/letsencrypt/live/$LE_DOMAIN}/fullchain.pem" \\
IMPORT_KEY="\${RENEWED_LINEAGE:-/etc/letsencrypt/live/$LE_DOMAIN}/privkey.pem" \\
IMPORT_CHAIN="\${RENEWED_LINEAGE:-/etc/letsencrypt/live/$LE_DOMAIN}/chain.pem" \\
OUT_DIR="$OUT_DIR" \\
STORE_PASSWORD="\${STORE_PASSWORD:-}" \\
  "$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"

# 新しいストアをクラスタに反映 (k8s を使う場合)
if command -v kubectl >/dev/null 2>&1; then
    kubectl apply -f "$K8S_SECRET"
    # Secret ボリュームは kubelet が更新するが、Java は起動時に一度だけキーストアを読む。
    kubectl -n "$K8S_NAMESPACE" rollout restart deployment
fi
HOOK
    chmod +x "$RENEW_HOOK"
    log "更新フック作成: $RENEW_HOOK"
}

case "$MODE" in
    dev)         issue_dev ;;
    letsencrypt) issue_letsencrypt ;;
    import)      import_existing ;;
    *)           die "不明な MODE=$MODE (dev|letsencrypt|import|verify)" ;;
esac

# ---------------------------------------------------------------- ストア変換

build_stores() {
    log "Java キーストア/トラストストア作成"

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
            warn "JDK cacerts が見つかりませんでした($cacerts) — トラストストアに公的 CA が入りません。"
            warn "  すると S3・PayPal・SMTP のような外部 HTTPS がすべて PKIX エラーで失敗します。"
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
                warn "トラストストアの項目が ${n} 個だけです — 公的 CA が抜けています。"
                warn "  外部 HTTPS(S3・PayPal・SMTP)が PKIX エラーで失敗します。"
            else
                printf '  信頼項目 %s 個 (公的 CA + 内部 CA)\n' "$n"
            fi
        fi
    else
        warn "CA/チェーンファイルがないのでトラストストアを作りませんでした(公的証明書なら正常)。"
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
    if [ "$DRY_RUN" = "1" ]; then log "[DRY_RUN] $ENV_FILE 作成"; return; fi
    cat > "$ENV_FILE" <<ENV
# ops/07-issue-certificates.sh が生成。直接編集しないこと — 再発行時に上書きされる。
# 使い方:  set -a; source $ENV_FILE; set +a;  ./gradlew :user-service:bootRun
#
# ⚠️ このファイルと同じディレクトリの *.key / *.p12 は秘密鍵だ。コミット禁止、共有禁止。

# ---- サービス HTTPS (server.ssl.*) ----
export LOCAL_KEY_STORE_PATH="$KEYSTORE"
export LOCAL_KEY_STORE_PASSWORD="$STORE_PASSWORD"
export LOCAL_KEY_PASSWORD="$STORE_PASSWORD"
export LOCAL_TRUST_STORE_PATH="$TRUSTSTORE_P12"

# ---- PEM (Redis SSL, Elasticsearch トラストバンドル) ----
export LOCAL_CACERT_PATH="$CA_CRT"
export LOCAL_CRT_PATH="$LEAF_CRT"
export LOCAL_KEY_PATH="$LEAF_KEY"

# ---- Kafka mTLS ----
# ブローカーが SSL リスナーで起動しているときだけ SSL に変えてください。PLAINTEXT のローカルブローカーに SSL で接続すると
# 'Connection to node -1 terminated during authentication' で静かに失敗します。
export KAFKA_SECURITY_PROTOCOL="\${KAFKA_SECURITY_PROTOCOL:-PLAINTEXT}"
export KAFKA_SSL_KEY_STORE_LOCATION="$KAFKA_KEYSTORE"
export KAFKA_SSL_KEY_STORE_PASSWORD="$STORE_PASSWORD"
export KAFKA_SSL_KEY_STORE_TYPE="PKCS12"
export KAFKA_SSL_TRUST_STORE_LOCATION="$KAFKA_TRUSTSTORE"
export KAFKA_SSL_TRUST_STORE_PASSWORD="$STORE_PASSWORD"
export KAFKA_SSL_TRUST_STORE_TYPE="JKS"
ENV
    chmod 600 "$ENV_FILE"
    log "env ファイル作成: $ENV_FILE"
}

emit_env

# ---------------------------------------------------------------- 注入 ② k8s Secret

emit_k8s_secret() {
    [ "$EMIT_K8S" = "1" ] || return 0
    if [ "$DRY_RUN" = "1" ]; then log "[DRY_RUN] $K8S_SECRET 作成"; return; fi

    b64() { base64 -w0 < "$1"; }

    {
        cat <<HEAD
# ops/07-issue-certificates.sh が生成。**秘密鍵が入っているのでコミット禁止。**
# 適用:  kubectl apply -f $(basename "$K8S_SECRET")
#
# 各 Deployment はこの Secret を /app/resources にマウントし
# LOCAL_KEY_STORE_PATH=/app/resources/keystore.p12 で参照する(k8s/31-gateway-server.yaml など)。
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
    log "k8s Secret 作成: $K8S_SECRET"
}

emit_k8s_secret

# ---------------------------------------------------------------- 検証

if [ "$DRY_RUN" = "1" ]; then
    log "DRY_RUN なので検証をスキップします。"
    exit 0
fi

verify_artifacts || die "成果物の検証に失敗しました — 上の FAIL 項目を確認してください。"

cat <<NEXT

>>> 完了。次のステップ:

  1) ローカル実行
       set -a; source $ENV_FILE; set +a
       ./gradlew :gateway-server:bootRun

  2) ブラウザ/curl にローカル CA を信頼させるには (MODE=dev のときだけ)
       curl --cacert $CA_CRT https://localhost:8000/actuator/health
       # システムの信頼ストアに入れるには:
       #   sudo cp $CA_CRT /usr/local/share/ca-certificates/${ORG}-dev.crt && sudo update-ca-certificates

  3) k8s への注入
       kubectl apply -f $K8S_SECRET
       kubectl -n $K8S_NAMESPACE patch secret ecommerce-secrets --type merge -p \\
         '{"stringData":{"LOCAL_KEY_STORE_PASSWORD":"<上のパスワード>","LOCAL_KEY_PASSWORD":"<上のパスワード>","KAFKA_SSL_KEY_STORE_PASSWORD":"<上のパスワード>","KAFKA_SSL_TRUST_STORE_PASSWORD":"<上のパスワード>"}}'
       kubectl -n $K8S_NAMESPACE rollout restart deployment
     (パスワードは $ENV_FILE の中にあります。画面には出力していません。)

  4) 有効期限の監視
       MODE=verify ./ops/07-issue-certificates.sh     # cron に登録しておくと期限の ${WARN_DAYS} 日前に警告

NEXT
