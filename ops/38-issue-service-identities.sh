#!/usr/bin/env bash
#
# 運用アクション ㊳ — サービスごとに**自分のアイデンティティ証明書**(CN=サービス名)を発行して Secret `tls-id-<サービス>` に入れる (docs/57 §16)。
#
# なぜ: 今はすべてのサービスが証明書 1 つ(CN=localhost、Secret tls-keystore)を共有している。そのためサービス間 mTLS の判定は「内部
# サービスか」までで「どのサービスか」には絞れない — しかもゲートウェイも同じ鍵をサーバー証明書として持っていて、ゲートウェイが
# 破られるとその鍵で内部呼び出しを装える。サービスごとのアイデンティティがあれば、判定フィルターがパスごとに呼べるサービスを決める
# (INTERNAL_AUTH_PATH_RULES) — ゲートウェイの共有鍵は許可主体でなくなる。
#
# 何を変えるか: サービスが**他のサービスを呼ぶときに出すクライアント証明書**だけ(JVM 既定 keystore — Feign)。サーバー証明書・Redis・Kafka は
# 共有証明書のままだ(同じ CA なので変える理由がない)。
#
# Secret の形は cert-manager の Certificate(keystores.pkcs12) が作るものと同じだ — tls.crt · tls.key · ca.crt · keystore.p12。
# そのため後で発行者を cert-manager に替えても(docs/57 §18)マニフェストはそのままだ。
#
# 使い方:
#   ./ops/38-issue-service-identities.sh                 # ないか期限が近い(RENEW_DAYS)サービスだけ発行
#   ./ops/38-issue-service-identities.sh check           # サービスごとの CN・有効期限(値は出力しない)
#   FORCE=1 ./ops/38-issue-service-identities.sh         # すべてやり直し
#   ./ops/38-issue-service-identities.sh --only "user-service order-service"
#
# 必要: ops/07 が作ったローカル CA(CA_DIR、既定 ./certs の ca.crt・ca.key)、kubectl、openssl。
# キーストアのパスワードはクラスターの ecommerce-secrets(LOCAL_KEY_STORE_PASSWORD)から読み、**環境変数でだけ** openssl に渡す —
# 引数・ログ・ファイルに残らない。秘密鍵は一時ディレクトリ(0700)で作り、Secret に入れた後に消す(リポジトリ・ディスクに残さない)。
#
# 発行後: マニフェスト(k8s/40~49)が /app/identity にマウントする — ./ops/28-deploy.sh <環境> <バージョン> で反映。
set -euo pipefail

cd "$(dirname "$0")/.."
NS="${NAMESPACE:-ecommerce}"
CA_DIR="${CA_DIR:-./certs}"
DAYS="${DAYS:-365}"
RENEW_DAYS="${RENEW_DAYS:-30}"
FORCE="${FORCE:-0}"
ORG="${ORG:-ecommerce-msa}"
# 他のサービスを呼ぶ(Feign)か今後呼びうるバックエンド + ゲートウェイ。ゲートウェイの証明書は内部 API を呼ぶためではなく
# **アイデンティティヘッダーを付けて渡す側**だという証明だ — 受ける側はそのヘッダーをこの CN で来たリクエストでだけ信じる(docs/57 §16)。
# config-server は内部 API を呼ばないが Eureka に自分を登録する — Eureka は登録をそのサービス自身の CN でだけ受ける
# (docs/57 §16「Eureka 書き込み」)。eureka-server は呼びも登録もしないが、アイデンティティが**サーバー証明書**にもなる(2026-11-20、B-121 —
# すべてのサービスが共有 tls-keystore(825 日)の代わりに自分のアイデンティティで HTTPS を開く)。
SERVICES="${SERVICES:-gateway-server user-service catalog-service cart-service order-service pay-service coupon-service chat-service notification-service delivery-service saga-projection autocomplete-service config-server eureka-server}"
# メトリクスエージェント(k8s-overlays/external/metrics-agent.yaml)がすべての Pod で確認する名前 — アイデンティティごとに入っていないとスクレイプされない。
METRICS_NAME="metrics.$NS.svc.cluster.local"

MODE="issue"
while [ $# -gt 0 ]; do
    case "$1" in
        check)  MODE="check"; shift ;;
        --only) [ $# -ge 2 ] || { echo "--only 에 서비스 이름을" >&2; exit 1; }; SERVICES="$2"; shift 2 ;;
        -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
        *) echo "모르는 인자: $1" >&2; exit 1 ;;
    esac
