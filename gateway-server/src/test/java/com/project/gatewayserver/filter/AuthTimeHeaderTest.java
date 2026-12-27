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
 * 로그인 시각 머리 — {@code User-Auth-Time} 은 검증된 토큰의 {@code auth_time} 에서만 생긴다(docs/141).
 *
 * <p>환불 · 입금 확인의 "최근 로그인" 근거다. 바깥 값이 하위로 가면 훔친 세션이 방금 로그인한 것처럼 보인다.
 * [JA] 返金 · 入金確認の「最近のログイン」の根拠。外の値が下位へ行けば、盗んだセッションが今ログインしたように見える。
 */
@DisplayName("관리자 최근 로그인 — 게이트웨이의 User-Auth-Time")
class AuthTimeHeaderTest {

    private static final String SECRET = "gateway-test-secret-gateway-test-secret-01";

    private static String forwarded(Object authTime, String spoofed) {
        var b = Jwts.builder().subject("a@example.com").claim("uid", 7L).claim("role", "ROLE_ADMIN").claim("tokenType", "access");
        if (authTime != null) {
            b.claim("auth_time", authTime);
        }
        String token = b.issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256")).compact();
        JwtAuthorizationGatewayFilterFactory factory = new JwtAuthorizationGatewayFilterFactory();
        ReflectionTestUtils.setField(factory, "secretKey", SECRET);
        GatewayFilter filter = factory.apply(new JwtAuthorizationGatewayFilterFactory.Config());
        var req = MockServerHttpRequest.post("https://gw/api/order/refund").header("Authorization", "Bearer " + token);
        if (spoofed != null) {
            req.header("User-Auth-Time", spoofed);
        }
        AtomicReference<java.util.List<String>> seen = new AtomicReference<>();
        filter.filter(MockServerWebExchange.from(req), e -> {
            seen.set(e.getRequest().getHeaders().getOrEmpty("User-Auth-Time"));
            return Mono.empty();
        }).block(Duration.ofSeconds(5));
        return String.join(",", seen.get());
    }

    @Test
    @DisplayName("🔴 토큰의 auth_time 을 옮긴다 — 없거나 숫자가 아니면 머리도 없다")
    void onlyVerifiedClaim() {
        assertThat(forwarded(1_800_000_000L, null)).isEqualTo("1800000000");
        assertThat(forwarded(null, null)).isEmpty();
        assertThat(forwarded("9999999999", null)).isEmpty();
    }

    @Test
    @DisplayName("🔴 바깥에서 온 값은 지운다 — 두 필터 모두")
    void spoofedHeaderIsRemoved() {
        assertThat(forwarded(100L, "9999999999")).isEqualTo("100");
        assertThat(forwarded(null, "9999999999")).isEmpty();
        assertThat(IdentityHeaderScrubFilter.IDENTITY_HEADERS).contains("User-Auth-Time");
    }
}
