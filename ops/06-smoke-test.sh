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

CURL=(curl -sS --max-time 10)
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
           echo "  ℹ️  \$GATEWAY 가 원격($GATEWAY)이라 개별 포트 직접 점검을 생략합니다."
           echo "      로컬 실행이라면 SKIP_DIRECT=0 으로 강제할 수 있습니다." ;;
    esac
fi

echo "════ 1. 서비스 기동 여부 (actuator readiness) ════"
if [ "${SKIP_DIRECT:-0}" = "1" ]; then
    # k8s 配備では個別ポートがクラスタの外に公開されない。同じ検証(個別 readiness)を
    # kubelet の readinessProbe + rollout status がすでに行ったので、ここでは省略する(ops/13)。
    skipm "SKIP_DIRECT=1 — 개별 서비스 직접 점검 생략 (k8s 프로브가 대신 수행)"
else
echo "   기동 실패는 이 프로젝트의 실제 이력이 있는 실패 모드다 (docs/14)."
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
                "") bad "$name health 무응답/타임아웃 — 헬스 인디케이터가 죽은 의존성에 매달려 있을 수 있다(docs/14 B-19)" ;;
                *)  bad "$name 은 readiness=UP 이지만 종합 health 가 UP 이 아님 → 의존성 점검 필요: $hstatus" ;;
            esac
            break
        fi
        [ "$scheme" = "http" ] && bad "$name readiness 응답 없음/비정상 (마지막 코드: $code)"
    done
done
fi

echo "════ 2. 게이트웨이 ════"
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
    bad "엣지가 오리진에 닿지 못했다 ($body) — 게이트웨이가 아니라 터널·Ingress 를 보라"
    echo "      이 경로가 어느 오리진으로 가는지부터 확인한다:"
    echo "        kubectl -n ecommerce get cm cloudflared -o yaml   # ingress 규칙"
    echo "        kubectl -n ecommerce get pods -l app=frontend"
elif is_html "$body"; then
    skipm "gateway /actuator/health 가 게이트웨이가 아니라 **프론트엔드**로 갔다 — 라우팅되지 않는 경로다"
    echo "      터널·Ingress 구성에서는 정상이다. actuator 는 일부러 공개하지 않는다."
    echo "      게이트웨이 헬스는 클러스터 안에서 확인한다:"
    echo "        kubectl -n ecommerce exec deploy/gateway-server -- \\"
    echo "          curl -sk https://localhost:9180/actuator/health   # 관리 포트(B-119) — 옛 버전은 8000"
elif [ -z "$body" ]; then
    bad "gateway health 무응답 — $GATEWAY 에 닿지 않는다"
else
    bad "gateway health 가 UP 이 아니다: $(printf '%.200s' "$body")"
fi

# フォールバックはサーキットブレーカーが開いたときにユーザーへ返す経路 — 生きていなければならない。
# Resilience4j が `forward:/fallback` で**ゲートウェイ内部で**転送するので、外部から
# 届かなくても機能は正常だ。直接叩けるときだけ検証する。
fb=$("${CURL[@]}" -o /dev/null -w "%{http_code}" "$GATEWAY/fallback" 2>/dev/null)
fb_body=$("${CURL[@]}" "$GATEWAY/fallback" 2>/dev/null)
if [ "$fb" = "503" ]; then
    ok "fallback 503 (서킷브레이커 폴백 경로 정상)"
elif is_edge_error "$fb_body"; then
    skipm "/fallback 이 엣지에서 막혔다 ($fb_body) — 외부에 노출되지 않는 경로다(내부 forward 라 정상)"
elif is_html "$fb_body"; then
    skipm "/fallback 이 프론트엔드로 갔다 — 외부에 노출되지 않는 경로다(내부 forward 라 정상)"
else
    bad "fallback 응답 $fb (503 기대)"
fi

echo "════ 3. 레이트리미터 실동작 (429 발생 확인) ════"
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
rl_burst() {
    local out; out=$(mktemp)
    for _ in $(seq 1 70); do
        "${CURL[@]}" -o /dev/null -w "%{http_code}\n" "$GATEWAY/catalog-service/api/category/categories" 2>/dev/null >> "$out" &
    done
    wait
    cat "$out"; rm -f "$out"
}
rl_summary() { sort | uniq -c | awk '{printf "%s×%s ", $2, $1}'; }
codes=$(rl_burst)
n429=$(echo "$codes" | grep -c '^429$')
if [ "$n429" -eq 0 ]; then
    echo "  … 첫 70발에 429 없음 ($(echo "$codes" | rl_summary)) — 3초 뒤 한 번 더"
    sleep 3
    codes=$(rl_burst)
    n429=$(echo "$codes" | grep -c '^429$')
fi
if [ "$n429" -gt 0 ]; then ok "레이트리미터 동작 (70회 중 429 ${n429}회 — $(echo "$codes" | rl_summary))"
else bad "429 미발생 ($(echo "$codes" | rl_summary)) — Redis 미연결이거나 RequestRateLimiter 미배선 가능성"; fi

