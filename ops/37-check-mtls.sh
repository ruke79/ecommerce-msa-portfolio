#!/usr/bin/env bash
#
# 運用アクション ㊲ — サービス間 mTLS が実際に判定しているかを確認する (docs/57 §16)。
#
# 何を見るか:
#   ② 対照 — 一時的に起動する curl Pod から order-service の内部 API を 2 回呼ぶ:
#        証明書なし          → enforce なら 403、observe·off なら 200
#        内部証明書で(tls-id-user-service — この API を呼べるサービスのアイデンティティ。なければ共有 tls-keystore) → 常に 200
#      「証明書を出せば通り、出さなければ通らない」が両方成り立って初めて判定が生きている。
#   ① observe 警告(先に — ②の「証明書なし」呼び出しが警告を残すので) — バックエンドのログで "[mTLS observe]" を数える。サービス同士の呼び出しが証明書を出せていないという意味だ。
#      **0 でなければ enforce に上げられない。** (0 でないのに上げるとその呼び出しが 403 で切れる。)
#   ①-2 ルール違反 — "[mTLS rule]"(許可主体でないか、そのパスを呼べないサービス)。**0 なら RULES_MODE を enforce に上げる。**
#      caller=localhost が見えれば、まだ共有証明書で呼んでいる Pod だ — アイデンティティのマウント後に再起動されていない。
#   ①-3 アイデンティティヘッダー — "[mTLS identity]"(ゲートウェイ証明書でないところから来たアイデンティティヘッダー · サービスが載せた User-Role/User-Email)。
#      **0 なら INTERNAL_AUTH_IDENTITY_MODE を enforce に上げる。** caller=(証明書なし) がゲートウェイから来ていれば、ゲートウェイが
#      まだ自分の証明書(tls-id-gateway-server)を出していないということだ — ops/38 · k8s/96 で発行後にゲートウェイを再起動。
#   ②-2 対照 — 証明書なしで User-Role: ROLE_ADMIN を付けて同じ内部 API を呼ぶ。identity enforce なら 403、そうでなければ 200。
#
# 使い方:
#   ./ops/37-check-mtls.sh            # 今のモード(ConfigMap の INTERNAL_AUTH_MODE)に合わせて期待値を決める
#   SINCE=2h ./ops/37-check-mtls.sh   # ログを何時間分見るか(既定 1h)
#   ./ops/37-check-mtls.sh --callers  # 実際に誰がどの内部パスを呼んだか([mTLS caller]) — パスルールを作り直すとき
#
# enforce に上げる(INTERNAL_AUTH_MODE · INTERNAL_AUTH_RULES_MODE どちらも同じ方法):
#   k8s/10-configmap.yaml の値を変えてコミット → ./ops/28-deploy.sh local --config-only
#   kubectl -n ecommerce rollout restart deploy/<バックエンドサービス群>   # 環境変数は再起動しないと読まれない
#   ⚠️ kubectl patch だけで変えると、次の ops/28 デプロイがマニフェストの値に静かに戻す(k8s/10-configmap.yaml のコメント)。
#   ./ops/37-check-mtls.sh
#
# 終了コード: 0 = 期待どおり、1 = 食い違い、2 = 確認不能
#
# 秘密は出力しない — 証明書・鍵は Secret を Pod にマウントして使い、応答はステータスコードだけを見る。
set -uo pipefail

NS="${NS:-ecommerce}"
CONFIGMAP="${CONFIGMAP:-ecommerce-config}"
SINCE="${SINCE:-1h}"
IMAGE="${CURL_IMAGE:-mirror.gcr.io/curlimages/curl:8.10.1}"
TARGET="https://order-service.${NS}.svc.cluster.local:8084/api/order/internal/purchase-stats?months=1&afterCustomerId=0&size=1"
BACKENDS="user-service catalog-service cart-service order-service pay-service coupon-service chat-service notification-service delivery-service saga-projection autocomplete-service"

ok()   { echo "  ✅ $1"; }
bad()  { echo "  🔴 $1"; FAIL=1; }
info() { echo "  ℹ️  $1"; }
FAIL=0