done

ok()   { echo "  ✅ $*"; }
info() { echo "  ℹ️  $*"; }
warn() { echo "  ⚠️  $*"; }
die()  { echo "ERROR: $*" >&2; exit 1; }

command -v kubectl >/dev/null || die "kubectl 이 필요합니다"
command -v openssl >/dev/null || die "openssl 이 필요합니다"

# この Secret の証明書は何日残っているか(なければ -1)。証明書は公開情報なので読んでよい — 鍵は読まない。
days_left() {
    local crt end
    crt=$(kubectl -n "$NS" get secret "tls-id-$1" -o jsonpath='{.data.tls\.crt}' 2>/dev/null | base64 -d 2>/dev/null) || true
    [ -n "$crt" ] || { echo -1; return; }
    end=$(printf '%s' "$crt" | openssl x509 -noout -enddate 2>/dev/null | cut -d= -f2) || { echo -1; return; }
    echo $(( ( $(date -d "$end" +%s) - $(date +%s) ) / 86400 ))
}

# サーバー証明書として使う名前がすべてあるか(メトリクスエージェントの名前) — 2026-11-20 以前に作ったアイデンティティにはない
san_ok() {
    kubectl -n "$NS" get secret "tls-id-$1" -o jsonpath='{.data.tls\.crt}' 2>/dev/null | base64 -d 2>/dev/null \
        | openssl x509 -noout -ext subjectAltName 2>/dev/null | grep -q "DNS:$METRICS_NAME"
}

cn_of() {
    kubectl -n "$NS" get secret "tls-id-$1" -o jsonpath='{.data.tls\.crt}' 2>/dev/null | base64 -d 2>/dev/null \
        | openssl x509 -noout -subject -nameopt RFC2253 2>/dev/null | sed -n 's/.*CN=\([^,]*\).*/\1/p'
}

if [ "$MODE" = "check" ]; then
    echo "▶ 서비스별 신원(Secret tls-id-<서비스>)"
    for s in $SERVICES; do
        d=$(days_left "$s")
        if [ "$d" -lt 0 ]; then
            warn "$s: 없다 — $0 --only $s"
        elif [ "$d" -lt "$RENEW_DAYS" ]; then
            warn "$s: CN=$(cn_of "$s") · ${d}일 남음 — 곧 만료. 다시 발급 후 재시작"
        elif ! san_ok "$s"; then
            warn "$s: 서버 인증서 이름($METRICS_NAME)이 없다 — $0 --only $s 로 다시 발급(지표가 끊긴다, B-121)"
        else
            ok "$s: CN=$(cn_of "$s") · ${d}일 남음"
        fi
    done
    exit 0
fi

[ -f "$CA_DIR/ca.crt" ] && [ -f "$CA_DIR/ca.key" ] \
    || die "$CA_DIR/ca.crt·ca.key 가 없습니다 — ops/07 이 만든 CA 디렉터리를 CA_DIR=… 로 주세요(서비스 인증서와 같은 CA 여야 한다)"

# クラスターが信頼する CA と同じか — 別の CA で発行すると判定フィルターが「別の CA」と読み、すべての内部呼び出しが外部になる。
# 読めなかった理由を分けて言う — 届かない · Secret なし · ca.crt キーなし(2026-11-19 実習: 一つにまとめた文言では何をすべきか分からなかった)。
kubectl get --raw /readyz >/dev/null 2>&1 \
    || die "클러스터에 닿지 못했습니다(컨텍스트: $(kubectl config current-context 2>/dev/null || echo 없음)) — KUBECONFIG 를 확인"
kubectl -n "$NS" get secret tls-keystore >/dev/null 2>&1 \
    || die "$NS/tls-keystore Secret 이 없습니다 — 서비스 인증서(ops/07 의 k8s-tls-keystore.secret.yaml)를 먼저 적용"
kubectl -n "$NS" get secret tls-keystore -o jsonpath='{.data.ca\.crt}' 2>/dev/null | grep -q . \
    || die "$NS/tls-keystore 에 ca.crt 키가 없습니다 — ops/07 을 EMIT_K8S=1 로 다시 만든 k8s-tls-keystore.secret.yaml 을 적용"
cluster_ca=$(kubectl -n "$NS" get secret tls-keystore -o jsonpath='{.data.ca\.crt}' 2>/dev/null | base64 -d 2>/dev/null \
    | openssl x509 -noout -fingerprint -sha256 2>/dev/null) || true
