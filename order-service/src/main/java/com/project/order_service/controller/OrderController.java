package com.project.order_service.controller;

import com.project.common.audit.AdminAudited;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import com.project.common.exception.ClientMessage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.data.domain.Page;

import com.project.order_service.service.OrderDataService;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.project.common.constants.PaymentProvider;
import com.project.common.constants.StatusMessages;
import com.project.common.domain.exception.DomainException;
import com.project.common.dto.order.OrderDto;
import com.project.common.dto.request.PaypalPaymentRequest;
import com.project.common.response.MessageResponse;
import com.project.common.security.InternalCallGuard;
import com.project.common.dto.order.request.OrderRequest;
import com.project.order_service.domain.exception.OrderDomainException;
import com.project.order_service.model.Order;
import com.project.order_service.payment.CheckoutSession;
import com.project.order_service.service.OrderService;
import com.project.order_service.service.PurchaseStatsService;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping("api/order/")
public class OrderController {

    @Autowired
    OrderService orderService;

    @Autowired
    PurchaseStatsService purchaseStatsService;

    /** 리뷰 작성 자격(받은 상품인가) — user-service 가 묻는다. */
    // [JA] レビュー作成の資格(受け取った商品か) — user-service が尋ねる。
    @Autowired
    com.project.order_service.repository.jpa.OrderProductRepository orderProductRepository;

    /** 배송 서비스가 묻는 주문의 배송 단면(수취인·주소·품목). */
    // [JA] 配送サービスが尋ねる注文の配送断面(受取人・住所・品目)。
    @Autowired
    com.project.order_service.service.OrderShippingInfoService orderShippingInfoService;

    /**
     * Stripe 경로. {@code stripe.enabled=false} 면 빈이 없으므로 <b>null 이다</b> —
     * 그때는 해당 엔드포인트가 503 을 돌려준다. required=false 로 둔 이유는 Stripe 를
     * 쓰지 않는 환경에서 order-service 가 기동조차 못 하는 일을 막기 위해서다.
     *
     * <p>[JA] Stripe の経路。{@code stripe.enabled=false} なら Bean がないので <b>null だ</b> — そのときは該当エンドポイントが 503 を返す。
     * required=false にした理由は、Stripe を使わない環境で order-service が起動すらできなくなるのを防ぐためだ。
     */
    @Autowired(required = false)
    com.project.order_service.service.StripePaymentService stripePaymentService;

    /** 공개 데모 계정의 결제 전 주문 상한(docs/100). 시험이 컨트롤러를 직접 만들면 null — 그때는 막지 않는다. [JA] デモの決済前注文上限。 */
    @Autowired(required = false)
    com.project.order_service.service.DemoOrderLimit demoOrderLimit;

    /** 포트원 경로. {@code portone.enabled=false} 면 null 이고, 해당 엔드포인트는 503 이다. */
    // [JA] PortOne の経路。{@code portone.enabled=false} なら null で、該当エンドポイントは 503 だ。
    @Autowired(required = false)
    com.project.order_service.service.PortOnePaymentService portOnePaymentService;