command -v kubectl >/dev/null || { echo "kubectl がありません" >&2; exit 2; }
kubectl -n "$NS" get secret tls-keystore >/dev/null 2>&1 || { echo "$NS/tls-keystore Secret がありません(ops/07)" >&2; exit 2; }
# 🐛 以前: ConfigMap がないと(アプリをまだデプロイしていないクラスター · 別のコンテキスト)モードを黙って off と読み、空の結果を出した —
#    「誰も呼んでいない」と区別できなかった。どのクラスターを見ているかを先に書き、ConfigMap がなければ確認不能(2)で止まる。
CONTEXT=$(kubectl config current-context 2>/dev/null)
echo "▶ クラスター: ${CONTEXT:-(コンテキスト不明)} · 名前空間: $NS"
if ! kubectl -n "$NS" get configmap "$CONFIGMAP" >/dev/null 2>&1; then
    echo "$NS/$CONFIGMAP ConfigMap がありません — このクラスターにはアプリがまだデプロイされていません(コンテキストが合っているか: kubectl config get-contexts)" >&2
    exit 2
fi

MODE=$(kubectl -n "$NS" get configmap "$CONFIGMAP" -o jsonpath='{.data.INTERNAL_AUTH_MODE}' 2>/dev/null)
MODE="${MODE:-off}"
RULES_MODE=$(kubectl -n "$NS" get configmap "$CONFIGMAP" -o jsonpath='{.data.INTERNAL_AUTH_RULES_MODE}' 2>/dev/null)
HAS_RULES=$(kubectl -n "$NS" get configmap "$CONFIGMAP" -o jsonpath='{.data.INTERNAL_AUTH_PATH_RULES}{.data.INTERNAL_AUTH_ALLOWED_SUBJECTS}' 2>/dev/null)
IDENTITY_MODE=$(kubectl -n "$NS" get configmap "$CONFIGMAP" -o jsonpath='{.data.INTERNAL_AUTH_IDENTITY_MODE}' 2>/dev/null)
IDENTITY_MODE="${IDENTITY_MODE:-observe}"
echo "▶ モード: $MODE${HAS_RULES:+ · 規則: ${RULES_MODE:-enforce}} · アイデンティティヘッダー: $IDENTITY_MODE"

if [ "${1:-}" = "--callers" ]; then
    echo
    echo "▶ 誰がどの内部パスを呼んだか — [mTLS caller] (Pod 起動後に初めて見た組ごとに一行)"
    if [ "$MODE" = off ]; then
        # off ならフィルターは証明書を見ずにそのまま通す — 呼び出し元の記録ができない(InternalCallerFilter)
        echo "  ℹ️  モードが off なので呼び出し元を記録しません — observe 以上でのみ [mTLS caller] が残ります"
        exit 0
    fi
    found=0 lines=0
    for s in $BACKENDS; do
        kubectl -n "$NS" get "deploy/$s" >/dev/null 2>&1 || continue
        found=$((found + 1))
        out=$(kubectl -n "$NS" logs "deploy/$s" --all-containers 2>/dev/null | grep -o "\[mTLS caller\] caller=[^ ]* path=[^ \"]*" \
            | sed "s/^\[mTLS caller\] /  $s ← /" | sort -u)
        if [ -n "$out" ]; then
            echo "$out"
            lines=$((lines + $(printf '%s\n' "$out" | wc -l)))
        fi
    done
    if [ "$found" -eq 0 ]; then
        echo "  ℹ️  $NS にバックエンド Deployment がありません"
    elif [ "$lines" -eq 0 ]; then
        echo "  ℹ️  記録なし — バックエンド ${found}個の今の Pod ログに内部呼び出しがまだありません(再起動するとログが空になる — 画面を一度回してから再度)"
    fi
    exit 0
fi

# 対照に使うアイデンティティ — この API(購入集計)を呼べるサービスは user-service だ(パスルール)。サービス別アイデンティティがなければ共有証明書。
CERT_SECRET=tls-keystore
if kubectl -n "$NS" get secret tls-id-user-service >/dev/null 2>&1; then
    CERT_SECRET=tls-id-user-service
fi

