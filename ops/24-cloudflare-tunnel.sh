#!/usr/bin/env bash
#
# Cloudflare Tunnel を作ってクラスターに接続する — インバウンドポートを 1 つも開けずに。
#
# SECRET-SCANNER-SELF-EXCLUDE — 資格情報パスの文字列がスキャナーのパターンに引っかかる。
#
# ── 何を解決するか ────────────────────────────────────────────────────
#
# OCI Ampere に載せたクラスターを外部に公開する方法は 3 つある:
#
#   ① Security List で 80/443 を開ける + 公開 IP        最も単純。そして即座にスキャンされる。
#                                                   TLS 証明書も自分で発行・更新しなければならない
#   ② OCI Load Balancer                             無料枠は 10Mbps。それでもポートは開く
#   ③ Cloudflare Tunnel                             ← これ
#
# ③ は cloudflared が**外へ**出てエッジにつながり、トラフィックがその接続に乗って入ってくる。
# インバウンドルールが不要で、TLS は Cloudflare が終端し、公開 IP が変わっても関係ない。
#
# ── 前提 ───────────────────────────────────────────────────────────────
#
#   · Cloudflare アカウントにドメインが登録されていること(ネームサーバーを Cloudflare に移した状態)。
#     無料プランで十分だ。
#   · cloudflared CLI。なければこのスクリプトがインストール方法を教える。
#   · kubectl が対象クラスターを指していること。
#
# 使い方:
#   ops/24-cloudflare-tunnel.sh --hostname shop.example.com
#   ops/24-cloudflare-tunnel.sh --hostname shop.example.com --tunnel-name ecommerce-prod
#   ops/24-cloudflare-tunnel.sh --status          # 現在の状態だけ確認
#
# ⚠️ **登録しただけでは何も動かない。** レジストラでネームサーバーを Cloudflare に替え、
#    伝播するまで待つ必要がある(数分~1 日)。それまでは tunnel login がドメインを
#    表示すらしない。何が残っているかを先に確認する:
#
#   ops/24-cloudflare-tunnel.sh --preflight --hostname shop.example.com
#
set -euo pipefail

HOSTNAME_ARG=""
TUNNEL_NAME="${TUNNEL_NAME:-ecommerce-msa}"
NAMESPACE="${NAMESPACE:-ecommerce}"
STATUS_ONLY=0
PREFLIGHT=0

log()  { printf '\n\033[1;36m▶ %s\033[0m\n' "$*"; }
info() { printf '  \033[0;32m✓\033[0m %s\n' "$*"; }
warn() { printf '  \033[0;33m!\033[0m %s\n' "$*"; }
die()  { printf '\n\033[0;31m✗ %s\033[0m\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
    case "$1" in
        --hostname)    HOSTNAME_ARG="$2"; shift 2 ;;
        --tunnel-name) TUNNEL_NAME="$2";  shift 2 ;;
        --namespace)   NAMESPACE="$2";    shift 2 ;;
        --status)      STATUS_ONLY=1;     shift ;;
        --preflight)   PREFLIGHT=1;       shift ;;
        -h|--help) sed -n '2,40p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        *) die "不明なオプション: $1" ;;
    esac
done

# ---------------------------------------------------------------- 事前点検
#
# トンネルを作る**前に**引っかかるものを見る。ここで最も時間がかかる項目はコードではなく
# **ネームサーバーの伝播**だ — レジストラでネームサーバーを Cloudflare に替えて有効になるまで
# 数分から 1 日かかる。それまでは `cloudflared tunnel login` がドメインを表示すら
# しない。だからこの点検はクラスターより先に回すほうがよい。
#
# ⚠️ 確認できるものだけを確認する。SSL/TLS モードや WebSocket のトグルはダッシュボードの設定なので
#    ここでは読めない — 読めないものを通ったとは言わず、一覧として渡すだけにする。

