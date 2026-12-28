#!/usr/bin/env bash
# 運用アクション ⑥ — ステージングのスモークテスト (docs/14 の「次の段階」を実行可能な形で)
#
# このセッションの起動テストで明らかになったように、サービスは「コンパイルできるが起動しない」状態になり得る。
# 配備直後にこのスクリプトで**起動したか · 互いに見えるか · 中核経路が回るか**を3分以内に確認する。
#
# 使い方:
#   GATEWAY=https://localhost:8000 ./ops/06-smoke-test.sh
#   GATEWAY=https://shop.example.com ./ops/06-smoke-test.sh   # トンネル/Ingress 経由
#   INSECURE=1                 # 自己署名 TLS (-k)
#   SKIP_SAGA=1                # サガ E2E を省略(読み取り専用の点検のみ)
#   SKIP_DIRECT=0|1            # 個別サービスのポートを直接点検。既定は $GATEWAY を見て自動判断
#   GATEWAY_HEALTH=https://localhost:19180/actuator/health   # ゲートウェイの管理ポート(k8s — B-119)。空なら $GATEWAY/actuator/health
#                              (管理ポートはノード · port-forward からのみ届くプライベート区間なので自己署名証明書を検証しない)
#   EUREKA=https://localhost:8761  KAFKA_BOOTSTRAP=localhost:29092
#   PROM=http://localhost:9090
#
# 終了コード: 0=すべて通過、1=失敗あり (CI/配備パイプラインのゲートとして使える)
set -uo pipefail

GATEWAY="${GATEWAY:-https://localhost:8000}"
EUREKA="${EUREKA:-}"
PROM="${PROM:-}"
KAFKA_BOOTSTRAP="${KAFKA_BOOTSTRAP:-}"

CURL=(curl -sS --max-time 10 -H 'X-Synthetic: ops')   # 指標で客と分ける(docs/118)
[ "${INSECURE:-0}" = "1" ] && CURL+=(-k)

pass=0; fail=0; skip=0
ok()   { echo "  ✅ $1"; pass=$((pass+1)); }
bad()  { echo "  ❌ $1"; fail=$((fail+1)); }
skipm(){ echo "  ⏭  $1"; skip=$((skip+1)); }

# サービス名:ポート — 直接アクセスできる環境で個別のヘルスを確認する。
SERVICES="user-service:8080 catalog-service:8081 cart-service:8082 order-service:8084 chat-service:8086 pay-service:8087 coupon-service:8183"

# $GATEWAY がリモートなら localhost:<ポート> の直接点検は意味がない — 個別サービスのポートは
# クラスタの外に出ない。実配備でこれを切らなかったため**偽の失敗が7個**出て、
# 本当の問題(§2)がその間に埋もれた。だから明示的に切らなくても自分で判断する。
if [ -z "${SKIP_DIRECT:-}" ]; then
    case "$GATEWAY" in
        *//localhost*|*//127.0.0.1*|*//[*) SKIP_DIRECT=0 ;;
        *) SKIP_DIRECT=1
           echo "  ℹ️  \$GATEWAY がリモート($GATEWAY)なので、個別ポートの直接点検を省略します。"
           echo "      ローカル実行なら SKIP_DIRECT=0 で強制できます。" ;;
    esac
fi

echo "════ 1. サービスの起動状況 (actuator readiness) ════"
if [ "${SKIP_DIRECT:-0}" = "1" ]; then
    # k8s 配備では個別ポートがクラスタの外に公開されない。同じ検証(個別 readiness)を
    # kubelet の readinessProbe + rollout status がすでに行ったので、ここでは省略する(ops/13)。
    skipm "SKIP_DIRECT=1 — 個別サービスの直接点検を省略 (k8s プローブが代わりに実施)"
else
echo "   起動失敗はこのプロジェクトで実際に起きたことのある故障モードだ (docs/14)。"
for s in $SERVICES; do
    name="${s%%:*}"; port="${s##*:}"
    for scheme in https http; do
        code=$("${CURL[@]}" -o /dev/null -w "%{http_code}" "$scheme://localhost:$port/actuator/health/readiness" 2>/dev/null)
        if [ "$code" = "200" ]; then
            ok "$name readiness UP ($scheme)"
            # readiness グループは既定で readinessState しか見ない — 依存先(DB/Mongo/Redis)が
            # 落ちても UP を返す。実際に chat-service は MongoDB が止まった状態でも
            # readiness=UP / health=DOWN だった(docs/14 B-19)。だから総合の health も合わせて見る。
            hstatus=$("${CURL[@]}" "$scheme://localhost:$port/actuator/health" 2>/dev/null)
            case "$hstatus" in
                *'"status":"UP"'*) ;;
                "") bad "$name health 無応答/タイムアウト — ヘルスインジケータが落ちた依存先に引っかかっている可能性がある(docs/14 B-19)" ;;
                *)  bad "$name は readiness=UP だが総合 health が UP ではない → 依存先の点検が必要: $hstatus" ;;
            esac
            break
        fi
        [ "$scheme" = "http" ] && bad "$name readiness 応答なし/異常 (最後のコード: $code)"
    done