# ログを**先に**見る — 下の対照の「証明書なし」呼び出しが警告を 1 つ残すので、後で数えると自分自身を拾ってしまう。
echo
echo "▶ ① observe 警告 — 証明書なしで内部パスに来たリクエスト(直近 $SINCE)"
TOTAL=0
for s in $BACKENDS; do
    kubectl -n "$NS" get "deploy/$s" >/dev/null 2>&1 || continue
    n=$(kubectl -n "$NS" logs "deploy/$s" --since="$SINCE" --all-containers 2>/dev/null | grep -c "\[mTLS observe\]")
    if [ "${n:-0}" -gt 0 ]; then
        bad "$s: $n 件 — 例:"
        kubectl -n "$NS" logs "deploy/$s" --since="$SINCE" 2>/dev/null | grep "\[mTLS observe\]" | tail -3 | sed 's/^/        /'
        TOTAL=$((TOTAL + n))
    fi
done
[ "$TOTAL" = 0 ] && ok "ない — サービス間の呼び出しがすべて証明書を出している"

RULE_TOTAL=0
if [ -n "$HAS_RULES" ]; then
    echo
    echo "▶ ①-2 規則違反 — 許可主体でないかそのパスを呼べないサービス(直近 $SINCE)"
    for s in $BACKENDS; do
        kubectl -n "$NS" get "deploy/$s" >/dev/null 2>&1 || continue
        n=$(kubectl -n "$NS" logs "deploy/$s" --since="$SINCE" --all-containers 2>/dev/null | grep -c "\[mTLS rule\]")
        if [ "${n:-0}" -gt 0 ]; then
            bad "$s: $n 件 — 例:"
            kubectl -n "$NS" logs "deploy/$s" --since="$SINCE" 2>/dev/null | grep "\[mTLS rule\]" | tail -3 | sed 's/^/        /'
            RULE_TOTAL=$((RULE_TOTAL + n))
        fi
    done
    if [ "$RULE_TOTAL" = 0 ]; then
        ok "ない — すべての呼び出しが自分のアイデンティティで、呼べるパスだけを呼んでいる"
    else
        info "caller=localhost ならまだ共有証明書で呼んでいる Pod だ(アイデンティティのマウント後に再起動)。それ以外ならパス規則(INTERNAL_AUTH_PATH_RULES)から漏れた呼び出しだ — docs/57 §16 の表"
    fi
fi

ID_TOTAL=0
if [ "$MODE" != "off" ] && [ "$IDENTITY_MODE" != "off" ]; then
    echo
    echo "▶ ①-3 アイデンティティヘッダー — ゲートウェイ証明書以外から来たアイデンティティヘッダー(直近 $SINCE)"
    for s in $BACKENDS; do
        kubectl -n "$NS" get "deploy/$s" >/dev/null 2>&1 || continue
        n=$(kubectl -n "$NS" logs "deploy/$s" --since="$SINCE" --all-containers 2>/dev/null | grep -c "\[mTLS identity\]")
        if [ "${n:-0}" -gt 0 ]; then
            bad "$s: $n 件 — 例:"
            kubectl -n "$NS" logs "deploy/$s" --since="$SINCE" 2>/dev/null | grep "\[mTLS identity\]" | tail -3 | sed 's/^/        /'
            ID_TOTAL=$((ID_TOTAL + n))
        fi
    done
    if [ "$ID_TOTAL" = 0 ]; then
        ok "ない — アイデンティティヘッダーはすべてゲートウェイ証明書(または User-Id だけを載せたサービス)で来た"
    else
        info "caller=(証明書なし) ならゲートウェイがまだ自分の証明書を出していない(tls-id-gateway-server 発行 → ゲートウェイ再起動)。サービス名ならその Feign が User-Role/User-Email を載せている"
    fi
fi