echo "════ 4. 서비스 디스커버리 ════"
if [ -n "$EUREKA" ]; then
    n=$("${CURL[@]}" -H "Accept: application/json" "$EUREKA/eureka/apps" 2>/dev/null | grep -o '"name"' | wc -l)
    [ "$n" -ge 3 ] && ok "eureka 등록 인스턴스 ${n}개" || bad "eureka 등록이 ${n}개뿐"
else skipm "EUREKA 미지정 — 디스커버리 점검 생략"; fi

echo "════ 5. 관측성 ════"
if [ -n "$PROM" ]; then
    down=$("${CURL[@]}" "$PROM/api/v1/targets" 2>/dev/null | grep -o '"health":"down"' | wc -l)
    [ "$down" = "0" ] && ok "Prometheus 스크레이프 타깃 전부 up" || bad "down 상태 타깃 ${down}개"
else skipm "PROM 미지정 — 관측성 점검 생략"; fi

echo "════ 6. Kafka 토픽 — DLT 존재 + 상태 토픽 컴팩션 ════"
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
    [ "$missing" = "0" ] && ok "DLT 토픽 ${expected}종 존재" || bad "DLT 토픽 ${missing}/${expected}종 누락 → ops/02-create-dlt-topics.sh 실행 필요"

    # saga-projection の出力は**コンパクションでなければならない**。存在だけを見てはいけない — ブローカーが自動生成した
    # delete ポリシーのトピックも「存在」し、その違いは retention が過ぎてからやっと表に出る(docs/38 §1.17)。
    STATE_TOPIC_NAME="${STATE_TOPIC:-order-saga-state}"
    if kafka-topics.sh --bootstrap-server "$KAFKA_BOOTSTRAP" --list 2>/dev/null | grep -qx "$STATE_TOPIC_NAME"; then
        if command -v kafka-configs.sh >/dev/null \
           && kafka-configs.sh --bootstrap-server "$KAFKA_BOOTSTRAP" --describe --all \
                --entity-type topics --entity-name "$STATE_TOPIC_NAME" 2>/dev/null \
              | sed -n 's/^[[:space:]]*cleanup\.policy=\([a-z,]*\).*/\1/p' | head -1 | grep -q compact; then
            ok "$STATE_TOPIC_NAME 컴팩션"
        else
            bad "$STATE_TOPIC_NAME 이 컴팩션이 아님 → ops/02-create-dlt-topics.sh 실행 필요"
        fi
    else
        bad "$STATE_TOPIC_NAME 없음 → ops/02-create-dlt-topics.sh 실행 필요"
    fi
else skipm "KAFKA_BOOTSTRAP/kafka-topics.sh 없음 — DLT 점검 생략"; fi

echo "════ 7. 핵심 경로: 상품 조회 (읽기) ════"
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
    code=$("${CURL[@]}" -o /dev/null -w "%{http_code}" "$GATEWAY/catalog-service/api/category/categories" 2>/dev/null)
    [ "$code" = "429" ] || break
    [ "$attempt" = "1" ] && printf '  … 레이트리미터가 아직 회복 중(3번이 비워 둔 버킷) — 기다립니다'
    printf '.'
    sleep 2
done
[ "$attempt" = "1" ] || echo
if [ "$code" = "200" ]; then
    if [ "$attempt" = "1" ]; then ok "카탈로그 조회 200"
    else ok "카탈로그 조회 200 (레이트리미터 회복 대기 후, 시도 $attempt)"; fi
elif [ "$code" = "429" ]; then
    # 10秒待っても解けないなら、それは3番の余波ではない — 上限自体がきつすぎるか
    # 他のトラフィックがあるという意味なので失敗とみなす。
    bad "카탈로그 조회 429 — 10초를 기다려도 레이트리미터가 풀리지 않습니다(한도 설정 확인)"
else
    bad "카탈로그 조회 $code"
fi

echo "════ 8. 사가 E2E (주문→결제→재고) ════"
if [ "${SKIP_SAGA:-0}" = "1" ]; then
    skipm "SKIP_SAGA=1 — 생략"
else
    cat <<'MANUAL'
  ⚠️  자동화되지 않음. 사가는 PayPal 결제 콜백이 필요해 스크립트로 완결할 수 없다.
      아래를 수동으로 1회 수행하고 결과를 확인하세요 (docs/03 §2.2 흐름):
        1) 로그인 → 장바구니 담기 → 체크아웃 → PayPal 샌드박스 결제 승인
        2) order-service 로그에 'payment-response' 소비 기록
        3) catalog: 해당 상품 재고가 주문 수량만큼 차감 (모든 주문 항목에 대해!)
        4) cart: 장바구니 비워짐
        5) 같은 주문의 product-update 이벤트를 재전송해도 재고가 더 줄지 않을 것
           (멱등성, docs/12 §2 — product.processed_event 에 order-<id> 기록 확인)
MANUAL
    skipm "사가 E2E는 수동 확인 항목"
fi

echo
echo "════════════════════════════════════════"
echo "  통과 $pass · 실패 $fail · 생략 $skip"
[ "$fail" -eq 0 ] && { echo "  스모크 테스트 통과"; exit 0; } || { echo "  실패 항목 확인 필요"; exit 1; }