done
fi

echo "════ 2. ゲートウェイ ════"
# ⚠️ ステータスコードだけを見てはいけない。$GATEWAY が Cloudflare Tunnel のような**共有ホスト名**なら
#    ゲートウェイにルーティングされないパスはフロントエンドへ流れ、SPA はどんなパスにも
#    index.html を 200 で返す。だから `/actuator/health` が 200 でもゲートウェイは
#    見向きもしていないかもしれない — 実配備でこのスクリプトがまさにそうして通過した。
#    本文を見て**誰が答えたか**からまず見分ける。
is_html() { case "$1" in *'<!DOCTYPE html'*|*'<!doctype html'*|*'<html'*) return 0 ;; *) return 1 ;; esac; }

# Cloudflare はオリジンに届かないと HTML ではなく `error code: 502` のような**平文**を
# 返す。すると上の is_html に引っかからず「ゲートウェイが UP ではない」と報告されるが、
# 実はゲートウェイを見ることすらできていない。原因がまったく別の場所(トンネルの ingress 規則、
# オリジンの Pod)にあるので区別して知らせる。
is_edge_error() { case "$1" in 'error code: '*) return 0 ;; *) return 1 ;; esac; }

if [ -n "${GATEWAY_HEALTH:-}" ]; then
    body=$("${CURL[@]}" -k "$GATEWAY_HEALTH" 2>/dev/null)
else
    body=$("${CURL[@]}" "$GATEWAY/actuator/health" 2>/dev/null)
fi
if case "$body" in *'"status":"UP"'*) true ;; *) false ;; esac; then
    ok "gateway health UP"
elif is_edge_error "$body"; then
    bad "エッジがオリジンに届かなかった ($body) — ゲートウェイではなくトンネル・Ingress を見よ"
    echo "      この経路がどのオリジンへ行くかからまず確認する:"
    echo "        kubectl -n ecommerce get cm cloudflared -o yaml   # ingress ルール"
    echo "        kubectl -n ecommerce get pods -l app=frontend"
elif is_html "$body"; then
    skipm "gateway /actuator/health がゲートウェイではなく**フロントエンド**へ行った — ルーティングされない経路だ"
    echo "      トンネル・Ingress 構成では正常だ。actuator はわざと公開していない。"
    echo "      ゲートウェイのヘルスはクラスタ内で確認する:"
    echo "        kubectl -n ecommerce exec deploy/gateway-server -- \\"
    echo "          curl -sk https://localhost:9180/actuator/health   # 管理ポート(B-119) — 旧バージョンは 8000"
elif [ -z "$body" ]; then
    bad "gateway health 無応答 — $GATEWAY に届かない"
else
    bad "gateway health が UP ではない: $(printf '%.200s' "$body")"
fi

# フォールバックはサーキットブレーカーが開いたときにユーザーへ返す経路 — 生きていなければならない。
# Resilience4j が `forward:/fallback` で**ゲートウェイ内部で**転送するので、外部から
# 届かなくても機能は正常だ。直接叩けるときだけ検証する。
fb=$("${CURL[@]}" -o /dev/null -w "%{http_code}" "$GATEWAY/fallback" 2>/dev/null)
fb_body=$("${CURL[@]}" "$GATEWAY/fallback" 2>/dev/null)
if [ "$fb" = "503" ]; then
    ok "fallback 503 (サーキットブレーカーのフォールバック経路は正常)"
elif is_edge_error "$fb_body"; then
    skipm "/fallback がエッジで遮断された ($fb_body) — 外部に公開されない経路だ(内部 forward なので正常)"
elif is_html "$fb_body"; then
    skipm "/fallback がフロントエンドへ行った — 外部に公開されない経路だ(内部 forward なので正常)"
else
    bad "fallback 応答 $fb (503 を期待)"
fi