local_ca=$(openssl x509 -in "$CA_DIR/ca.crt" -noout -fingerprint -sha256)
[ -n "$cluster_ca" ] || die "$NS/tls-keystore 의 ca.crt 를 읽지 못했습니다"
[ "$cluster_ca" = "$local_ca" ] || die "$CA_DIR/ca.crt 가 클러스터의 CA(tls-keystore) 와 다릅니다 — 같은 CA 로 발급해야 한다"

# キーストアのパスワード — サービスがすでに使っている値(JAVA_TOOL_OPTIONS の keyStorePassword)。変数でだけ持つ。
STOREPASS=$(kubectl -n "$NS" get secret ecommerce-secrets -o jsonpath='{.data.LOCAL_KEY_STORE_PASSWORD}' | base64 -d)
[ -n "$STOREPASS" ] || die "ecommerce-secrets 의 LOCAL_KEY_STORE_PASSWORD 를 읽지 못했습니다"
export STOREPASS

WORK=$(mktemp -d)
chmod 700 "$WORK"
trap 'rm -rf "$WORK"; unset STOREPASS' EXIT

echo "▶ 서비스별 신원 발급 (${DAYS}일, 같은 CA)"
issued=""
for s in $SERVICES; do
    # cert-manager が受け持っていれば(ops/39)手を付けない — 二者が交互に上書きするとサービスが再起動し続ける。
    if kubectl -n "$NS" get certificate "id-$s" >/dev/null 2>&1; then
        info "$s: cert-manager 가 발급·갱신한다(Certificate id-$s) — 건너뜀. 지금 새로: ./ops/39-cert-manager.sh renew $s"
        continue
    fi
    if [ "$FORCE" != "1" ]; then
        d=$(days_left "$s")
        if [ "$d" -ge "$RENEW_DAYS" ] && san_ok "$s"; then
            info "$s: 이미 있다(${d}일 남음) — 건너뜀. 다시 만들려면 FORCE=1"
            continue
        fi
    fi
    dir="$WORK/$s"; mkdir -p "$dir"
    cat > "$dir/ext.cnf" <<EOF
[req]
distinguished_name = dn
prompt = no
[dn]
CN = $s
O = $ORG
[v3]
basicConstraints = critical, CA:FALSE
keyUsage = critical, digitalSignature, keyEncipherment
extendedKeyUsage = clientAuth, serverAuth
subjectAltName = DNS:$s, DNS:$s.$NS.svc.cluster.local, DNS:$METRICS_NAME
EOF
    openssl req -new -newkey rsa:2048 -nodes -keyout "$dir/tls.key" -out "$dir/tls.csr" -config "$dir/ext.cnf" 2>/dev/null
    openssl x509 -req -in "$dir/tls.csr" -CA "$CA_DIR/ca.crt" -CAkey "$CA_DIR/ca.key" -CAcreateserial \
        -out "$dir/tls.crt" -days "$DAYS" -sha256 -extfile "$dir/ext.cnf" -extensions v3 2>/dev/null
    cp "$CA_DIR/ca.crt" "$dir/ca.crt"
    # Java が読む PKCS12 — パスワードは環境変数で(引数に残さない)。エイリアスはサービス名。
    openssl pkcs12 -export -inkey "$dir/tls.key" -in "$dir/tls.crt" -certfile "$dir/ca.crt" -name "$s" \
        -passout env:STOREPASS -out "$dir/keystore.p12"
    kubectl -n "$NS" create secret generic "tls-id-$s" \
        --from-file=tls.crt="$dir/tls.crt" --from-file=tls.key="$dir/tls.key" \
        --from-file=ca.crt="$dir/ca.crt" --from-file=keystore.p12="$dir/keystore.p12" \
        --dry-run=client -o yaml | kubectl apply -f - >/dev/null
    rm -rf "$dir"
    ok "$s: tls-id-$s (CN=$s)"
    issued="$issued $s"
done

echo
if [ -z "$issued" ]; then
    echo "✅ 새로 발급한 것이 없다."
else
    echo "✅ 발급:$issued"
    echo "   반영: 매니페스트가 /app/identity 에 마운트한다 — ./ops/28-deploy.sh <환경> <버전>"
    echo "         (이미 마운트한 뒤의 재발급이면 재시작만: kubectl -n $NS rollout restart deploy/<서비스>)"
    echo "   확인: ./ops/37-check-mtls.sh --callers  — 서비스가 자기 이름(CN)으로 부르는지"
fi