    /**
     * 주문 생성.
     *
     * <h3>실패를 나눠 답하고 남긴다</h3>
     *
     * <ul>
     *   <li><b>도메인 실패(사용자가 고칠 수 있음)</b> — 400 + 그 문구. 서비스는 null 을 돌려주지 않고 갈래마다 이유를 단
     *       {@link OrderDomainException} 을 던진다(null 이면 NPE 문구가 사용자 화면에 샌다).</li>
     *   <li><b>상류 실패 · 서킷 브레이커 열림</b> — 503(다시 하면 될 수 있다).</li>
     *   <li><b>그 밖의 예외</b> — 500 + 일반 문구 + 스택트레이스 로그. cart-service 가 죽거나 파싱이 깨진 것을 "네 요청이
     *       잘못됐다"(400)로 답하지 않는다.</li>
     * </ul>
     *
     * <p>예외 메시지를 그대로 내보내지 않는 이유는 그것이 대개 내부 사정이기 때문이다. 어느 갈래든 로그를 남긴다.
     * [JA] 注文作成。失敗を分けて答え、記録する: ドメイン失敗(ユーザーが直せる)— 400 + その文言(サービスは null を返さず理由付きの {@link OrderDomainException} を投げる)。
     * [JA] 上流失敗 · サーキットブレーカー開 — 503。その他の例外 — 500 + 一般文言 + スタックトレースのログ(cart-service の停止を 400 と答えない)。
     * [JA] 例外メッセージをそのまま出さないのは、大抵内部事情だから。どの分岐でもログを残す。
     */
    @Operation(summary = "注文を作る",
            description = "品目と金額は本人のカートからサーバーが決める(本文の金額は使わない)。同じ Idempotency-Key の再送は、作成済みの注文を返す。作成直後の注文は決済前の状態。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"orderId\":\"718203948576120832\"}")))
    @ApiResponse(responseCode = "400", description = "直せる失敗 — 在庫不足 · 空のカート · 配送先の誤り · 使えないクーポン")
    @ApiResponse(responseCode = "500", description = "予期しない失敗")
    @ApiResponse(responseCode = "503", description = "カート · 商品 · クーポンのサービスが応答しない(やり直せる)")
    @PostMapping("/create")
    // 500 · 503(아래 catch 가 돌려준다)의 손님 시리즈를 기동 때 0 으로 — SLO order-create 가 첫 오류부터 센다(docs/118 §2-5).
    // [JA] 500 · 503 の顧客系列を起動時に 0 で — SLO order-create が最初のエラーから数える。
    @com.project.common.observability.PrecreateErrorSeries(statuses = { 500, 503 })
    // @Valid — 배송지 검증(OrderAddressDto). 틀리면 서비스에 닿기 전에 400(CustomRestExceptionHandler).
    // [JA] @Valid — 配送先の検証。誤りがあればサービスに届く前に 400。
    ResponseEntity<?> createOrder(@jakarta.validation.Valid @RequestBody OrderRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId,
            // 멱등 키 — 같은 결제 시도의 재요청이면 이미 만든 주문을 돌려준다(OrderService.createOrder, V26)
            // [JA] 冪等キー — 同じ決済試行の再要求なら作成済みの注文を返す(V26)
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            // 공개 데모 계정 — 게이트웨이가 검증된 데모 토큰에만 싣는다(docs/100). [JA] 公開デモアカウント — ゲートウェイがデモトークンにだけ載せる。
            @RequestHeader(value = "User-Demo", required = false) String demo,
            // 합성 고객 여정 — 게이트웨이가 검증된 합성 토큰에만 싣는다(docs/133 §5-4). [JA] 合成顧客の旅 — ゲートウェイが合成トークンにだけ載せる。
            @RequestHeader(value = com.project.common.synthetic.SyntheticJourney.USER_HEADER, required = false) String synthetic) {

        // 🔒 주문자는 **게이트웨이가 검증한 토큰**에서만 온다.
        //
        //    요청 본문의 신원을 쓰면, 그 값이 장바구니 조회·쿠폰 견적·주문자 조회에 모두
        //    쓰이므로 남의 이메일을 넣어 보낼 때 **그 사람의 장바구니로 주문이 만들어지고
        //    배송지는 내 것**이 된다(아래 getOrder 주석 참조).
        //    주문자 id 는 토큰의 uid(User-Id)다 — 이메일로 고객 사본을 찾지 않는다(docs/48 §6-①). 장바구니·쿠폰도
        //    같은 id 로 묻는다 — 이메일은 이 흐름 어디에도 필요 없다.
        // [JA] 🔒 注文者は **ゲートウェイが検証したトークン** からだけ来る。
        //         以前は `request.getEmail()` — つまり **リクエスト本文** をそのまま使っていた。その値が
        //         カート照会・クーポン見積もり・注文者照会のすべてに使われるので、他人のメールを入れて
        //         送ると **その人のカートで注文が作られ配送先は自分のもの** になる。
        //         このリポジトリの他のエンドポイントがクエリパラメーター email を捨ててヘッダーに移したのと
        //         同じ理由だ(下の getOrder のコメント参照)。
        //         注文者 id はトークンの uid(User-Id)だ — メールで顧客のコピーを探さない(docs/48 §6-①)。カート・クーポンも
        //         同じ id で尋ねる — メールはこの流れのどこにも必要ない。
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }

        try {
            if (demoOrderLimit != null) {
                demoOrderLimit.check(demo, userId, idempotencyKey);
            }
            Order newOrder = orderService.createOrder(request, userId, idempotencyKey,
                    com.project.common.synthetic.SyntheticJourney.isSyntheticCaller(synthetic));

            Map<String, String> data = new HashMap<>();
            data.put("orderId", Long.toString(newOrder.getOrderId()));

            return new ResponseEntity<>(data, HttpStatus.OK);

        } catch (DomainException e) {
            // 사용자가 고칠 수 있는 실패다. 문구는 이미 사용자를 향해 쓰여 있다.
            // [JA] ユーザーが直せる失敗だ。文言はすでにユーザーに向けて書かれている。
            log.warn("주문 생성 거절: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));

        } catch (RuntimeException e) {
            // 상류(cart · catalog · coupon)가 아프거나 서킷 브레이커가 열렸다 — 우리 잘못이 아니고 다시 하면 될 수 있다: 503.
            // (docs/101 §4) [JA] 上流の不調 · ブレーカー開は 503 — 500 ではない。
            if (com.project.common.feign.UpstreamCircuitBreakers.isUpstreamFailure(e)
                    || e instanceof io.github.resilience4j.circuitbreaker.CallNotPermittedException) {
                log.warn("주문 생성 실패 — 상류 서비스 응답 없음: {}", e.toString());
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(new MessageResponse("주문을 생성하지 못했습니다. 잠시 후 다시 시도해 주세요."));
            }
            // 여기까지 온 것은 우리 잘못이다. 스택트레이스를 남긴다 — 원인을 로그에서 찾을 수 있게.
            // [JA] ここまで来たのはこちらの落ち度。スタックトレースを残す — 原因をログで探せるように。
            log.error("주문 생성 실패(예상치 못한 오류)", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse("주문을 생성하지 못했습니다. 잠시 후 다시 시도해 주세요."));
        }

    }

    /**
     * 주문 상세.
     *
     * <p>🔒 신원은 <b>게이트웨이가 검증한 토큰</b>에서만 온다({@code User-Id} 헤더 — 토큰의 uid) — 클라이언트가 보낸 값은
     * 게이트웨이가 지우므로 사칭할 수 없다. 소유권을 검사하지 않으면 {@code GET /api/order/1}, {@code /2}, {@code /3} ... 으로
     * 주문 번호만 훑어 <b>모든 고객의 주문 내역·배송 주소·전화번호·결제 금액</b>을 읽을 수 있다. 쿼리 파라미터 email 은
     * 신뢰하지 않는다.
     * [JA] 注文詳細。身元は<b>ゲートウェイが検証したトークン</b>からだけ({@code User-Id} ヘッダ)— 偽れない。所有権を検査しないと注文番号を走査して全顧客の注文・住所・電話・金額を読める。クエリパラメータ email は信用しない。
     */
    @Operation(summary = "注文詳細")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = OrderDto.class)))
    @ApiResponse(responseCode = "400", description = "注文番号の形式の誤り")
    @ApiResponse(responseCode = "404", description = "存在しない、または他人の注文(区別しない)")
    @GetMapping("/{orderId}")
    ResponseEntity<?> getOrder(@PathVariable("orderId") String orderId,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }

        try {
            // 소유권 검사는 OrderDataService.getOrder 안에서 한다(엔티티의 customerId 를
            // 봐야 하는데 OrderDto 에는 소유자 필드가 없다). 남의 주문이면 null 이 온다.
            // [JA] 所有権のチェックは OrderDataService.getOrder の中で行う(エンティティの customerId を
            //      見る必要があるが OrderDto には所有者フィールドがない)。他人の注文なら null が来る。
            OrderDto response = orderService.getOrder(Long.parseLong(orderId), userId, "");

            if (response == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(new MessageResponse("주문을 찾을 수 없습니다."));
            }

            return new ResponseEntity<>(response, HttpStatus.OK);
        } catch (NumberFormatException e) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse("잘못된 주문 번호입니다."));
        } catch (RuntimeException e) {
            // 로그를 남긴다 — 화면에는 400 만 가므로 서버에 남기지 않으면 원인을 찾을 수 없다.
            // [JA] ログを残す — 画面には 400 しか行かないので、サーバーに残さないと原因を探せない。
            log.warn("주문 조회 실패: orderId={} ({})", orderId, e.toString());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }

    }

    /**
     * 내 주문 목록.
     *
     * <p>🔒 신원은 {@code User-Id} 헤더에서만 — {@code ?email=} 을 받으면 <b>남의 이메일을 넣어 그 사람의 주문 목록</b>을
     * 볼 수 있다. 이메일만 알면 되므로 사실상 전체 주문 조회다.
     * [JA] 自分の注文一覧。身元は {@code User-Id} ヘッダからだけ — {@code ?email=} を受けると他人のメールでその人の注文一覧が見え、事実上の全注文照会になる。
     */
    @Operation(summary = "自分の注文一覧(全件)",
            description = "件数が多いときは /orders/page を使う。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = OrderDto.class))))
    @GetMapping("/orders")
    public ResponseEntity<?> getOrders(@RequestParam(value="filter", required = false) String filter,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }

        List<OrderDto> response = orderService.getOrders(userId, filter);
        return new ResponseEntity<>(response, HttpStatus.OK);
    }

    /**
     * 주문 목록 — 커서 페이징(점진적 로딩).
     *
     * <p>위의 {@code /orders} 는 고객의 주문을 <b>전부</b> 돌려준다. 주문이 쌓이는 만큼
     * 응답이 커지고, 게다가 주문마다 DB 조회 + user-service Feign + catalog 호출이 다시
     * 일어나며(N+1), 상태로 거를 때는 조건에 맞지 않는 주문이 <b>null 로 목록에 섞여
     * 나온다.</b> 자세한 것은 {@code OrderDataService.getOrdersPage} 주석에 있다.
     *
     * <p>이쪽은 상태를 SQL 에서 거르고 커서로 끊어 준다. 화면은 스크롤할 때마다 다음
     * 묶음을 받는다.
     *
     * <p>{@code /orders} 는 남겨 둔다 — 다른 호출부가 있는지 확인되지 않았다.
     *
     * <p>[JA] 注文一覧 — カーソルページング(段階的な読み込み)。
     * 🐛 上の {@code /orders} は顧客の注文を <b>すべて</b> 返す。注文が溜まるほど応答が大きくなり、しかも注文ごとに DB 照会 + user-service の
     * Feign + catalog 呼び出しが再び起き(N+1)、状態で絞るときは条件に合わない注文が <b>null として一覧に混ざって出る。</b>
     * 詳しくは {@code OrderDataService.getOrdersPage} のコメントにある。
     * こちらは状態を SQL で絞りカーソルで区切って渡す。画面はスクロールするたびに次のまとまりを受け取る。
     * {@code /orders} は消していない — 他の呼び出し元があるか確認できておらず、画面を移した後に整理する方が安全だ。
     *
     *
     *
     *
     *
     *
     *
     *
     *
     *
     * @param cursor 마지막으로 받은 주문 id. 첫 페이지는 생략하거나 0.
     *     [JA] 最後に受け取った注文 id。最初のページは省略するか 0。
     * @param filter 비어 있으면 상태로 거르지 않는다(화면의 "All Orders").
     *     [JA] 空なら状態で絞らない(画面の "All Orders")。
     */
    @Operation(summary = "自分の注文一覧(カーソル)",
            description = "最初は cursor を省略する。nextCursor(文字列)をそのまま次の cursor に渡す。\"-1\" なら最後。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"contents\":[{\"id\":\"718203948576120832\"}],\"nextCursor\":\"718203948576120832\"}")))
    @ApiResponse(responseCode = "400", description = "知らない注文状態")
    @GetMapping("/orders/page")
    public ResponseEntity<?> getOrdersPage(
            @RequestParam(value = "filter", required = false, defaultValue = "") String filter,
            @RequestParam(value = "cursor", required = false) Long cursor,
            @RequestParam(value = "size", required = false, defaultValue = "10") int size,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }

        try {
            Page<OrderDto> page = orderService.getOrdersPage(userId, filter, cursor, size);
            List<OrderDto> contents = page.getContent();

            // 다음 커서는 이번 묶음의 마지막 주문 id 다. 덜 받았으면 끝이다.
            // [JA] 次のカーソルは今回のまとまりの最後の注文 id だ。少なく受け取ったなら終わりだ。
            // 문자열로 준다 — TSID 는 2^53 을 넘어 숫자로 주면 JS 가 끝자리를 반올림하고, 다음 묶음에 앞 주문이 겹친다.
            // [JA] 文字列で返す — TSID は 2^53 を超え、数値だと JS が末尾を丸めて次のページに前の注文が重なる。
            String nextCursor = "-1";   // 더 없음(카탈로그 쪽과 같은 규칙) ／ [JA] これ以上ない
            if (!contents.isEmpty() && contents.size() >= Math.min(size, OrderDataService.MAX_ORDER_PAGE_SIZE)) {
                nextCursor = contents.get(contents.size() - 1).getId();
            }

            return ResponseEntity.ok(Map.of(
                    "contents", contents,
                    "nextCursor", nextCursor));

        } catch (IllegalStateException e) {
            // OrderStatus.getStatus 가 모르는 상태 문자열에 던진다. 잘못된 요청이지
            // 서버 오류가 아니다.
            // [JA] OrderStatus.getStatus が知らない状態文字列で例外を投げる。誤ったリクエストであって
            //      サーバーエラーではない。
            return ResponseEntity.badRequest()
                    .body(new MessageResponse("알 수 없는 주문 상태입니다: " + filter));
        }
    }

    /**
     * 결제 <b>취소</b> — PayPal 창을 승인 없이 닫은 경우.
     *
     * <h3>취소는 결제와 다른 문으로 들어온다</h3>
     *
     * <p>결제 엔드포인트({@code /payment/paypal})는 본문의 {@code paymentStatus} 를 <b>일부러 읽지 않는다</b> —
     * 브라우저가 결제 상태를 정하게 두지 않는다(docs/35). 취소가 같은 문으로 들어오면 결제로 취급돼 캡처 검증에 걸리고,
     * 승인조차 안 한 주문은 PayPal 에서 {@code CREATED} 이므로 언제나 400 이 된다. 연산이 다르면 문도 달라야 한다.
     * [JA] 決済の<b>取消</b> — PayPal 画面を承認なしで閉じた場合。取消は決済と別の入口から入る: 決済エンドポイントは本文の paymentStatus を<b>わざと読まない</b>(docs/35)。
     * [JA] 同じ入口だと決済扱いでキャプチャ検証に掛かり、承認すらない注文は PayPal で CREATED なので常に 400 になる。操作が違えば入口も違うべき。
     */
    @Operation(summary = "PayPal 決済を取り消す",
            description = "承認せずに PayPal の画面を閉じたとき。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = MessageResponse.class)))
    @ApiResponse(responseCode = "400", description = "取り消せない状態、または他人の注文")
    @PostMapping("/payment/paypal/cancel")
    public ResponseEntity<?> cancelPaypalPayment(@RequestBody PaypalPaymentRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

        // 🔒 요청자는 게이트웨이가 검증한 헤더에서만 온다. 본문의 userId 은 믿지 않는다 —
        //    취소는 남의 주문 상태를 바꿀 수 있는 연산이다.
        // [JA] 🔒 リクエスト者はゲートウェイが検証したヘッダーからだけ来る。本文の userId は信じない —
        //         取消は他人の注文状態を変え得る操作だ。
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }

        try {
            orderService.cancelPaypalPayment(request, userId);
            return new ResponseEntity<>(new MessageResponse("order canceled"), HttpStatus.OK);

        } catch (RuntimeException e) {
            log.warn("주문 취소 거절: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /**
     * 환불.
     *
     * <p>본문은 어느 주문·왜 뿐이다. 요청자는 {@code User-Id}, 관리자 여부는
     * {@code User-Role} — 둘 다 게이트웨이가 토큰에서 뽑아 넣고 클라이언트가 보낸 사본은
     * 지운다. 관리자면 남의 주문도, 발송된 주문도 환불할 수 있다.
     *
     * <p>역할 판정은 {@link InternalCallGuard#isAdmin} 하나를 쓴다 — ADMIN 과 ROLE_ADMIN
     * 을 둘 다 받는 규칙이 한 곳에 있어야 한다.
     *
     * <p>[JA] 返金。
     * 本文はどの注文・なぜだけだ。リクエスト者は {@code User-Id}、管理者かどうかは {@code User-Role} — どちらもゲートウェイがトークンから
     * 抜き出して入れ、クライアントが送ったコピーは消す。管理者なら他人の注文も、発送済みの注文も返金できる。
     * 役割の判定は {@link InternalCallGuard#isAdmin} 1 つを使う — ADMIN と ROLE_ADMIN の両方を受ける規則は 1 か所にあるべきだ。
     */
    /**
     * 관리자 주문 목록 — 환불 화면용.
     *
     * <p>🔒 <b>관리자만.</b> 소유권 검사가 없는 유일한 목록이라 역할 판정이 곧 접근 통제다.
     * {@code User-Role} 은 게이트웨이가 토큰에서 뽑아 넣고 클라이언트 사본은 지운다.
     * 403 이 아니라 404 를 돌려주지 않는 이유: 이 경로가 존재한다는 사실은 비밀이 아니다.
     *
     * <p>[JA] 管理者の注文一覧 — 返金画面用。
     * 🔒 <b>管理者だけ。</b> 所有権チェックのない唯一の一覧なので役割の判定がそのままアクセス制御だ。
     * {@code User-Role} はゲートウェイがトークンから抜き出して入れ、クライアントのコピーは消す。
     * 403 ではなく 404 を返さない理由: このパスが存在するという事実は秘密ではない。
     */
    @GetMapping("/admin/orders")
    public ResponseEntity<?> adminOrders(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "trackingId", required = false) String trackingId,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestHeader(value = "User-Role", required = false) String userRole) {

        if (!InternalCallGuard.isAdmin(userRole)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new MessageResponse("관리자만 볼 수 있습니다."));
        }
        try {
            return ResponseEntity.ok(orderService.listOrdersForAdmin(status, trackingId, page, size));
        } catch (IllegalStateException e) {
            // OrderStatus.getStatus — 모르는 상태 이름.
            // [JA] OrderStatus.getStatus — 知らない状態名。
            return ResponseEntity.badRequest().body(new MessageResponse("알 수 없는 주문 상태입니다: " + status));
        }
    }

    @Operation(summary = "返金を申し込む",
            description = "items を省略すると注文全体。返金額はサーバーが決める。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"message\":\"…\",\"orderStatus\":\"REFUNDED\",\"refundId\":\"…\",\"refundedAmount\":12000}")))
    @ApiResponse(responseCode = "400", description = "返金できない状態(決済前など)、または他人の注文")
    @ApiResponse(responseCode = "500", description = "決済会社の呼び出しに失敗した")
    @PostMapping("/refund")
    @AdminAudited(action = "ORDER_REFUND", recentLogin = true, target = "#request?.trackingId")
    public ResponseEntity<?> refund(@RequestBody com.project.common.dto.request.RefundRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId,
            @RequestHeader(value = "User-Role", required = false) String userRole) {

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }
        if (request == null || request.getTrackingId() == null || request.getTrackingId().isBlank()) {
            return ResponseEntity.badRequest().body(new MessageResponse("trackingId 가 필요합니다."));
        }

        boolean admin = InternalCallGuard.isAdmin(userRole);
        try {
            Order refunded = orderService.refundOrder(request.getTrackingId(), userId, admin,
                    request.getReason(), request.getItems());
            Map<String, Object> body = new HashMap<>();
            body.put("message", refunded.getOrderStatus() == com.project.common.constants.OrderStatus.REFUNDED
                    ? "환불이 처리되었습니다." : "선택한 품목이 환불되었습니다.");
            body.put("orderStatus", refunded.getOrderStatus());
            body.put("refundId", refunded.getRefundId());
            body.put("refundedAmount", refunded.getRefundedAmount());
            return ResponseEntity.ok(body);

        } catch (DomainException e) {
            // 규칙에 걸린 거절(결제 전 · 배송 후 · 남의 주문). 예상된 경로라 warn 이다.
            // [JA] 規則に掛かった拒否(決済前 · 配送後 · 他人の注文)。想定された経路なので warn だ。
            log.warn("환불 거절: {}", e.getMessage());
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        } catch (RuntimeException e) {
            // 제공자 호출 실패 등. 원인이 로그에 남아야 한다(docs/47).
            // [JA] 提供者の呼び出し失敗など。原因がログに残らなければならない(docs/47)。
            log.error("환불 처리 실패: trackingId={}", request.getTrackingId(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse("환불을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요."));
        }
    }

    @Autowired
    private com.project.order_service.service.OrderPurchaseConfirmationService purchaseConfirmationService;

    /**
     * 구매 확정 — {@code DELIVERED → COMPLETED} (docs/25 §12).
     *
     * <p>본문이 없다. 어느 주문인지는 경로, 누가인지는 게이트웨이가 토큰에서 뽑아 넣은
     * {@code User-Id} 뿐이다. 남의 주문이면 404 — 403 은 "그 주문이 존재한다" 를 알려
     * 준다({@code GET /{orderId}} 와 같은 규칙). 이미 확정된 주문이면 200 으로 그대로
     * 돌려준다(멱등).
     *
     * <p>[JA] 購入確定 — {@code DELIVERED → COMPLETED}(docs/25 §12)。
     * 本文はない。どの注文かはパス、誰かはゲートウェイがトークンから抜き出して入れた {@code User-Id} だけだ。他人の注文なら 404
     * — 403 は「その注文が存在する」ことを教えてしまう({@code GET /{orderId}} と同じ規則)。すでに確定した注文なら 200 でそのまま返す(冪等)。
     */
    @Operation(summary = "購入を確定する",
            description = "配達済みの注文だけ。確定済みの注文に送っても 200(冪等)。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"message\":\"…\",\"orderStatus\":\"COMPLETED\",\"completedAt\":\"2026-12-20T10:00:00\",\"autoCompleted\":false}")))
    @ApiResponse(responseCode = "400", description = "確定できない状態")
    @ApiResponse(responseCode = "404", description = "存在しない、または他人の注文")
    @PostMapping("/{orderId}/confirm")
    public ResponseEntity<?> confirmPurchase(@PathVariable("orderId") String orderId,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }
        long id;
        try {
            id = Long.parseLong(orderId);
        } catch (NumberFormatException e) {
            return ResponseEntity.badRequest().body(new MessageResponse("잘못된 주문 번호입니다."));
        }
        try {
            Order completed = purchaseConfirmationService.confirmByCustomer(id, userId);
            Map<String, Object> body = new HashMap<>();
            body.put("message", "구매가 확정되었습니다.");
            body.put("orderStatus", completed.getOrderStatus());
            body.put("completedAt", completed.getCompletedAt());
            body.put("autoCompleted", completed.isAutoCompleted());
            return ResponseEntity.ok(body);
        } catch (com.project.order_service.domain.exception.OrderNotFoundException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new MessageResponse(ClientMessage.of(e)));
        } catch (DomainException e) {
            log.warn("구매 확정 거절: orderId={} {}", id, e.getMessage());
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /**
     * 반품 입고 (관리자).
     *
     * <p>🔒 관리자만 — 재고를 늘리는 경로다. 본문은 어느 주문·재고로 되돌릴지뿐이고, 수량은
     * DB 의 주문 품목 그대로다.
     *
     * <p>[JA] 返品の入庫(管理者)。
     * 🔒 管理者だけ — 在庫を増やす経路だ。本文はどの注文・在庫に戻すかだけで、数量は DB の注文品目そのままだ。
     */
    @PostMapping("/admin/return-received")
    @AdminAudited(action = "RETURN_RECEIVED", recentLogin = true, target = "#request?.trackingId", detail = "'restock=' + #request?.restock")
    public ResponseEntity<?> returnReceived(
            @RequestBody com.project.common.dto.request.ReturnReceivedRequest request,
            @RequestHeader(value = "User-Role", required = false) String userRole) {

        if (!InternalCallGuard.isAdmin(userRole)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new MessageResponse("관리자만 처리할 수 있습니다."));
        }
        if (request == null || request.getTrackingId() == null || request.getTrackingId().isBlank()) {
            return ResponseEntity.badRequest().body(new MessageResponse("trackingId 가 필요합니다."));
        }
        try {
            Order received = orderService.receiveReturn(request.getTrackingId(), request.restockOrDefault(),
                    request.getItems());
            Map<String, Object> body = new HashMap<>();
            body.put("message", request.restockOrDefault() ? "반품을 입고하고 재고를 복원했습니다." : "반품을 입고했습니다(재고 복원 없음).");
            body.put("orderStatus", received.getOrderStatus());
            body.put("returnReceivedAt", received.getReturnReceivedAt());
            return ResponseEntity.ok(body);
        } catch (DomainException e) {
            log.warn("반품 입고 거절: {}", e.getMessage());
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        } catch (RuntimeException e) {
            log.error("반품 입고 처리 실패: trackingId={}", request.getTrackingId(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse("반품 입고를 처리하지 못했습니다. 잠시 후 다시 시도해 주세요."));
        }
    }

    /**
     * 결제창을 열기 직전 — 재고 예약을 새로 잡는다(docs/59 §8). 모자라면 400 과 이유("재고가 부족해 결제를 시작하지 못했습니다…"),
     * 잡았거나 예약할 수 없는 상황(fail-open)이면 200. 🔒 주문자만(아니면 404).
     *
     * <p>[JA] 決済画面を開く直前 — 在庫の仮押さえを新たに取る(docs/59 §8)。足りなければ 400 と理由("재고가 부족해 결제를 시작하지 못했습니다…")、
     * 取れたか仮押さえできない状況(fail-open)なら 200。🔒 注文者だけ(でなければ 404)。
     */
    @Operation(summary = "決済の直前に在庫を押さえ直す",
            description = "決済画面を開く直前に呼ぶ。Payment-Attempt は画面(タブ)ごとの決済試行キー。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"renewed\":true,\"stockHoldUntil\":\"2026-12-20T10:15:00\"}")))
    @ApiResponse(responseCode = "400", description = "在庫不足、または別の画面で決済中")
    @ApiResponse(responseCode = "404", description = "存在しない、または他人の注文")
    @PostMapping("/payment/stock-hold/{trackingId}")
    public ResponseEntity<?> renewStockHold(@PathVariable("trackingId") String trackingId,
            @RequestHeader(value = "User-Id", required = false) Long userId,
            // 창마다의 결제 시도 키(V27) — 다른 창이 이 주문을 결제 중이면 400. 옛 화면은 보내지 않는다.
            // [JA] ウィンドウごとの決済試行キー(V27) — 別のウィンドウがこの注文を決済中なら 400。古い画面は送らない。
            @RequestHeader(value = "Payment-Attempt", required = false) String paymentAttempt) {
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new MessageResponse("로그인이 필요합니다."));
        }
        try {
            Map<String, Object> body = orderService.renewCheckoutHold(trackingId, userId, paymentAttempt);
            if (body == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new MessageResponse("주문을 찾을 수 없습니다."));
            }
            return ResponseEntity.ok(body);
        } catch (DomainException e) {
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    // ── 무통장입금 (docs/49 §11) ────────────────────────────────────────────
    // [JA] ── 銀行振込(docs/49 §11) ──

    @Autowired
    private com.project.order_service.service.BankTransferService bankTransferService;

    /** 입금 안내 받기 — NOT_PROCESSED → UNPAID. 응답이 계좌·금액·기한이다. */
    // [JA] 入金案内を受け取る — NOT_PROCESSED → UNPAID。応答が口座・金額・期限だ。
    @Operation(summary = "銀行振込の案内を受け取る",
            description = "注文を入金待ちにし、口座 · 金額 · 期限を返す。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"trackingId\":\"…\",\"orderStatus\":\"UNPAID\",\"provider\":\"BANK_TRANSFER\",\"bank\":\"…\",\"account\":\"…\",\"holder\":\"…\",\"amount\":\"12000\",\"currency\":\"JPY\",\"depositorName\":\"…\",\"depositDeadline\":\"2026-12-25T00:00:00\"}")))
    @ApiResponse(responseCode = "400", description = "始められない状態、在庫不足、または入金待ち注文の上限")
    @ApiResponse(responseCode = "500", description = "予期しない失敗")
    @PostMapping("/payment/bank-transfer/start")
    public ResponseEntity<?> startBankTransfer(
            @RequestBody com.project.common.dto.request.BankTransferRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId) {
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new MessageResponse("로그인이 필요합니다."));
        }
        if (request == null || request.getTrackingId() == null || request.getTrackingId().isBlank()) {
            return ResponseEntity.badRequest().body(new MessageResponse("trackingId 가 필요합니다."));
        }
        try {
            return ResponseEntity.ok(bankTransferService.start(request.getTrackingId(), userId, request.getDepositorName()));
        } catch (DomainException e) {
            log.warn("입금 안내 거절: {}", e.getMessage());
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        } catch (RuntimeException e) {
            log.error("입금 안내 실패: trackingId={}", request.getTrackingId(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse("입금 안내를 만들지 못했습니다. 잠시 후 다시 시도해 주세요."));
        }
    }

    /** 입금 안내 다시 보기 — 입금 대기 주문의 계좌·금액·기한. 🔒 주문자만. */
    // [JA] 入金案内の再表示 — 入金待ちの注文の口座・金額・期限。🔒 注文者だけ。
    @Operation(summary = "銀行振込の案内をもう一度見る")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"trackingId\":\"…\",\"orderStatus\":\"UNPAID\",\"provider\":\"BANK_TRANSFER\",\"bank\":\"…\",\"account\":\"…\",\"holder\":\"…\",\"amount\":\"12000\",\"currency\":\"JPY\",\"depositorName\":\"…\",\"depositDeadline\":\"2026-12-25T00:00:00\"}")))
    @ApiResponse(responseCode = "404", description = "存在しない、または他人の注文")
    @GetMapping("/payment/bank-transfer/{trackingId}")
    public ResponseEntity<?> bankTransferNotice(@PathVariable("trackingId") String trackingId,
            @RequestHeader(value = "User-Id", required = false) Long userId) {
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new MessageResponse("로그인이 필요합니다."));
        }
        Map<String, Object> notice = bankTransferService.notice(trackingId, userId);
        if (notice == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new MessageResponse("주문을 찾을 수 없습니다."));
        }
        return ResponseEntity.ok(notice);
    }

    /** 입금 전 취소 — 고객 스스로, 또는 관리자. 돈이 오지 않았으니 환불이 아니라 취소다. */
    // [JA] 入金前の取消 — 顧客自身、または管理者。お金が来ていないので返金ではなく取消だ。
    @Operation(summary = "入金前に取り消す")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"message\":\"…\",\"orderStatus\":\"CANCELED\"}")))
    @ApiResponse(responseCode = "400", description = "取り消せない状態、または他人の注文")
    @PostMapping("/payment/bank-transfer/cancel")
    @AdminAudited(action = "BANK_TRANSFER_CANCEL", target = "#request?.trackingId")
    public ResponseEntity<?> cancelBankTransfer(
            @RequestBody com.project.common.dto.request.BankTransferRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId,
            @RequestHeader(value = "User-Role", required = false) String userRole) {
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new MessageResponse("로그인이 필요합니다."));
        }
        if (request == null || request.getTrackingId() == null || request.getTrackingId().isBlank()) {
            return ResponseEntity.badRequest().body(new MessageResponse("trackingId 가 필요합니다."));
        }
        try {
            Order canceled = bankTransferService.cancel(request.getTrackingId(), userId, InternalCallGuard.isAdmin(userRole));
            Map<String, Object> body = new HashMap<>();
            body.put("message", "주문이 취소되었습니다.");
            body.put("orderStatus", canceled.getOrderStatus());
            return ResponseEntity.ok(body);
        } catch (DomainException e) {
            log.warn("입금 전 취소 거절: {}", e.getMessage());
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        }
    }

    /**
     * 🔒 입금 확인 — 관리자만. 카드 결제 확인과 같은 무게다: 재고가 나가고 매출이 잡힌다.
     * 금액은 받지 않는다 — 청구액과 다르게 왔으면 확인하지 말고 고객에게 연락한다.
     *
     * <p>[JA] 🔒 入金確認 — 管理者だけ。カード決済の確認と同じ重さだ: 在庫が出て売上が計上される。
     * 金額は受け取らない — 請求額と違って届いたなら確認せず顧客に連絡する。
     */
    @PostMapping("/admin/deposit-confirmed")
    @AdminAudited(action = "DEPOSIT_CONFIRMED", recentLogin = true, target = "#request?.trackingId")
    public ResponseEntity<?> depositConfirmed(
            @RequestBody com.project.common.dto.request.BankTransferRequest request,
            @RequestHeader(value = "User-Role", required = false) String userRole) {
        if (!InternalCallGuard.isAdmin(userRole)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new MessageResponse("관리자만 처리할 수 있습니다."));
        }
        if (request == null || request.getTrackingId() == null || request.getTrackingId().isBlank()) {
            return ResponseEntity.badRequest().body(new MessageResponse("trackingId 가 필요합니다."));
        }
        try {
            Order confirmed = bankTransferService.confirmDeposit(request.getTrackingId(), request.getDepositReference());
            Map<String, Object> body = new HashMap<>();
            body.put("message", "입금을 확인했습니다. 결제 반영은 잠시 뒤 완료됩니다.");
            body.put("orderStatus", confirmed.getOrderStatus());
            body.put("providerPaymentId", confirmed.getProviderPaymentId());
            return ResponseEntity.ok(body);
        } catch (DomainException e) {
            log.warn("입금 확인 거절: {}", e.getMessage());
            return ResponseEntity.badRequest().body(new MessageResponse(ClientMessage.of(e)));
        } catch (RuntimeException e) {
            log.error("입금 확인 실패: trackingId={}", request.getTrackingId(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse("입금 확인을 처리하지 못했습니다. 잠시 후 다시 시도해 주세요."));
        }
    }

    @Operation(summary = "PayPal 決済を反映する",
            description = "ブラウザーの報告は信じず、サーバーが PayPal に状態と金額を照会してから反映する。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = MessageResponse.class)))
    @ApiResponse(responseCode = "400", description = "確認できない決済、または金額の不一致")
    @PostMapping("/payment/paypal")
    public ResponseEntity<?> persistPaypalPayment(@RequestBody PaypalPaymentRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

        // 🔒 요청자는 게이트웨이가 검증한 헤더에서만 온다. 본문의 userId 를 쓰면
        //    남의 주문에 결제를 붙일 수 있다.
        // [JA] 要求者はゲートウェイが検証したヘッダからだけ来る。本文の userId を使うと他人の注文に決済を付けられる。
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }

        try {
            orderService.recordPayment(request.getTrackingId(), PaymentProvider.PAYPAL,
                    request.getPaypalOrderId(), userId);

            return new ResponseEntity<>(new MessageResponse("payment completed"), HttpStatus.OK);

        } catch (RuntimeException e) {
            log.warn("PayPal 결제 반영 실패: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(StatusMessages.PAYMENT_TRANSACTION_FAILED + ": " + ClientMessage.of(e)));

        }

    }

    /**
     * 합성 고객 여정의 결제 확인(docs/133 §5-2) — 바깥 제공자가 없고 돈이 움직이지 않는다. 결제 참조는 서버가 만든다.
     *
     * <p>합성 손님({@code User-Synthetic} — 게이트웨이가 검증한 토큰에서만 온다)이 아니면 404 다: 진짜 손님에게는 없는 경로다.
     * 주문이 합성 주문인지 · 요청자의 것인지는 {@code recordPayment} 의 공통 규칙이 본다.
     * [JA] 合成顧客の旅の決済確認 — 外部の提供者がなくお金は動かない。合成顧客でなければ 404(本物の顧客には無い経路)。
     */
    @PostMapping("/payment/synthetic/confirm")
    public ResponseEntity<?> confirmSyntheticPayment(@RequestBody PaypalPaymentRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId,
            @RequestHeader(value = com.project.common.synthetic.SyntheticJourney.USER_HEADER, required = false) String synthetic) {

        if (!com.project.common.synthetic.SyntheticJourney.isSyntheticCaller(synthetic)) {
            return ResponseEntity.notFound().build();
        }
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }
        try {
            orderService.recordPayment(request.getTrackingId(), PaymentProvider.SYNTHETIC,
                    com.project.order_service.payment.synthetic.SyntheticPayments.referenceFor(request.getTrackingId()), userId);
            return new ResponseEntity<>(new MessageResponse("payment completed"), HttpStatus.OK);
        } catch (RuntimeException e) {
            log.warn("합성 결제 반영 실패: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(StatusMessages.PAYMENT_TRANSACTION_FAILED + ": " + ClientMessage.of(e)));
        }
    }

    /**
     * Stripe 결제 페이지를 연다.
     *
     * <p>브라우저는 응답의 {@code url} 로 이동하기만 한다. <b>금액은 서버가 정한다</b> —
     * 요청 본문에는 어느 주문인지 말고는 아무것도 없다.
     *
     * <p>[JA] Stripe の決済ページを開く。
     * ブラウザは応答の {@code url} に移動するだけだ。<b>金額はサーバーが決める</b> — リクエスト本文にはどの注文か以外は何もない。
     */
    @Operation(summary = "Stripe の決済ページを開く",
            description = "応答の url へ移動する。金額はサーバーが決める。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"url\":\"https://checkout.stripe.com/…\",\"sessionId\":\"cs_…\"}")))
    @ApiResponse(responseCode = "400", description = "決済を始められない状態")
    @ApiResponse(responseCode = "500", description = "予期しない失敗")
    @ApiResponse(responseCode = "503", description = "この環境では Stripe が無効")
    @PostMapping("/payment/stripe/session")
    public ResponseEntity<?> createStripeSession(@RequestBody PaypalPaymentRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }
        if (stripePaymentService == null) {
            // stripe.enabled=false 인 환경이다. 500 이 아니라 "지원하지 않는다" 가 맞다.
            // [JA] stripe.enabled=false の環境だ。500 ではなく「サポートしていない」が正しい。
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new MessageResponse("Stripe 결제가 설정되지 않았습니다."));
        }

        try {
            CheckoutSession session =
                    stripePaymentService.startCheckout(request.getTrackingId(), userId);

            Map<String, String> data = new HashMap<>();
            data.put("url", session.redirectUrl());
            data.put("sessionId", session.sessionId());
            return new ResponseEntity<>(data, HttpStatus.OK);

        } catch (DomainException e) {
            log.warn("Stripe 세션 생성 거절: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(ClientMessage.of(e)));
        } catch (RuntimeException e) {
            log.error("Stripe 세션 생성 실패(예상치 못한 오류)", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse("결제를 시작하지 못했습니다. 잠시 후 다시 시도해 주세요."));
        }
    }

    /**
     * Stripe 결제 후 브라우저가 돌아왔다.
     *
     * <p>브라우저가 보고하는 것은 세션 id 하나뿐이고 그마저 믿지 않는다 — 서버가 그 세션을
     * Stripe 에 조회해 금액까지 대조한다.
     *
     * <p>웹훅과 <b>겹쳐서 도착하는 것이 정상</b>이다. 반영은 멱등하다.
     *
     * <p>[JA] Stripe 決済後にブラウザが戻ってきた。
     * ブラウザが報告するのはセッション id 1 つだけで、それすら信じない — サーバーがそのセッションを Stripe に照会し金額まで照合する。
     * Webhook と <b>重なって届くのが正常</b> だ。反映は冪等だ。
     */
    @Operation(summary = "Stripe 決済を反映する",
            description = "Stripe から戻ったときに呼ぶ。ウェブフックと重なってもよい(冪等)。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = MessageResponse.class)))
    @ApiResponse(responseCode = "400", description = "確認できない決済、または金額の不一致")
    @ApiResponse(responseCode = "503", description = "この環境では Stripe が無効")
    @PostMapping("/payment/stripe/confirm")
    public ResponseEntity<?> confirmStripePayment(@RequestBody PaypalPaymentRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }
        if (stripePaymentService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new MessageResponse("Stripe 결제가 설정되지 않았습니다."));
        }

        try {
            stripePaymentService.confirmReturn(request.getTrackingId(),
                    request.getProviderPaymentId(), userId);
            return new ResponseEntity<>(new MessageResponse("payment completed"), HttpStatus.OK);

        } catch (RuntimeException e) {
            log.warn("Stripe 결제 반영 실패: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(StatusMessages.PAYMENT_TRANSACTION_FAILED + ": " + ClientMessage.of(e)));
        }
    }

    /**
     * 포트원 결제 확인 — 브라우저의 결제창이 닫히고 콜백이 왔다.
     *
     * <p>포트원은 <b>브라우저가 결제창을 연다</b>(Stripe Checkout 과 달리 서버가 세션을
     * 만들지 않는다). 그래서 시작 엔드포인트가 없고 확인만 있다 — PayPal 과 같은 모양이다.
     *
     * <p>[JA] PortOne の決済確認 — ブラウザの決済画面が閉じてコールバックが来た。
     * PortOne は <b>ブラウザが決済画面を開く</b>(Stripe Checkout と違いサーバーがセッションを作らない)。そのため開始エンドポイントがなく
     * 確認だけがある — PayPal と同じ形だ。
     */
    @Operation(summary = "PortOne 決済を反映する",
            description = "仮想口座のときは orderStatus が UNPAID(入金待ち)。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"message\":\"…\",\"orderStatus\":\"PAID\"}")))
    @ApiResponse(responseCode = "400", description = "確認できない決済、または金額の不一致")
    @ApiResponse(responseCode = "503", description = "この環境では PortOne が無効")
    @PostMapping("/payment/portone/confirm")
    public ResponseEntity<?> confirmPortOnePayment(@RequestBody PaypalPaymentRequest request,
            @RequestHeader(value = "User-Id", required = false) Long userId) {

        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new MessageResponse("로그인이 필요합니다."));
        }
        if (portOnePaymentService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new MessageResponse("포트원 결제가 설정되지 않았습니다."));
        }

        try {
            var outcome = portOnePaymentService.confirmReturn(request.getTrackingId(),
                    request.getProviderPaymentId(), userId);
            Map<String, Object> body = new HashMap<>();
            if (outcome == com.project.order_service.service.PortOnePaymentService.Outcome.VIRTUAL_ACCOUNT_ISSUED) {
                body.put("message", "가상계좌가 발급되었습니다. 기한 안에 입금해 주세요.");
                body.put("orderStatus", "UNPAID");
            } else {
                body.put("message", "payment completed");
                body.put("orderStatus", "PAID");
            }
            return ResponseEntity.ok(body);

        } catch (RuntimeException e) {
            log.warn("포트원 결제 반영 실패: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse(StatusMessages.PAYMENT_TRANSACTION_FAILED + ": " + ClientMessage.of(e)));
        }
    }

    /**
     * 포트원 웹훅 — <b>인증 없이 열린 경로</b>.
     *
     * <h3>⚠️ 포트원 V1 웹훅에는 서명이 없다</h3>
     *
     * <p>Stripe 와 달리 발신자를 증명할 서명이 없다. 그래서 <b>본문을 단서로만 쓴다</b> —
     * {@code imp_uid} 하나만 취하고 금액·상태·주문 참조는 전부 버린 뒤 포트원 API 에 다시
     * 물어본다. 자세한 근거는 {@code PortOnePaymentService} 주석에 있다.
     *
     * <p>가상계좌처럼 <b>결제가 며칠 뒤에 완료되는</b> 수단에서는 이 경로가 유일하다 —
     * 복귀 콜백이 아예 없기 때문이다.
     *
     * <p>[JA] PortOne の Webhook — <b>認証なしで開いた経路</b>。
     * ⚠️ PortOne V1 の Webhook には署名がない: Stripe と違い送信者を証明する署名がない。そこで <b>本文を手がかりとしてだけ使う</b> —
     * {@code imp_uid} 1 つだけを取り、金額・状態・注文参照はすべて捨てた後 PortOne API に問い直す。詳しい根拠は {@code PortOnePaymentService} のコメントにある。
     * 仮想口座のように <b>決済が数日後に完了する</b> 手段ではこの経路が唯一だ — 戻りのコールバックがまったくないからだ。
     */
    /**
     * 포트원 웹훅. V2 는 Standard Webhooks 헤더 셋으로 서명을 보낸다 — V1 은 없다.
     * 헤더가 없어도 받아들이고, 서명 검증 여부는 서비스가 버전에 따라 정한다.
     *
     * <p>[JA] PortOne の Webhook。V2 は Standard Webhooks のヘッダー 3 つで署名を送る — V1 にはない。
     * ヘッダーがなくても受け入れ、署名検証の有無はサービスがバージョンに応じて決める。
     */
    @Operation(summary = "PortOne のウェブフック",
            description = "決済会社が呼ぶ。本文は手がかりとしてだけ使い、状態と金額は PortOne に照会する。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content)
    @ApiResponse(responseCode = "400", description = "受け付けられない通知(再送しても同じ)", content = @Content)
    @ApiResponse(responseCode = "500", description = "一時的な失敗(再送してほしい)", content = @Content)
    @ApiResponse(responseCode = "503", description = "この環境では無効", content = @Content)
    @PostMapping("/payment/portone/webhook")
    public ResponseEntity<?> portOneWebhook(@RequestBody String payload,
            @RequestHeader(value = "webhook-id", required = false) String webhookId,
            @RequestHeader(value = "webhook-timestamp", required = false) String webhookTimestamp,
            @RequestHeader(value = "webhook-signature", required = false) String webhookSignature) {

        if (portOnePaymentService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }

        try {
            portOnePaymentService.handleWebhook(payload, webhookId, webhookTimestamp, webhookSignature);
            return ResponseEntity.ok().build();

        } catch (DomainException e) {
            // 다시 보내도 같은 결과일 것들이다 — 재시도를 유도하지 않는다.
            // [JA] 送り直しても同じ結果になるものだ — リトライを誘導しない。
            log.warn("포트원 웹훅 거절: {}", e.getMessage());
            return ResponseEntity.badRequest().build();

        } catch (RuntimeException e) {
            log.error("포트원 웹훅 처리 실패(예상치 못한 오류)", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    /**
     * Stripe 웹훅 — <b>인증 없이 열린 경로</b>.
     *
     * <h3>🔒 신원은 서명이 증명한다</h3>
     *
     * <p>Stripe 는 우리 토큰을 가질 수 없으므로 이 경로에 인증을 걸 수 없다. 대신
     * {@code Stripe-Signature} 헤더를 <b>웹훅 비밀키로 검증</b>한다 — 그것만이 "정말
     * Stripe 가 보냈는가" 의 답이다. 검증을 건너뛰면 이 URL 에 JSON 을 POST 하는 것만으로
     * 결제가 조작된다.
     *
     * <p>⚠️ 본문을 {@code String} 으로 받는 것은 <b>서명 때문</b>이다. JSON 으로 파싱했다
     * 다시 직렬화하면 공백·키 순서가 달라져 서명이 깨진다.
     *
     * <p>실패해도 상세를 응답에 담지 않는다 — 인증 없는 경로라 오류 문구 자체가 탐색
     * 단서가 된다. 원인은 로그에 남긴다.
     *
     * <p>[JA] Stripe の Webhook — <b>認証なしで開いた経路</b>。
     * 🔒 身元は署名が証明する: Stripe は私たちのトークンを持てないので、この経路に認証をかけられない。代わりに
     * {@code Stripe-Signature} ヘッダーを <b>Webhook の秘密鍵で検証</b> する — それだけが「本当に Stripe が送ったか」の答えだ。
     * 検証を飛ばすとこの URL に JSON を POST するだけで決済が改ざんされる。
     * ⚠️ 本文を {@code String} で受けるのは <b>署名のため</b> だ。JSON にパースしてから再シリアライズすると空白・キーの順序が変わり署名が壊れる。
     * 失敗しても詳細を応答に入れない — 認証のない経路なのでエラー文言自体が探索の手がかりになる。原因はログに残す。
     */
    @Autowired(required = false)
    com.project.order_service.payment.PaypalWebhookService paypalWebhookService;

    /**
     * PayPal 웹훅(5단계 14) — 콘솔 환불 · 차지백 · 분쟁. 인증 없는 공개 경로(게이트웨이 order-service-paypal-webhook)라 상세를 응답에 담지
     * 않는다. {@code PAYPAL_WEBHOOK_ID} 가 비면 503(받지 않는다). 서명 · 본문이 틀리면 400(다시 보내도 같다), 우리 쪽 일시 실패는 500
     * (PayPal 이 다시 보낸다). 본문은 String — 서명 확인에 받은 그대로 넘긴다.
     * [JA] PayPal のウェブフック。webhook-id が空なら 503、署名 · 本文の誤りは 400、こちらの一時的失敗は 500(PayPal が再送)。
     */
    @Operation(summary = "PayPal のウェブフック",
            description = "決済会社が呼ぶ。署名を確認してから処理する。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content)
    @ApiResponse(responseCode = "400", description = "署名または本文の誤り(再送しても同じ)", content = @Content)
    @ApiResponse(responseCode = "500", description = "一時的な失敗(再送してほしい)", content = @Content)
    @ApiResponse(responseCode = "503", description = "この環境では無効", content = @Content)
    @PostMapping("/payment/paypal/webhook")
    public ResponseEntity<?> paypalWebhook(@RequestBody String payload,
            @RequestHeader org.springframework.http.HttpHeaders headers) {
        if (paypalWebhookService == null || !paypalWebhookService.enabled()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        java.util.Map<String, String> h = new java.util.HashMap<>();
        for (String name : com.project.order_service.payment.HttpPaypalOrderVerifier.WEBHOOK_HEADERS) {
            String v = headers.getFirst(name);
            if (v != null) {
                h.put(name, v);
            }
        }
        try {
            paypalWebhookService.handle(payload, h);
            return ResponseEntity.ok().build();
        } catch (com.project.order_service.payment.PaypalWebhookService.Rejected e) {
            log.warn("PayPal 웹훅 거절: {}", e.getMessage());
            return ResponseEntity.badRequest().build();
        } catch (RuntimeException e) {
            log.error("PayPal 웹훅 처리 실패(예상치 못한 오류 — PayPal 이 다시 보낸다)", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @Operation(summary = "Stripe のウェブフック",
            description = "決済会社が呼ぶ。Stripe-Signature を確認してから処理する。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content)
    @ApiResponse(responseCode = "400", description = "署名または本文の誤り(再送しても同じ)", content = @Content)
    @ApiResponse(responseCode = "500", description = "一時的な失敗(再送してほしい)", content = @Content)
    @ApiResponse(responseCode = "503", description = "この環境では無効", content = @Content)
    @PostMapping("/payment/stripe/webhook")
    public ResponseEntity<?> stripeWebhook(@RequestBody String payload,
            @RequestHeader(value = "Stripe-Signature", required = false) String signature) {

        if (stripePaymentService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }

        try {
            stripePaymentService.handleWebhook(payload, signature);
            // 200 을 돌려줘야 Stripe 가 재시도를 멈춘다.
            // [JA] 200 を返して初めて Stripe がリトライを止める。
            return ResponseEntity.ok().build();

        } catch (DomainException e) {
            // 서명 불일치·알 수 없는 주문 등. 400 이면 Stripe 가 재시도하지 않는다 —
            // 다시 보내도 같은 결과일 것들이다.
            // [JA] 署名不一致・不明な注文など。400 なら Stripe はリトライしない —
            //      送り直しても同じ結果になるものだ。
            log.warn("Stripe 웹훅 거절: {}", e.getMessage());
            return ResponseEntity.badRequest().build();

        } catch (RuntimeException e) {
            // 우리 쪽 일시적 실패다. 500 을 주면 Stripe 가 재시도한다 — 그게 맞다.
            // [JA] こちら側の一時的な失敗だ。500 を返すと Stripe がリトライする — それが正しい。
            log.error("Stripe 웹훅 처리 실패(예상치 못한 오류)", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    /**
     * 고객별 구매 집계 — 등급 배치가 부른다.
     *
     * <p>🔒 게이트웨이를 지난 요청에는 신원 헤더가 붙는다 — <b>헤더가 있다 = 외부에서 온
     * 요청</b>이고, 그때는 관리자만 허용한다. 서비스 간 Feign 호출은 게이트웨이를 거치지
     * 않아 헤더가 없다. 판정은 {@link InternalCallGuard} 가 한다.
     *
     * <p>⚠️ {@code User-Role} <b>하나만</b> 보면 안 된다. 게이트웨이는 토큰에서 뽑은 값이
     * 있을 때만 그 헤더를 붙이므로, role 클레임이 없는 토큰은 헤더 없이 도착해
     * "내부 호출" 로 통과한다. 세 헤더 중 하나라도 있으면 외부로 본다.
     *
     * <p>이 규칙이 없으면 로그인한 아무나 <b>전 고객의 결제 금액</b>을 페이지 단위로 긁어갈
     * 수 있다. 개별 주문 조회에는 소유권 검사가 있지만 집계에는 "내 것" 이라는 개념이 없어서,
     * 여기서 막지 않으면 막을 곳이 없다.
     *
     * <p>커서 방식이다. 응답의 마지막 {@code customerId} 를 다음 호출의 {@code afterCustomerId}
     * 로 넘긴다. <b>끝은 빈 응답으로만 판정한다</b> — 여기에는 응답 하나의 크기 상한
     * ({@code PurchaseStatsService.MAX_BATCH})이 있어서, 그보다 큰 {@code size} 를 요청하면
     * 말없이 잘라서 돌려준다. 덜 찬 응답을 끝으로 읽으면 아직 보지 않은 고객이 통째로
     * 누락된다.
     *
     * <p>[JA] 顧客別の購入集計 — 等級バッチが呼ぶ。
     * 🔒 ゲートウェイを通ったリクエストには身元ヘッダーが付く — <b>ヘッダーがある = 外部から来たリクエスト</b> で、そのときは管理者だけ許可する。
     * サービス間の Feign 呼び出しはゲートウェイを通らないのでヘッダーがない。判定は {@link InternalCallGuard} が行う。
     * ⚠️ {@code User-Role} <b>1 つだけ</b> を見てはならない。ゲートウェイはトークンから抜いた値があるときだけそのヘッダーを付けるので、
     * role クレームのないトークンはヘッダーなしで届き「内部呼び出し」として通過する。3 つのヘッダーのうち 1 つでもあれば外部とみなす。
     * この規則がなければログインした誰でも <b>全顧客の決済金額</b> をページ単位で抜き取れる。個別の注文照会には所有権チェックがあるが、
     * 集計には「自分のもの」という概念がないので、ここで防がなければ防ぐ場所がない。
     * カーソル方式だ。応答の最後の {@code customerId} を次の呼び出しの {@code afterCustomerId} に渡す。<b>終わりは空の応答でだけ判定する</b>
     * — ここには応答 1 つのサイズ上限({@code PurchaseStatsService.MAX_BATCH})があり、それより大きい {@code size} を要求すると
     * 黙って切って返す。満たない応答を終わりと読むと、まだ見ていない顧客が丸ごと漏れる。
     */
    @GetMapping("/internal/purchase-stats")
    ResponseEntity<?> purchaseStats(
            @RequestParam(value = "months", required = false) Integer months,
            @RequestParam(value = "afterCustomerId", required = false) Long afterCustomerId,
            @RequestParam(value = "size", required = false) Integer size,
            @RequestHeader(value = "User-Role", required = false) String callerRole,
            @RequestHeader(value = "User-Email", required = false) String callerEmail,
            @RequestHeader(value = "User-Id", required = false) String callerId) {

        // 헤더 하나만 보면 role 클레임이 없는 토큰이 "내부 호출" 로 통과한다
        // (InternalCallGuard 주석 참조).
        // [JA] ヘッダー 1 つだけを見ると role クレームのないトークンが「内部呼び出し」として通過する
        //      (InternalCallGuard のコメント参照)。
        if (!InternalCallGuard.allowed(callerRole, callerEmail, callerId)) {
            log.warn("외부에서 구매 집계 조회 시도를 차단");
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new MessageResponse("접근할 수 없습니다."));
        }

        return ResponseEntity.ok(Map.of("stats", purchaseStatsService.recentStats(months, afterCustomerId, size)));
    }

    /**
     * 배송 서비스가 배송을 만들 때 읽는 주문의 단면 — 수취인·주소·품목.
     *
     * <p>결제 완료 이벤트에는 주소가 없다 — delivery-service 는 주소를 이 엔드포인트에서 읽는다
     * (docs/25 §11).
     *
     * <p>🔒 구매 집계와 같은 규칙이다 — 게이트웨이 신원 헤더가 있으면 외부 요청이고 그때는
     * 관리자만. 주소와 연락처가 들어 있으니 개별 주문 조회보다 가벼운 데이터가 아니다.
     * 금액은 싣지 않는다.
     *
     * <p>[JA] 配送サービスが配送を作るときに読む注文の断面 — 受取人・住所・品目。
     * 決済完了イベントには住所がない。以前の delivery-service はイベントから住所を探して見つからず例外を投げ、
     * <b>すべての決済が DLT に行き配送は 1 件もできなかった</b>(docs/25 §11)。このエンドポイントがその空白を埋める。
     * 🔒 購入集計と同じ規則だ — ゲートウェイの身元ヘッダーがあれば外部リクエストで、そのときは管理者だけ。
     * 住所と連絡先が入っているので個別の注文照会より軽いデータではない。金額は載せない。
     */
    @GetMapping("/internal/orders/{orderId}/shipping")
    ResponseEntity<?> shippingInfo(
            @PathVariable("orderId") Long orderId,
            @RequestHeader(value = "User-Role", required = false) String callerRole,
            @RequestHeader(value = "User-Email", required = false) String callerEmail,
            @RequestHeader(value = "User-Id", required = false) String callerId) {

        if (!InternalCallGuard.allowed(callerRole, callerEmail, callerId)) {
            log.warn("외부에서 배송 정보 조회 시도를 차단: orderId={}", orderId);
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new MessageResponse("접근할 수 없습니다."));
        }

        return orderShippingInfoService.find(orderId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(new MessageResponse("주문을 찾을 수 없습니다.")));
    }


    /**
     * 이 고객이 이 상품을 받았는가(배송 완료·구매 확정) — user-service 가 리뷰를 받기 전에 묻는다(docs/57 §13).
     *
     * <p>🔒 구매 집계와 같은 규칙 — 게이트웨이 신원 헤더가 있으면 외부 요청이고 그때는 관리자만. 밖에서 열려 있으면 남의 구매
     * 이력을 상품 단위로 캐낼 수 있다.
     *
     * <p>[JA] この顧客がこの商品を受け取ったか(配送完了・購入確定) — user-service がレビューを受け付ける前に尋ねる(docs/57 §13)。
     * 🔒 購入集計と同じ規則 — ゲートウェイの身元ヘッダーがあれば外部リクエストで、そのときは管理者だけ。外から開いていると他人の購入
     * 履歴を商品単位で探り出せる。
     */
    @GetMapping("/internal/purchased")
    ResponseEntity<?> purchased(
            @RequestParam("customerId") Long customerId,
            @RequestParam("productId") Long productId,
            @RequestHeader(value = "User-Role", required = false) String callerRole,
            @RequestHeader(value = "User-Email", required = false) String callerEmail,
            @RequestHeader(value = "User-Id", required = false) String callerId) {

        if (!InternalCallGuard.allowed(callerRole, callerEmail, callerId)) {
            log.warn("외부에서 구매 여부 조회 시도를 차단");
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(new MessageResponse("접근할 수 없습니다."));
        }
        return ResponseEntity.ok(Map.of("purchased", orderProductRepository.hasReceived(customerId, productId)));
    }
}