echo "════ 3. レートリミッターの実動作 (429 発生確認) ════"
# ⚠️ この検査は**バケットを空にしたまま終わる。** 7番が同じ URL を使うのでその影響をそのまま
#    受ける — 7番にリトライがある理由がこれだ。ここの URL を変えたり発数を増やしたり
#    するときは7番のコメントも合わせて読むこと。
# ⚠️ 必ず**同時に**撃たなければならない。トークンバケットが burst 40 + 毎秒20補充なので、逐次の curl は
# (TLS ハンドシェイク込みでリクエストあたり数十 ms) 補充速度に勝てず 429 が一度も出ない —
# ステージングのリハーサルで逐次70発がすべて通ってしまうのを実測した。
# 🐛 2026-10-24 本番配備: 起動したばかりのゲートウェイで最初の70発がすべて通過し、自動復帰した。Redis コマンドのタイムアウト(500ms)を超えた流入
#    制限コマンドは通過(fail-open)だが、最初のコマンド群が接続 · スクリプト読み込みを負担した(ゲートウェイは今は readiness 前に温める —
#    RateLimiterWarmup)。それでも全サービスが一斉に起動した単一ノードは遅い — 429 がなければ3秒休んで**一度だけ**撃ち直す。
#    制限が抜けたゲートウェイは何度撃っても 429 がないので、このリトライがその欠陥を隠すことはない。結果ごとにコード別の数を残す。
# 外部アドレスではこのパスをエッジ(Cloudflare)が 30 秒キャッシュする — ゲートウェイに届かず 429 が出ない(2026-12-27 本番)。probe クエリは
# catalog が no-store で答え(EdgeCacheHeaders)、キャッシュキーも違うので必ずゲートウェイまで届く。
rl_burst() {
    local out i; out=$(mktemp)
    for i in $(seq 1 70); do
        "${CURL[@]}" -o /dev/null -w "%{http_code}\n" "$GATEWAY/catalog-service/api/category/categories?probe=smoke-$$-$RANDOM-$i" 2>/dev/null >> "$out" &
    done
    wait
    cat "$out"; rm -f "$out"
}
rl_summary() { sort | uniq -c | awk '{printf "%s×%s ", $2, $1}'; }
codes=$(rl_burst)
n429=$(echo "$codes" | grep -c '^429$')
if [ "$n429" -eq 0 ]; then
    echo "  … 最初の 70 発で 429 なし ($(echo "$codes" | rl_summary)) — 3 秒後にもう一度"
    sleep 3
    codes=$(rl_burst)
    n429=$(echo "$codes" | grep -c '^429$')
fi
if [ "$n429" -gt 0 ]; then ok "レートリミッター動作 (70 回中 429 が ${n429} 回 — $(echo "$codes" | rl_summary))"
else bad "429 未発生 ($(echo "$codes" | rl_summary)) — Redis 未接続か RequestRateLimiter 未配線の可能性"; fi

echo "════ 4. サービスディスカバリ ════"
if [ -n "$EUREKA" ]; then
    n=$("${CURL[@]}" -H "Accept: application/json" "$EUREKA/eureka/apps" 2>/dev/null | grep -o '"name"' | wc -l)
    [ "$n" -ge 3 ] && ok "eureka 登録インスタンス ${n} 個" || bad "eureka 登録が ${n} 個だけ"
else skipm "EUREKA 未指定 — ディスカバリ点検を省略"; fi

echo "════ 5. オブザーバビリティ ════"
if [ -n "$PROM" ]; then
    down=$("${CURL[@]}" "$PROM/api/v1/targets" 2>/dev/null | grep -o '"health":"down"' | wc -l)
    [ "$down" = "0" ] && ok "Prometheus スクレイプターゲットすべて up" || bad "down 状態のターゲット ${down} 個"
else skipm "PROM 未指定 — オブザーバビリティ点検を省略"; fi

