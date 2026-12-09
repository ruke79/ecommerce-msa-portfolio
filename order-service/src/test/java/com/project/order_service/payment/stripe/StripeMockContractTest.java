package com.project.order_service.payment.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.common.constants.PaymentProvider;
import com.project.order_service.model.Order;
import com.project.order_service.payment.CheckoutSession;
import com.project.order_service.payment.PaymentVerificationException;
import com.project.order_service.payment.RefundResult;
import com.project.order_service.payment.VerifiedPayment;

/**
 * 결제 부하 시험의 Stripe 모의 서버(ops/pg-mock — WireMock, docs/109 §1 ①)가 <b>우리 실제 Stripe 연결 코드</b>와 맞물리는가.
 *
 * <p>실습에서는 order-service 의 {@code STRIPE_API_BASE_URL} 만 이 모의 서버로 돌린다 — 운영 코드는 그대로다. 그래서 저장소의 매핑
 * 파일을 그대로 올린 WireMock 에 {@link StripeCheckoutGateway} 를 붙여 본다: 세션 만들기 → 조회(결제됨 · 금액 · 주문 참조가 주문과 같은가 —
 * recordPayment 가 대조한다) → 환불 → 웹훅 경로의 주문 참조 읽기. 모의 서버는 상태가 없다 — 세션 id 에 금액 · 통화 · 주문 참조를 싣는다.
 * live 키(sk_live_)에는 답하지 않는다 — 실습 설정이 실수로 운영 키를 써도 모의 서버가 결제를 '성공' 시키지 않는다.
 *
 * <p>[JA] 決済負荷試験の Stripe モック(WireMock)が当方の実際の Stripe 接続コードと噛み合うか。リポジトリのマッピングをそのまま載せた
 *      WireMock にゲートウェイをつなぐ。モックは状態を持たない — セッション id に金額 · 通貨 · 注文参照を載せる。live キーには応答しない。
 */
@Tag("containers")
@Testcontainers
@DisplayName("Stripe 모의 서버(ops/pg-mock) ↔ 실제 StripeCheckoutGateway — 결제 부하 시험의 전제 (docs/109 §1 ①)")
class StripeMockContractTest {

