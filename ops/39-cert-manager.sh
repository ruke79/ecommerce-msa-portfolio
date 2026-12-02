#!/usr/bin/env bash
#
# 運用アクション ㊴ — サービスごとの身元証明書の発行・更新を cert-manager に任せる (docs/57 §18)。
#
# なぜ: ops/38 で作った身元は1年もので、更新は人が再実行して再起動しなければならない — 忘れると期限切れの日にサービス間呼び出しが
# すべて切れる(enforce)。cert-manager が90日ものを期限30日前に新しく発行し、Reloader がそのサービスだけをローリング再起動する。
# Secret の名前・キーは ops/38 と同じ(tls-id-<サービス>) — マニフェストはそのまま、発行者だけが変わる。
#
# 使い方:
#   ./ops/39-cert-manager.sh              # 全部 — install → ca → apply → check (各段階はすでに済んでいれば飛ばす)
#   ./ops/39-cert-manager.sh install      # cert-manager・Reloader のインストール(固定バージョン)
#   ./ops/39-cert-manager.sh ca           # ops/07 の CA を ClusterIssuer として登録(cert-manager ネームスペースにのみ)
#   ./ops/39-cert-manager.sh apply        # k8s/96 — Certificate 13個
#   ./ops/39-cert-manager.sh check        # Certificate の Ready・期限・次の更新
#   ./ops/39-cert-manager.sh renew <サービス>  # 今すぐ新しく発行(練習・事故対応) — Reloader がそのサービスを再起動する
#
# 秘密は出力しない — CA キーはファイルから kubectl で直接入れ(引数・ログなし)、確認はフィンガープリントだけを比較する。
set -euo pipefail

cd "$(dirname "$0")/.."
NS="${NAMESPACE:-ecommerce}"
CM_NS="cert-manager"
CA_DIR="${CA_DIR:-./certs}"
CERT_MANAGER_VERSION="${CERT_MANAGER_VERSION:-v1.16.2}"
CERT_MANAGER_URL="${CERT_MANAGER_URL:-https://github.com/cert-manager/cert-manager/releases/download/${CERT_MANAGER_VERSION}/cert-manager.yaml}"
RELOADER_VERSION="${RELOADER_VERSION:-v1.1.0}"
RELOADER_URL="${RELOADER_URL:-https://raw.githubusercontent.com/stakater/Reloader/${RELOADER_VERSION}/deployments/kubernetes/reloader.yaml}"
MANIFEST="k8s/96-service-identities.yaml"
SERVICES="gateway-server user-service catalog-service cart-service order-service pay-service coupon-service chat-service notification-service delivery-service saga-projection autocomplete-service config-server eureka-server"

ok()   { echo "  ✅ $*"; }
info() { echo "  ℹ️  $*"; }
warn() { echo "  ⚠️  $*"; }
die()  { echo "ERROR: $*" >&2; exit 1; }
step() { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }

command -v kubectl >/dev/null || die "kubectl が必要です"

install() {
    step "cert-manager ${CERT_MANAGER_VERSION}"
    if kubectl get crd certificates.cert-manager.io >/dev/null 2>&1 \
            && kubectl -n "$CM_NS" rollout status deploy/cert-manager-webhook --timeout=5s >/dev/null 2>&1; then
        ok "すでにある — スキップ"
    else
        kubectl apply -f "$CERT_MANAGER_URL" >/dev/null || die "cert-manager インストール失敗 — $CERT_MANAGER_URL に届くか"
        for d in cert-manager cert-manager-cainjector cert-manager-webhook; do
            kubectl -n "$CM_NS" rollout status "deploy/$d" --timeout=300s >/dev/null || die "$d が起動しなかった"
        done
        ok "インストール — cert-manager·cainjector·webhook 準備完了"
    fi

    step "Reloader ${RELOADER_VERSION} — Secret が変わるとその Deployment をローリング再起動"
    if kubectl get deploy -A -l app=reloader-reloader -o name 2>/dev/null | grep -q .; then
        ok "すでにある — スキップ"
    else
        kubectl apply -f "$RELOADER_URL" >/dev/null || die "Reloader インストール失敗 — $RELOADER_URL に届くか"
        kubectl rollout status deploy/reloader-reloader -n default --timeout=300s >/dev/null 2>&1 \
            || kubectl get deploy -A -l app=reloader-reloader -o name | grep -q . || die "Reloader が起動しなかった"
        ok "インストール"
    fi
}

