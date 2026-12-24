package com.project.gatewayserver.filter;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;

import io.jsonwebtoken.Jwts;
import reactor.core.publisher.Mono;

/**
 * 매일 합성 고객 여정(docs/133 §5-1) — {@code User-Synthetic} 은 검증된 토큰의 {@code synthetic} 클레임에서만 생긴다.
 * [JA] 毎日の合成顧客ジャーニー — User-Synthetic は検証済みトークンの synthetic クレームからだけ生まれる。
 *
 * <p>이 머리가 합성 결제 · 합성 상품 · 모의 송장의 근거다. 손님이 보낸 값이 하위로 가면 누구나 합성 결제로 물건을 받는다.
 * [JA] このヘッダーが合成決済 · 合成商品 · 模擬送り状の根拠。客が送った値が下位へ行けば誰でも合成決済で品物を受け取れる。
 */
@DisplayName("합성 고객 — 게이트웨이의 User-Synthetic")
class SyntheticHeaderTest {

    private static final String SECRET = "gateway-test-secret-gateway-test-secret-01";

    private static String token(Boolean synthetic) {
        var b = Jwts.builder().subject("journey-01@synthetic.invalid").claim("uid", 9001L).claim("role", "ROLE_USER")
                .claim("tokenType", "access");
        if (synthetic != null) {
            b.claim("synthetic", synthetic);
        }
        return b.issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256")).compact();
    }

    private static String forwarded(Boolean synthetic, String spoofed) {
        JwtAuthorizationGatewayFilterFactory factory = new JwtAuthorizationGatewayFilterFactory();
        ReflectionTestUtils.setField(factory, "secretKey", SECRET);
        GatewayFilter filter = factory.apply(new JwtAuthorizationGatewayFilterFactory.Config());
        var req = MockServerHttpRequest.post("https://gw/api/order/create").header("Authorization", "Bearer " + token(synthetic));
        if (spoofed != null) {
            req.header("User-Synthetic", spoofed);
        }
        MockServerWebExchange exchange = MockServerWebExchange.from(req);
        AtomicReference<String> seen = new AtomicReference<>("<none>");
        filter.filter(exchange, e -> {
            seen.set(e.getRequest().getHeaders().getFirst("User-Synthetic"));
            return Mono.empty();
        }).block(Duration.ofSeconds(5));
        return seen.get();
    }

    @Test
    @DisplayName("🔴 synthetic 클레임이 있는 토큰만 User-Synthetic: true")
    void onlyVerifiedClaim() {
        assertThat(forwarded(true, null)).isEqualTo("true");
        assertThat(forwarded(null, null)).isNull();
        assertThat(forwarded(false, null)).isNull();
    }

    @Test
    @DisplayName("🔴 손님이 보낸 User-Synthetic 은 지운다 — 두 필터 모두")
    void spoofedHeaderIsRemoved() {
        assertThat(forwarded(null, "true")).as("보통 토큰 + 위조 머리").isNull();
        assertThat(IdentityHeaderScrubFilter.IDENTITY_HEADERS).contains(JwtAuthorizationGatewayFilterFactory.SYNTHETIC_HEADER);
    }
}