if [ "$PREFLIGHT" = "1" ]; then
    log "Cloudflare の事前点検"
    [ -n "$HOSTNAME_ARG" ] || die "--hostname が必要です (例: shop.example.com)"

    FAIL=0

    # ── ① cloudflared ─────────────────────────────────────────────────
    if command -v cloudflared >/dev/null 2>&1; then
        info "cloudflared: $(cloudflared --version 2>&1 | head -1)"
    else
        warn "cloudflared がありません — macOS: brew install cloudflared"
        FAIL=1
    fi

    # ── ② ログイン (cert.pem) ───────────────────────────────────────────
    # このファイルはアカウントの資格情報だ。存在するかだけを見る — 内容は決して出力しない。
    if [ -f "${HOME}/.cloudflared/cert.pem" ]; then
        info "ログイン完了 (~/.cloudflared/cert.pem)"
    else
        warn "ログインしていません — cloudflared tunnel login"
        warn "  ⚠️ ネームサーバーがまだ Cloudflare を指していないと、この一覧にドメインが出ません"
        FAIL=1
    fi

    # ── ③ ネームサーバーの委任 — これが本当に長い項目だ ───────────────────────
    #
    # 無料プランは**ゾーン全体の委任**しかできない。レジストラでネームサーバーを Cloudflare のものに
    # 替える必要がある(部分委任の CNAME 方式は Business 以上)。替えた後に伝播を待たなければならない。
    if ! command -v dig >/dev/null 2>&1; then
        warn "dig がないのでネームサーバーを確認できませんでした — 通過ではなく **未確認**です"
        warn "  macOS: 標準で同梱 / Debian: apt-get install -y dnsutils / RHEL: dnf install -y bind-utils"
    else
        # ゾーンの頂点を探す。ラベルを 1 つずつはがしながら NS レコードが出る最初の地点がゾーンだ。
        # co.kr·co.uk のような 2 段 TLD をリストで管理しなくて済む。
        ZONE="$HOSTNAME_ARG"
        while [ "${ZONE#*.}" != "$ZONE" ]; do
            [ -n "$(dig +short NS "$ZONE" 2>/dev/null)" ] && break
            ZONE="${ZONE#*.}"
        done

        NS=$(dig +short NS "$ZONE" 2>/dev/null || true)
        if [ -z "$NS" ]; then
            warn "$HOSTNAME_ARG のネームサーバーが見つかりませんでした — ドメインは登録されていますか?"
            FAIL=1
        elif printf '%s' "$NS" | grep -qi 'ns\.cloudflare\.com'; then
            info "ネームサーバーが Cloudflare を指しています (ゾーン: $ZONE)"
        else
            warn "ゾーン '$ZONE' のネームサーバーが Cloudflare ではありません:"
            printf '%s\n' "$NS" | sed 's/^/      /'
            warn "  レジストラで Cloudflare が示したネームサーバー 2 つに変えてください。"
            warn "  伝播に数分〜一日かかります。**これを一番先にやってください。**"
            warn "  (無料プランはゾーン全体の委任だけです — CNAME の部分委任は Business 以上)"
            FAIL=1
        fi

        # すでに別の場所を指すレコードがあると route dns が上書きできずに失敗する。
        EXISTING=$(dig +short "$HOSTNAME_ARG" 2>/dev/null | head -3 || true)
        if [ -n "$EXISTING" ]; then
            warn "$HOSTNAME_ARG が既に応答します:"
            printf '%s\n' "$EXISTING" | sed 's/^/      /'
            warn "  既存のレコードがあるとトンネルの CNAME を作れません。ダッシュボードで消してください"
        fi
    fi

    # ── ④ ダッシュボードで人が見るべきもの ────────────────────────────
    cat <<'EOF'

  ────────────────────────────────────────────────────────────────────────
   ダッシュボードで確認すること (ここからは読めません)

     SSL/TLS → Overview
       暗号化モードが **Off でないこと**。Off だとトンネルで入ってきてもエッジが TLS を切ります。
       Full で十分です。トンネル区間はどのみち Cloudflare が暗号化します。

     SSL/TLS → Edge Certificates
       Universal SSL が有効であること(ゾーン有効化から 15 分ほどかかります)。
       ⚠️ 無料証明書は `example.com` と `*.example.com` の **一段まで** しか覆いません。
          `a.b.example.com` を使うには有料証明書が必要です — ホスト名は一段にしてください。
       Always Use HTTPS: オン

     Network
       WebSockets: オン — chat-service が STOMP/WebSocket を使います。オフだと
       チャットだけが黙って動きません(他の機能は無事なので原因を探しにくいです)。

     Caching
       既定値のままにすること。"Cache Everything" のページルールを作ると `/api/*` の応答まで
       キャッシュされ **他人のカートが見える** 事故が起きます。

   無料プランの壁 (設定では越えられません)

     · アップロード本文 100MB — 超えるとエッジが 413 を返し **アプリケーションのログに残りません**
     · 無料証明書はサブドメイン一段

EOF

    if [ "$FAIL" = "0" ]; then
        info "事前条件を通過 — ops/24 --hostname $HOSTNAME_ARG を回せます"
        printf '  (ただし §8 のデプロイが先です。cloudflared-config ConfigMap が必要です)\n'
        exit 0
    fi
    die "上の項目を先に解決してください"
fi