ca() {
    step "CA を ClusterIssuer に — Secret $CM_NS/internal-ca"
    command -v openssl >/dev/null || die "openssl が必要です"
    [ -f "$CA_DIR/ca.crt" ] && [ -f "$CA_DIR/ca.key" ] || die "$CA_DIR/ca.crt·ca.key がありません — ops/07 の CA ディレクトリを CA_DIR=… で"
    local cluster local_fp
    cluster=$(kubectl -n "$NS" get secret tls-keystore -o jsonpath='{.data.ca\.crt}' 2>/dev/null | base64 -d 2>/dev/null \
        | openssl x509 -noout -fingerprint -sha256 2>/dev/null) || true
    local_fp=$(openssl x509 -in "$CA_DIR/ca.crt" -noout -fingerprint -sha256)
    [ "$cluster" = "$local_fp" ] || die "$CA_DIR/ca.crt がクラスターの信頼する CA(tls-keystore) と違う — 同じ CA でなければならない"
    kubectl -n "$CM_NS" create secret tls internal-ca --cert="$CA_DIR/ca.crt" --key="$CA_DIR/ca.key" \
        --dry-run=client -o yaml | kubectl apply -f - >/dev/null
    local fp="${local_fp#*=}"
    ok "internal-ca — クラスターの信頼する CA とフィンガープリント一致(${fp:0:11}…)"
}

apply_manifest() {
    step "Certificate — $MANIFEST"
    kubectl get secret -n "$CM_NS" internal-ca >/dev/null 2>&1 || die "$CM_NS/internal-ca がない — 先に: $0 ca"
    kubectl get secret -n "$NS" ecommerce-secrets >/dev/null 2>&1 || die "$NS/ecommerce-secrets がない(keystore パスワード)"
    kubectl apply -f "$MANIFEST" >/dev/null || die "適用失敗"
    kubectl wait --for=condition=Ready clusterissuer/internal-ca --timeout=60s >/dev/null || die "ClusterIssuer が Ready ではない"
    local s
    for s in $SERVICES; do
        kubectl -n "$NS" wait --for=condition=Ready "certificate/id-$s" --timeout=120s >/dev/null \
            || die "id-$s が Ready ではない — kubectl -n $NS describe certificate id-$s"
    done
    ok "Certificate ${SERVICES// /·} Ready"
    info "ops/38 が作った Secret は cert-manager が新しく発行して上書きする — Reloader がサービスを一度ずつローリング再起動する"
}

check() {
    step "サービスごとのアイデンティティ — cert-manager"
    local s ready after renew bad=0
    for s in $SERVICES; do
        ready=$(kubectl -n "$NS" get certificate "id-$s" -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null)
        after=$(kubectl -n "$NS" get certificate "id-$s" -o jsonpath='{.status.notAfter}' 2>/dev/null)
        renew=$(kubectl -n "$NS" get certificate "id-$s" -o jsonpath='{.status.renewalTime}' 2>/dev/null)
        if [ "$ready" = "True" ]; then
            ok "$s: 期限 ${after:-?} · 次の更新 ${renew:-?}"
        else
            warn "$s: Ready=${ready:-なし} — kubectl -n $NS describe certificate id-$s"; bad=1
        fi
    done
    if kubectl get deploy -A -l app=reloader-reloader -o name 2>/dev/null | grep -q .; then
        ok "Reloader が起動している — 更新されるとそのサービスだけローリング再起動"
    else
        warn "Reloader がない — 更新されても Pod は古い証明書を握っている(期限切れの日に切れる)。 $0 install"; bad=1
    fi
    return $bad
}

renew() {
    local s="${1:-}"
    [ -n "$s" ] || die "renew にサービス名を"
    command -v cmctl >/dev/null && { cmctl renew -n "$NS" "id-$s"; return; }
    # cmctl がなければ — Secret を消すと cert-manager がすぐに再発行する(キーも新しく)。動いているPodはマウントされた古いファイルを使い続け、
    # 新しい Secret ができると Reloader が再起動する。その数秒の間に新しく起動するPodは待つ(ContainerCreating)。
    kubectl -n "$NS" delete secret "tls-id-$s" >/dev/null
    kubectl -n "$NS" wait --for=condition=Ready "certificate/id-$s" --timeout=120s >/dev/null || die "再発行されなかった"
    ok "$s: 新しく発行 — Reloader が再起動する(kubectl -n $NS rollout status deploy/$s)"
}

case "${1:-all}" in
    install) install ;;
    ca)      ca ;;
    apply)   apply_manifest ;;
    check)   check ;;
    renew)   renew "${2:-}" ;;
    all)     install; ca; apply_manifest; check
             echo
             echo "✅ 完了。サービスが新しい証明書で一度ずつ再起動される — すべて起動した後に ./ops/37-check-mtls.sh" ;;
    -h|--help) sed -n '2,20p' "$0" ;;
    *) die "不明なコマンド: $1 (install·ca·apply·check·renew·all)" ;;
esac