# curl Pod — tls-keystore を /certs にマウントする。ステータスコードと curl の終了コード・エラー文言だけを出す(応答本文は捨てる)。
OVERRIDES=$(cat <<JSON
{"spec":{"containers":[{"name":"probe","image":"$IMAGE","command":["sh","-c",
 "ls /certs/ca.crt /certs/tls.crt /certs/tls.key >/dev/null 2>&1 || echo MISSING=\$(for f in ca.crt tls.crt tls.key; do [ -r /certs/\$f ] || printf '%s ' \$f; done); i=0; while :; do N=\$(curl -s -m 10 -o /dev/null -w '%{http_code} %{exitcode} %{errormsg}' -H 'X-Mtls-Probe: ops-37' --cacert /certs/ca.crt '$TARGET'); case \"\$N\" in '000 7 '*) i=\$((i+1)); [ \$i -ge 8 ] && break; sleep 2;; *) break;; esac; done; echo TRIES=\$i; echo NOCERT=\$N; echo FORGED=\$(curl -s -m 10 -o /dev/null -w '%{http_code} %{exitcode} %{errormsg}' -H 'X-Mtls-Probe: ops-37' -H 'User-Id: 1' -H 'User-Role: ROLE_ADMIN' --cacert /certs/ca.crt '$TARGET'); echo WITHCERT=\$(curl -s -m 10 -o /dev/null -w '%{http_code} %{exitcode} %{errormsg}' --cacert /certs/ca.crt --cert /certs/tls.crt --key /certs/tls.key '$TARGET')"],
 "volumeMounts":[{"name":"certs","mountPath":"/certs","readOnly":true}]}],
 "volumes":[{"name":"certs","secret":{"secretName":"$CERT_SECRET"}}],"restartPolicy":"Never"}}
JSON
)
echo
echo "▶ ② 対照 — 証明書なし / 内部証明書($CERT_SECRET)で order-service 内部 API"
# モードを変えて再起動した直後なら旧 Pod(旧モード)がまだ応答する — ロールアウトが終わるまで待ってから叩く。
# 🐛 enforce に上げてすぐ回すと旧 observe Pod が 200 を返し、「判定が有効になっていない」と読めてしまった。
if ! kubectl -n "$NS" rollout status deploy/order-service --timeout=5s >/dev/null 2>&1; then
    info "order-service ロールアウト中 — 終わるまで待つ(最大 5分)"
    kubectl -n "$NS" rollout status deploy/order-service --timeout=300s >/dev/null 2>&1 \
        || { echo "  確認不可 — order-service のロールアウトが終わらなかった" >&2; exit 2; }
fi
# 起動中の Pod がどのモードで起動したか(起動ログ 1 行) — ConfigMap と違えば再起動していないということだ。
POD_MODE=$(kubectl -n "$NS" logs deploy/order-service 2>/dev/null | grep -o "서비스 간 mTLS 판정: mode=[A-Z]*" | tail -1 | sed 's/.*mode=//')
info "order-service Pod の起動モード: ${POD_MODE:-不明(ログにない — off かログが切れた)}"

# Service に準備済みの Pod があるか — なければ Service への接続はすぐに拒否される(curl 7, "000")。ゲートウェイは Eureka で Pod IP
# に直接行くので画面は動くことがある — だから「画面は動くのにここだけ 000」が起きる。サービス同士の Feign(FEIGN_ORDER_URL)は Service
# を通るので一緒に切れる。
READY_IPS=$(kubectl -n "$NS" get endpoints order-service -o jsonpath='{.subsets[*].addresses[*].ip}' 2>/dev/null)
NOT_READY_IPS=$(kubectl -n "$NS" get endpoints order-service -o jsonpath='{.subsets[*].notReadyAddresses[*].ip}' 2>/dev/null)
if [ -z "$READY_IPS" ]; then
    bad "order-service Service に準備済みの Pod がない(準備できていない Pod: ${NOT_READY_IPS:-なし}) — readiness が失敗している"
    echo "     確認: kubectl -n $NS get pods -l app=order-service"
    echo "           kubectl -n $NS describe pods -l app=order-service | grep -A3 -E 'Readiness|Warning'"
    echo "           kubectl -n $NS logs deploy/order-service --since=15m | grep -E 'WARN|ERROR' | tail -30"
    echo
    echo "🔴 判定を見られない — order-service が準備できてから再度。"
    exit 1
fi
OUT=$(kubectl -n "$NS" run "mtls-probe-$RANDOM" --image="$IMAGE" --restart=Never --rm -i --quiet \
      --overrides="$OVERRIDES" 2>/dev/null)