command -v kubectl >/dev/null || die "kubectl が必要です"

# ⚠️ **つながるかを先に確認する。** 下の段階は照会の失敗を `2>/dev/null` で飲み込むので、
#    クラスターにつながらないと「ConfigMap がありません」のような**見当違いの診断**が出る。
#    Mac で §9 を回すときは kubeconfig と SSH トンネルが両方必要だが、シェルを開き直すと
#    export もバックグラウンドのトンネルも消える — 実際にそれで混乱した。
KCTX=$(kubectl config current-context 2>/dev/null | head -1 || true)
if ! CONN_ERR=$(kubectl cluster-info 2>&1 >/dev/null); then
    printf '%s\n' "$CONN_ERR" | head -2 | sed 's/^/      /'
    die "クラスターにつながりませんでした。

    現在のコンテキスト: ${KCTX:-(なし)}

    Mac で実行中なら両方必要です(docs/33 §8):
        export KUBECONFIG=~/.kube/oci-config
        ssh -fN <ホスト>            # 6443 のフォワーディング。シェルを閉じても生き残るには -f
        kubectl get nodes

    ⚠️ ここで止まる理由: つながらないまま進むと資格情報 Secret を **別の
       クラスターに作ってしまうことがあります。**"
fi

# ---------------------------------------------------------------- 状態確認

if [ "$STATUS_ONLY" = "1" ]; then
    log "トンネルの状態"

    # 接続確認は上(主経路)ですでに終わっている。ここでは**どのクラスターを見ているか**だけを
    # 明らかにする — 下の「ありません」が本当にないのか、見当違いのクラスターを見たのかを区別するには
    # この 1 行が必要だ。
    info "クラスター: ${KCTX:-?}"

    kubectl -n "$NAMESPACE" get deploy cloudflared 2>/dev/null \
        || warn "cloudflared のデプロイがありません"
    kubectl -n "$NAMESPACE" get secret cloudflared-credentials >/dev/null 2>&1 \
        && info "資格情報 Secret あり" || warn "資格情報 Secret なし — Pod が起動しません"
    echo
    kubectl -n "$NAMESPACE" logs -l app=cloudflared --tail=15 2>/dev/null \
        | grep -iE "registered|connection|error|failed" | tail -10 || true
    exit 0
fi

[ -n "$HOSTNAME_ARG" ] || die "--hostname が必要です (例: shop.example.com)"

if ! command -v cloudflared >/dev/null 2>&1; then
    die "cloudflared が必要です。

    macOS : brew install cloudflared
    Linux : curl -fsSL https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-\$(dpkg --print-architecture) -o /usr/local/bin/cloudflared && chmod +x /usr/local/bin/cloudflared

    インストール後ログイン:  cloudflared tunnel login"
fi

# ---------------------------------------------------------------- 1. ログイン確認

log "1/5  Cloudflare の認証確認"

# `tunnel login` が ~/.cloudflared/cert.pem を作る。これがないと何もできない。
CERT="${HOME}/.cloudflared/cert.pem"
if [ ! -f "$CERT" ]; then
    die "Cloudflare の証明書がありません: $CERT

    先にログインしてください — ブラウザが開いてドメインを選ぶことになります:
        cloudflared tunnel login"
fi
info "証明書を確認: $CERT"

# ---------------------------------------------------------------- 2. トンネル

log "2/5  トンネルの準備"

# すでにあれば再利用する。同じ名前でまた作るとコネクターが分かれてルーティングがこじれる。
if cloudflared tunnel list 2>/dev/null | awk '{print $2}' | grep -qx "$TUNNEL_NAME"; then
    TUNNEL_ID=$(cloudflared tunnel list 2>/dev/null | awk -v n="$TUNNEL_NAME" '$2==n {print $1}' | head -1)
    info "既存のトンネルを再利用: $TUNNEL_NAME ($TUNNEL_ID)"
else
    cloudflared tunnel create "$TUNNEL_NAME" >/dev/null || die "トンネル作成失敗"
    TUNNEL_ID=$(cloudflared tunnel list 2>/dev/null | awk -v n="$TUNNEL_NAME" '$2==n {print $1}' | head -1)
    [ -n "$TUNNEL_ID" ] || die "作成したトンネルの ID が見つかりませんでした"
    info "トンネル作成: $TUNNEL_NAME ($TUNNEL_ID)"
fi

CREDS="${HOME}/.cloudflared/${TUNNEL_ID}.json"
[ -f "$CREDS" ] || die "トンネルの資格情報ファイルがありません: $CREDS"

# ---------------------------------------------------------------- 3. DNS

log "3/5  DNS ルート"

