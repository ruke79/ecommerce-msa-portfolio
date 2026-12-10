package com.project.gatewayserver.fallback;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.WebFluxTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.gateway.support.NotFoundException;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.WebFilter;

/**
 * 폴백을 HTTP 계층까지 — {@link FallbackControllerTest} 는 메서드를 직접 불러 예외 분기만 본다.
 * 여기서는 실제 요청으로 매핑 · 헤더 · 응답 형식을 본다(WebFlux 슬라이스 — 게이트웨이 라우트는 뜨지 않는다).
 * [JA] フォールバックを HTTP 層まで — 直接呼び出しのテストは例外の分岐だけ。ここでは実リクエストでマッピング · ヘッダー · 応答形式を見る。
 *
 * <p>폴백은 원래 요청의 메서드 그대로 {@code forward:/fallback} 된다 — 주문 생성(POST)이 끊겨도 이 경로로 온다.
 * 매핑을 {@code @GetMapping} 으로 좁히면 POST 폴백은 405 가 되어 원인 문구가 사라진다.
 * [JA] フォールバックは元のメソッドのまま forward される — @GetMapping に狭めると POST は 405 になり原因の文言が消える。
 */
@WebFluxTest(controllers = FallbackController.class)
@Import(FallbackControllerWebFluxTest.CauseFromHeader.class)
class FallbackControllerWebFluxTest {

    /** 시험용 — 머리 {@code X-Test-Cause} 의 원인을 서킷 브레이커 예외 속성에 심는다(라우트의 서킷 브레이커 필터 자리). */
    // [JA] テスト用 — ヘッダー {@code X-Test-Cause} の原因をサーキットブレーカー例外属性に入れる(ルートのサーキットブレーカーフィルターの代わり)。
    @TestConfiguration
    static class CauseFromHeader {
        @Bean
        WebFilter plantCircuitBreakerCause() {
            return (exchange, chain) -> {
                String cause = exchange.getRequest().getHeaders().getFirst("X-Test-Cause");
                if ("not-found".equals(cause)) {
                    exchange.getAttributes().put(ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR,
                            NotFoundException.create(true, "Unable to find instance for catalog-service"));
                } else if ("timeout".equals(cause)) {
                    exchange.getAttributes().put(ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR,
                            new java.util.concurrent.TimeoutException(
                                    "Did not observe any item or terminal signal within 1000ms in 'circuitBreaker'"));
                }
                return chain.filter(exchange);
            };
        }
    }

    @Autowired
    WebTestClient client;

    @Test
    @DisplayName("모든 메서드가 폴백에 닿는다 — 원래 요청의 메서드 그대로 forward 되므로 POST · PUT · DELETE · PATCH 도 503")
    void everyMethodReachesFallback() {
        for (HttpMethod method : new HttpMethod[] {
                HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE, HttpMethod.PATCH }) {
            client.method(method).uri("/fallback").exchange()
                    .expectStatus().isEqualTo(503);
        }
    }

    @Test
    @DisplayName("문구는 Accept-Language 를 따른다 · 본문은 text/plain UTF-8(한국어 · 일본어가 깨지지 않는다)")
    void messageFollowsAcceptLanguageInUtf8() {
        String ja = client.post().uri("/fallback").header("Accept-Language", "ja-JP,ja;q=0.9")
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectHeader().contentTypeCompatibleWith(new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8))
                .expectBody(String.class).returnResult().getResponseBody();
        assertThat(ja).isEqualTo("内部サーバーエラーが発生しました。管理者にお問い合わせください。");

        String ko = client.post().uri("/fallback").header("Accept-Language", "ko-KR")
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectBody(String.class).returnResult().getResponseBody();
        assertThat(ko).isEqualTo("내부 서버 오류가 발생했습니다. 관리자에게 문의해 주세요.");
    }

    @Test
    @DisplayName("인스턴스를 찾지 못함(NotFoundException)은 404 — 직접 부르는 시험에 없던 분기")
    void notFoundIs404() {
        client.get().uri("/fallback").header("X-Test-Cause", "not-found").header("Accept-Language", "ja")
                .exchange()
                .expectStatus().isNotFound()
                .expectBody(String.class).isEqualTo("リクエストされたサービスが見つかりません。");
    }

    @Test
    @DisplayName("TimeLimiter 타임아웃은 HTTP 로도 504 · 일본어 문구")
    void timeoutIs504OverHttp() {
        client.post().uri("/fallback").header("X-Test-Cause", "timeout").header("Accept-Language", "ja")
                .exchange()
                .expectStatus().isEqualTo(504)
                .expectBody(String.class)
                .isEqualTo("サービスの応答がタイムアウトしました。しばらくしてから再度お試しください。");
    }
}