# 行の形: "<HTTP コード> <curl 終了コード> <curl エラー文言>"。000 なら HTTP まで届かなかったということだ — 終了コードが理由だ。
#
# 🐛 以前は HTTP コードだけを出していて、接続・TLS で失敗すると "000" しか見えなかった。名前が引けなかったのか(6)、塞がれたのか(7・28)、サーバー証明書を
#    信頼できなかったのか(60 — SAN·CA)、CA ファイルが Secret にないのか(77)を見分けられなかった。
NOCERT_LINE=$(printf '%s\n' "$OUT" | sed -n 's/^NOCERT=//p')
WITHCERT_LINE=$(printf '%s\n' "$OUT" | sed -n 's/^WITHCERT=//p')
FORGED_LINE=$(printf '%s\n' "$OUT" | sed -n 's/^FORGED=//p')
MISSING=$(printf '%s\n' "$OUT" | sed -n 's/^MISSING=//p')
if [ -z "$NOCERT_LINE" ] || [ -z "$WITHCERT_LINE" ]; then
    echo "  確認不可 — Pod の出力がありません(イメージ取得失敗·order-service 未起動)" >&2
    exit 2
fi
NOCERT=${NOCERT_LINE%% *}
WITHCERT=${WITHCERT_LINE%% *}
FORGED=${FORGED_LINE%% *}

why() {   # curl の終了コード → 人の言葉
    case "$1" in
        6)  echo "サービス名が見つからなかった(DNS) — order-service Service が $NS にあるか" ;;
        7)  if [ "${NETPOLS:-0}" -gt 0 ]; then
                echo "接続が拒否された(16秒間ずっと) — $NS に NetworkPolicy が ${NETPOLS}個ある。ポリシーがこの Pod をふさいでいる: kubectl -n $NS get networkpolicy · ./ops/35-network-policy.sh check"
            else
                echo "接続が拒否された — Service に準備済みの Pod がなかったか(再起動·readiness 失敗) 8084 で待ち受けていない"
            fi ;;
        28) echo "タイムアウト — NetworkPolicy がふさいだか Pod が応答しない" ;;
        35) echo "TLS ハンドシェイク失敗 — サーバーが TLS ではないかプロトコルが合わない" ;;
        56) echo "接続が切れた — サーバーがクライアント証明書を要求しているのに(need) 出さなかったかもしれない" ;;
        58) echo "クライアント証明書·鍵を読めなかった — tls-keystore の tls.crt·tls.key" ;;
        60) echo "サーバー証明書を信頼できなかった — SAN に order-service.$NS.svc.cluster.local がないか ca.crt が別の CA だ(ops/07 で再発行)" ;;
        77) echo "CA ファイルを読めなかった — tls-keystore Secret に ca.crt キーがない" ;;
        0)  echo "" ;;
        *)  echo "curl 終了コード $1" ;;
    esac
}
detail() {   # "<コード> <終了> <文言>" から終了コード・文言
    local rest=${1#* }; local code=${rest%% *}; local msg=${rest#* }
    [ "$msg" = "$rest" ] && msg=""
    printf '%s' "$(why "$code")${msg:+ ($msg)}"
}

TRIES=$(printf '%s\n' "$OUT" | sed -n 's/^TRIES=//p')
NETPOLS=$(kubectl -n "$NS" get networkpolicy -o name 2>/dev/null | wc -l | tr -d ' ')
[ "${TRIES:-0}" -gt 0 ] && info "最初の ${TRIES} 回は接続が拒否されて 2秒ずつ待った(NetworkPolicy ${NETPOLS}個 — 新しい Pod がポリシーに反映されるまでの隙間)"
[ -n "$MISSING" ] && bad "tls-keystore Secret にないキー: $MISSING— 対照呼び出しが証明書を使えない(ops/07 の k8s Secret で再適用)"
info "証明書なし: $NOCERT · 内部証明書で: $WITHCERT"
if [ "$NOCERT" = "000" ] && [ "$WITHCERT" = "000" ]; then
    echo
    echo "  ⚠️  両方 000 なら判定(証明書)まで届いていない — 下の理由が先だ。mTLS 判定そのものの問題と読まないこと。"
fi

if [ "$WITHCERT" = "200" ]; then
    ok "内部証明書で呼ぶと通過(200)"
elif [ "$WITHCERT" = "000" ]; then
    bad "内部証明書で接続すらできない(000) — $(detail "$WITHCERT_LINE")"
else
    bad "内部証明書で呼んでも $WITHCERT — 判定が証明書を認識できない(LOCAL_CACERT_PATH·ca.crt 確認)"
fi
case "$MODE" in
    enforce)
        [ "$NOCERT" = "403" ] && ok "証明書なしで呼ぶと拒否(403) — ヘッダーがないだけでは内部ではない" \
                               || bad "enforce なのに証明書なしで $NOCERT — Pod の起動モード: ${POD_MODE:-不明}。ENFORCE でなければ再起動されていない" ;;
    observe|off)
        [ "$NOCERT" = "200" ] && info "証明書なしでも通過(200) — $MODE はふさがない(期待どおり)" \
                               || bad "$MODE なのに証明書なしで $NOCERT${NOCERT_LINE:+ — $(detail "$NOCERT_LINE")}" ;;