# ホスト名をトンネルに向ける(CNAME <uuid>.cfargotunnel.com)。
#
# ⚠️ ここで「すでにあれば正常」として通してはいけない。**レコードがあることと、それがこのトンネルを
#    指していることは別の話だ。** ドメインを Cloudflare に移すときに既存のネームサーバーの A レコードが
#    丸ごとインポートされるが、そのレコードが残っていると:
#
#      · `route dns` は "record already exists" で**失敗**する
#      · Cloudflare はその古い IP にオリジン接続を試みる
#      · その IP はすでに死んでいるので **522** が返る
#      · ところがトンネルのコネクターは問題なくつながっていて Pod も Ready なので、クラスター側には
#        何の手がかりもない
#
#    実際のデプロイがここで詰まった(docs/33 §13)。だから失敗を飲み込まず、何が失敗したかを
#    区別して知らせ、上書きは**ユーザーが自分で決めるように**残す — 他人のレコードを
#    黙って消すスクリプトになってはいけない。
if DNS_ERR=$(cloudflared tunnel route dns "$TUNNEL_NAME" "$HOSTNAME_ARG" 2>&1 >/dev/null); then
    info "$HOSTNAME_ARG → トンネル (CNAME ${TUNNEL_ID}.cfargotunnel.com)"
else
    case "$DNS_ERR" in
        *"already exists"*|*"already configured"*|*"An A, AAAA, or CNAME record"*)
            warn "$HOSTNAME_ARG に **既に別のレコードがあり** ルートを作れませんでした。"
            warn "  そのレコードがこのトンネルを指していなければ外からは 522 が返ります。"
            warn "  Cloudflare ダッシュボード → DNS → Records で確認してください。こうなっていれば正常です:"
            warn "    CNAME  ${HOSTNAME_ARG%%.*}  →  ${TUNNEL_ID}.cfargotunnel.com  (Proxied ✅)"
            warn "  古いレコードを捨ててよければ上書きできます:"
            warn "    cloudflared tunnel route dns --overwrite-dns $TUNNEL_NAME $HOSTNAME_ARG"
            ;;
        *)
            warn "$HOSTNAME_ARG のルートを作れませんでした:"
            printf '%s\n' "$DNS_ERR" | head -3 | sed 's/^/      /'
            ;;
    esac
fi

# ---------------------------------------------------------------- 4. クラスター

log "4/5  クラスターに注入"

kubectl get namespace "$NAMESPACE" >/dev/null 2>&1 \
    || kubectl create namespace "$NAMESPACE" >/dev/null

# ⚠️ 資格情報は Secret でだけ入る。リポジトリにコミットしない。
#    --dry-run + apply で冪等に: すでにあれば更新される。
kubectl -n "$NAMESPACE" create secret generic cloudflared-credentials \
    --from-file=credentials.json="$CREDS" \
    --dry-run=client -o yaml | kubectl apply -f - >/dev/null \
    || die "Secret 作成失敗"
info "Secret cloudflared-credentials を注入 (ファイル: $(basename "$CREDS"))"

# ConfigMap のトンネル ID を実際の値に置き換える。
# マニフェストを直してコミットせず、クラスターでだけ置換する — UUID は環境ごとに違う。
if kubectl -n "$NAMESPACE" get configmap cloudflared-config >/dev/null 2>&1; then
    kubectl -n "$NAMESPACE" get configmap cloudflared-config -o yaml \
        | sed "s/REPLACE_ME_TUNNEL_ID/${TUNNEL_ID}/" \
        | kubectl apply -f - >/dev/null
    info "ConfigMap のトンネル ID を置換: $TUNNEL_ID"
    # ConfigMap が変わっても Pod は自動で再起動しない。自分で回す。
    kubectl -n "$NAMESPACE" rollout restart deploy/cloudflared >/dev/null 2>&1 || true
else
    warn "cloudflared-config ConfigMap がありません。先にデプロイしてください:"
    warn "  kubectl apply -k k8s-overlays/prod"
    warn "  その後このスクリプトをもう一度実行するとトンネル ID が置換されます"
fi

# Ingress の host を実際のドメインに合わせる。
CURRENT_HOST=$(kubectl -n "$NAMESPACE" get ingress ecommerce-frontend \
    -o jsonpath='{.spec.rules[0].host}' 2>/dev/null || echo "")