    private static Path mappings() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("settings.gradle"))) {
            p = p.getParent();
        }
        if (p == null) {
            throw new IllegalStateException("저장소 루트(settings.gradle)를 찾지 못했다");
        }
        return p.resolve("ops/pg-mock/mappings");
    }

    /** ops/53 paymock on slow 가 함께 싣는 실패 흉내 매핑 — 같은 mappings 폴더에 놓인다. */
    // [JA] ops/53 paymock on slow が一緒に載せる障害模倣マッピング — 同じ mappings フォルダに置かれる。
    private static Path slowMapping() {
        return mappings().resolveSibling("faults").resolve("stripe-get-session-slow.json");
    }

    @Container
    static GenericContainer<?> mock = new GenericContainer<>(DockerImageName.parse("wiremock/wiremock:3.9.1"))
            .withFileSystemBind(mappings().toString(), "/home/wiremock/mappings", BindMode.READ_ONLY)
            .withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/__admin/mappings").forPort(8080).withStartupTimeout(Duration.ofMinutes(2)));

    private static StripeCheckoutGateway gateway(String key, String currency) {
        RestClient http = RestClient.builder().baseUrl("http://" + mock.getHost() + ":" + mock.getMappedPort(8080)).build();
        return new StripeCheckoutGateway(http, key, currency);
    }

    private static StripeCheckoutGateway gateway(String key, String currency, int readTimeoutMs) {
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setReadTimeout(readTimeoutMs);
        RestClient http = RestClient.builder().baseUrl("http://" + mock.getHost() + ":" + mock.getMappedPort(8080))
                .requestFactory(factory).build();
        return new StripeCheckoutGateway(http, key, currency);
    }

    private static Order order(String currency, String amount) {
        return Order.builder().orderId(4242L).trackingId(UUID.randomUUID().toString())
                .currency(currency).chargedAmount(new BigDecimal(amount)).total(new BigDecimal(amount)).build();
    }

    @Test
    @DisplayName("세션 → 조회는 결제됨 · 같은 금액 · 같은 주문 참조(JPY · USD 소수) → 환불은 요청 금액 그대로 · 웹훅 경로의 주문 참조")
    void checkoutVerifyRefundRoundTrip() {
        StripeCheckoutGateway jpy = gateway("sk_test_loadmock", "JPY");
        Order o = order("JPY", "1500");
        CheckoutSession s = jpy.startCheckout(o, "https://shop.lab/order/4242?stripe=success&session_id={CHECKOUT_SESSION_ID}",
                "https://shop.lab/order/4242?stripe=canceled");
        assertThat(s.sessionId()).startsWith("cs_mock_1500_jpy_");
        assertThat(s.redirectUrl()).startsWith("https://checkout.mock.invalid/");

        VerifiedPayment v = jpy.verify(s.sessionId());
        assertThat(v.provider()).isEqualTo(PaymentProvider.STRIPE);
        assertThat(v.completed()).isTrue();
        assertThat(v.amount()).isEqualByComparingTo("1500");
        assertThat(v.currency()).isEqualTo("JPY");
        assertThat(v.orderReference()).isEqualTo(o.getTrackingId());
        assertThat(jpy.trackingIdOf(s.sessionId())).isEqualTo(o.getTrackingId());

        RefundResult r = jpy.refund(s.sessionId(), new BigDecimal("500"), "JPY", "부하 시험", "k1");
        assertThat(r.accepted()).isTrue();
        assertThat(r.amount()).isEqualByComparingTo("500");
        assertThat(r.refundId()).startsWith("re_mock_");

        // 소수 통화 — 최소 단위(센트)로 오가고 되돌아온다
        // [JA] 小数通貨 — 最小単位(セント)でやり取りされ戻ってくる
        StripeCheckoutGateway usd = gateway("sk_test_loadmock", "USD");
        Order u = order("USD", "59.98");
        CheckoutSession su = usd.startCheckout(u, "https://shop.lab/r", "https://shop.lab/c");
        assertThat(su.sessionId()).startsWith("cs_mock_5998_usd_");
        assertThat(usd.verify(su.sessionId()).amount()).isEqualByComparingTo("59.98");
    }

    @Test
    @DisplayName("실패 흉내(paymock on slow) — 주문 참조 끝자리 0 ~ 3 의 세션 조회만 1초 넘게 늦다(읽기 상한에 걸려 결제 확인 실패), 나머지는 그대로")
    void slowMappingDelaysOnlyItsShare() throws Exception {
        // 실습은 같은 mappings 폴더에 놓고 기동 때 읽는다 — 여기서는 같은 파일을 관리 API 로 올린다
        // [JA] 実習は同じ mappings フォルダに置き起動時に読む — ここでは同じファイルを管理 API で登録する
        String json = Files.readString(slowMapping());
        var admin = java.net.http.HttpClient.newHttpClient();
        var res = admin.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                        "http://" + mock.getHost() + ":" + mock.getMappedPort(8080) + "/__admin/mappings"))
                .header("Content-Type", "application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString(json)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as(res.body()).isEqualTo(201);
        try {
            StripeCheckoutGateway impatient = gateway("sk_test_loadmock", "JPY", 800);
            Order slow = Order.builder().orderId(1L).trackingId(UUID.randomUUID().toString().substring(0, 35) + "2")
                    .currency("JPY").chargedAmount(new BigDecimal("700")).total(new BigDecimal("700")).build();
            Order fast = Order.builder().orderId(2L).trackingId(UUID.randomUUID().toString().substring(0, 35) + "b")
                    .currency("JPY").chargedAmount(new BigDecimal("700")).total(new BigDecimal("700")).build();
            String slowId = impatient.startCheckout(slow, "https://shop.lab/r", "https://shop.lab/c").sessionId();
            String fastId = impatient.startCheckout(fast, "https://shop.lab/r", "https://shop.lab/c").sessionId();
            assertThatThrownBy(() -> impatient.verify(slowId)).isInstanceOf(PaymentVerificationException.class);
            assertThat(impatient.verify(fastId).completed()).isTrue();
            // 기다려 주면 늦을 뿐 같은 답 — 다시 시도하면 지나간다(그때그때의 지연)
            // [JA] 待てば遅いだけで同じ答え — 再試行すれば通る(その都度の遅延)
            assertThat(gateway("sk_test_loadmock", "JPY", 9000).verify(slowId).amount()).isEqualByComparingTo("700");
        } finally {
            String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(res.body()).path("id").asText();
            admin.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                    "http://" + mock.getHost() + ":" + mock.getMappedPort(8080) + "/__admin/mappings/" + id)).DELETE().build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
        }
    }

    @Test
    @DisplayName("🔴 live 키(sk_live_)에는 답하지 않는다 — 실습 설정이 운영 키를 써도 모의 서버가 결제를 성공시키지 않는다")
    void refusesLiveKeys() {
        StripeCheckoutGateway live = gateway("sk_live_oops", "JPY");
        assertThatThrownBy(() -> live.startCheckout(order("JPY", "1500"), "https://shop.lab/r", "https://shop.lab/c"))
                .isInstanceOf(PaymentVerificationException.class);
        String id = gateway("sk_test_loadmock", "JPY").startCheckout(order("JPY", "1500"), "https://shop.lab/r", "https://shop.lab/c")
                .sessionId();
        assertThatThrownBy(() -> live.verify(id)).isInstanceOf(PaymentVerificationException.class);
    }
}