esac
# ②-2 — 証明書なしで管理者ヘッダー。以前はヘッダーさえあれば信じていたので常に 200 だった(docs/57 §16)。
if [ -n "$FORGED" ] && [ "$MODE" != "off" ]; then
    info "証明書なしで User-Role: ROLE_ADMIN を付けると: $FORGED"
    if [ "$IDENTITY_MODE" = "enforce" ]; then
        [ "$FORGED" = "403" ] && ok "ゲートウェイを経由しないアイデンティティヘッダーは捨てる(403)" \
                               || bad "identity enforce なのに $FORGED — Pod が再起動されていないか(起動ログの identity-mode) 判定がヘッダーを信じている"
    else
        info "identity-mode=$IDENTITY_MODE はまだヘッダーを信じる(期待どおり) — ①-3 が 0 なら enforce に上げる"
    fi
fi


echo
if [ "$FAIL" = 0 ]; then
    [ "$MODE" = "observe" ] && echo "✅ enforce に上げてよい(上のコマンド)。警告はトラフィックがあって初めて出るので、主要な流れ(注文·決済·配送)が一度回った後に見るのがよい。"
    [ "$MODE" = "enforce" ] && echo "✅ サービス間 mTLS が判定している。"
    if [ -n "$HAS_RULES" ] && [ "${RULES_MODE:-enforce}" = "observe" ] && [ "$RULE_TOTAL" = 0 ]; then
        echo "✅ 規則違反もない(直近 $SINCE) — 規則を enforce に上げてよい。まれな流れ(クーポン見積もり · 配送 · レビューの星)まで回った後に、"
        echo "   より長い窓でもう一度見てから上げる:  SINCE=24h ./ops/37-check-mtls.sh"
        echo "     k8s/10-configmap.yaml の INTERNAL_AUTH_RULES_MODE: \"enforce\" に変えてコミット →"
        echo "     ./ops/28-deploy.sh local --config-only  → バックエンド rollout restart(環境変数は再起動しないと読まない)"
        echo "   ⚠️ kubectl patch だけで変えると次の ops/28 デプロイがマニフェストの値に黙って戻す。"
    fi
    if [ "$MODE" != "off" ] && [ "$IDENTITY_MODE" = "observe" ] && [ "$ID_TOTAL" = 0 ]; then
        echo "✅ ゲートウェイ以外から来たアイデンティティヘッダーがない(直近 $SINCE) — ログイン · 注文 · 管理者画面が一度ずつ回った後より長い窓で"
        echo "   もう一度見て(SINCE=24h) INTERNAL_AUTH_IDENTITY_MODE: \"enforce\" に上げる — 同じ手順(--config-only + バックエンド再起動)。"
    fi
    [ "$MODE" = "off" ] && echo "ℹ️  mTLS 判定がオフだ — INTERNAL_AUTH_MODE=observe で始める。"
    exit 0
fi
echo "🔴 ずれているものがある — 上を見て直してから再度。"
exit 1