if [ -n "$CURRENT_HOST" ] && [ "$CURRENT_HOST" != "$HOSTNAME_ARG" ]; then
    fail "Ingress の host が '$CURRENT_HOST' なのにトンネルは '$HOSTNAME_ARG' で入ってきます。"
    warn "  traefik がこのリクエストに一致するルールを見つけられず **404** を返します。"
    warn "  Pod はすべて Running でトンネルもつながっているので、クラスター側に手がかりがありません。"
    warn "  host をまるごと消すことを勧めます — apex と www を一つのルールで受け、"
    warn "  ホストの検証は Cloudflare が既にしています(k8s/60-ingress.yaml の既定値):"
    warn "    kubectl -n $NAMESPACE patch ingress ecommerce-frontend --type=json \\"
    warn "      -p='[{\"op\":\"remove\",\"path\":\"/spec/rules/0/host\"}]'"
fi

# ---------------------------------------------------------------- 5. 確認

log "5/5  接続確認"

kubectl -n "$NAMESPACE" rollout status deploy/cloudflared --timeout=120s 2>/dev/null \
    && info "cloudflared の Pod 準備完了" \
    || warn "Pod が準備できていません: kubectl -n $NAMESPACE logs -l app=cloudflared"

# ⚠️ Pod が Ready なのは**エッジにつながった**という意味にすぎず、ユーザーが接続できるという意味ではない。
#    間に DNS レコードと Ingress の host があり、どちらも静かにずれうる。だから
#    名前が解決されるかではなく**実際に 1 回取得してみる。**
info "エッジ経由で実際にリクエストしてみます (伝播に最大 60 秒)"
HTTP_CODE=""
for _ in 1 2 3 4 5 6; do
    HTTP_CODE=$(curl -sS -o /dev/null -m 15 -w '%{http_code}' "https://$HOSTNAME_ARG/" 2>/dev/null || echo "000")
    case "$HTTP_CODE" in 200|301|302|304) break ;; esac
    sleep 10
done

case "$HTTP_CODE" in
    200|301|302|304)
        info "https://$HOSTNAME_ARG → HTTP $HTTP_CODE — 外から届きます" ;;
    404)
        fail "HTTP 404 — エッジ・トンネルは正常なのに traefik に一致するルールがありません。"
        warn "  ほぼ必ず Ingress の host の不一致です(上の 4/5 の警告を見てください):"
        warn "    kubectl -n $NAMESPACE get ingress ecommerce-frontend -o jsonpath='{.spec.rules[0].host}'" ;;
    502|503)
        fail "HTTP $HTTP_CODE — トンネルはオリジンに届いたがオリジンが拒否しました。"
        warn "  traefik の後ろの frontend Pod を確認してください:"
        warn "    kubectl -n $NAMESPACE get pods -l app=frontend" ;;
    522|523|524)
        fail "HTTP $HTTP_CODE — Cloudflare がオリジンに届きませんでした。"
        warn "  コネクタがつながっているのにこのコードが出るなら **DNS レコードがこのトンネルを指していません。**"
        warn "  ダッシュボード → DNS → Records で '$HOSTNAME_ARG' がこうなっている必要があります:"
        warn "    CNAME → ${TUNNEL_ID}.cfargotunnel.com  (Proxied ✅)"
        warn "  A レコードが残っていればそれが原因です(上の 3/5 を見てください)。" ;;
    530)
        fail "HTTP 530 (Argo Tunnel error) — このホスト名につながったコネクタがありません。"
        warn "  DNS はトンネルを指しているのに cloudflared がつながっていない状態です:"
        warn "    kubectl -n $NAMESPACE logs -l app=cloudflared --tail=20" ;;
    000)
        fail "リクエスト自体が失敗しました — DNS が解決できないか TLS の失敗です。"
        warn "  ネームサーバーがまだ Cloudflare に移っていないかもしれません(伝播に数時間):"
        warn "    dig +short NS ${HOSTNAME_ARG#*.}" ;;
    *)
        warn "HTTP $HTTP_CODE — 想定外です。応答を直接見てください: curl -v https://$HOSTNAME_ARG/" ;;
esac

cat <<EOF

  ────────────────────────────────────────────────────────────────────────
   確認

     curl -I https://$HOSTNAME_ARG
     kubectl -n $NAMESPACE logs -l app=cloudflared --tail=20
     ops/24-cloudflare-tunnel.sh --status

   ⚠️ 開けたままのインバウンドポートがあれば、もう閉じてください。トンネルを使う意味はそこにあります:
      OCI コンソール → Networking → VCN → Security List → 80/443 のイングレスルールを削除
      (22 番の SSH だけ残し、それも自分の IP に限るほうがよいです)

   ⚠️ 無料プランはアップロード本文が 100MB に制限されます。商品画像のアップロードがそれより大きいと
      Cloudflare が 413 を返します — これはアプリケーションのログに残りません。

EOF