echo "════ 6. Kafka トピック — DLT の存在 + 状態トピックのコンパクション ════"
if [ -n "$KAFKA_BOOTSTRAP" ] && command -v kafka-topics.sh >/dev/null; then
    missing=0
    # ⚠️ ops/02 の TOPICS と同じリストでなければならない。増やすときに片方だけ直すとこの点検が
    #    「全部ある」と言いながら実際には抜けたトピックを見ていない。
    DLT_TOPICS="order payment product-update user-created cart-empty cart-rollback coupon-use coupon-rollback chat outgoing-mail user-presence"
    expected=0
    for t in $DLT_TOPICS; do
        expected=$((expected+1))
        kafka-topics.sh --bootstrap-server "$KAFKA_BOOTSTRAP" --list 2>/dev/null | grep -qx "$t.DLT" || { missing=$((missing+1)); }
    done
    [ "$missing" = "0" ] && ok "DLT トピック ${expected} 種あり" || bad "DLT トピック ${missing}/${expected} 種欠落 → ops/02-create-dlt-topics.sh の実行が必要"

    # saga-projection の出力は**コンパクションでなければならない**。存在だけを見てはいけない — ブローカーが自動生成した
    # delete ポリシーのトピックも「存在」し、その違いは retention が過ぎてからやっと表に出る(docs/38 §1.17)。
    STATE_TOPIC_NAME="${STATE_TOPIC:-order-saga-state}"
    if kafka-topics.sh --bootstrap-server "$KAFKA_BOOTSTRAP" --list 2>/dev/null | grep -qx "$STATE_TOPIC_NAME"; then
        if command -v kafka-configs.sh >/dev/null \
           && kafka-configs.sh --bootstrap-server "$KAFKA_BOOTSTRAP" --describe --all \
                --entity-type topics --entity-name "$STATE_TOPIC_NAME" 2>/dev/null \
              | sed -n 's/^[[:space:]]*cleanup\.policy=\([a-z,]*\).*/\1/p' | head -1 | grep -q compact; then
            ok "$STATE_TOPIC_NAME コンパクション"
        else
            bad "$STATE_TOPIC_NAME がコンパクションではない → ops/02-create-dlt-topics.sh の実行が必要"
        fi
    else
        bad "$STATE_TOPIC_NAME なし → ops/02-create-dlt-topics.sh の実行が必要"
    fi
else skipm "KAFKA_BOOTSTRAP/kafka-topics.sh なし — DLT 点検を省略"; fi

echo "════ 7. 主要経路: 商品照会 (読み取り) ════"
#
# ⚠️ 3番が**まさにこの URL に**70発を同時に撃ってトークンバケットを空にする(burst 40、
#    毎秒20補充)。4・5・6番がすべて SKIP だとその間の時間が0秒なので、ここで空のバケットを
#    叩いて 429 が出る — すると ops/28 が**正常な配備を失敗と判定して元に戻す。**
#
#    実際にそうなった。一度は3番で 429 が29回出て7番が通過し、次の配備では
#    18回出て7番が 429 で落ちた。コードもクラスタもそのままだった — 純粋に競合だ。
#    「時々失敗するゲート」はゲートではない。誰もその失敗を信じなくなる。
#
#    だからバケットが再び満ちるまで待ってから見る。429 は**ここでだけ**リトライの理由だ。
#    他のコード(5xx など)は本当の失敗なので即座に報告する。
code=""
for attempt in 1 2 3 4 5; do
    code=$("${CURL[@]}" -o /dev/null -w "%{http_code}" "$GATEWAY/catalog-service/api/category/categories?probe=smoke-$$-$RANDOM" 2>/dev/null)
    [ "$code" = "429" ] || break
    [ "$attempt" = "1" ] && printf '  … レートリミッターがまだ回復中(3 番が空にしたバケット) — 待ちます'
    printf '.'
    sleep 2
done
[ "$attempt" = "1" ] || echo
if [ "$code" = "200" ]; then
    if [ "$attempt" = "1" ]; then ok "カタログ照会 200"
    else ok "カタログ照会 200 (レートリミッター回復待ちの後、試行 $attempt)"; fi
elif [ "$code" = "429" ]; then
    # 10秒待っても解けないなら、それは3番の余波ではない — 上限自体がきつすぎるか
    # 他のトラフィックがあるという意味なので失敗とみなす。
    bad "カタログ照会 429 — 10 秒待ってもレートリミッターが解除されません(上限設定を確認)"
else
    bad "カタログ照会 $code"
fi

echo "════ 8. サーガ E2E (注文→決済→在庫) ════"
if [ "${SKIP_SAGA:-0}" = "1" ]; then
    skipm "SKIP_SAGA=1 — 省略"
else
    cat <<'MANUAL'
  ⚠️  自動化されていない。サーガは PayPal 決済のコールバックが必要で、スクリプトでは完結できない。
      以下を手動で 1 回実施して結果を確認してください (docs/03 §2.2 の流れ):
        1) ログイン → カートに入れる → チェックアウト → PayPal サンドボックス決済の承認
        2) order-service のログに 'payment-response' の消費記録
        3) catalog: 該当商品の在庫が注文数量分だけ減る (すべての注文項目について!)
        4) cart: カートが空になる
        5) 同じ注文の product-update イベントを再送しても在庫がそれ以上減らないこと
           (冪等性, docs/12 §2 — product.processed_event に order-<id> の記録を確認)
MANUAL
    skipm "サーガ E2E は手動確認項目"
fi

echo
echo "════════════════════════════════════════"
echo "  合格 $pass · 失敗 $fail · 省略 $skip"
[ "$fail" -eq 0 ] && { echo "  スモークテスト合格"; exit 0; } || { echo "  失敗項目の確認が必要"; exit 1; }
