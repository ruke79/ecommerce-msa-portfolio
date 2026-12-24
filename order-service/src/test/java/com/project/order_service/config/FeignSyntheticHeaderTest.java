package com.project.order_service.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import feign.RequestTemplate;

/**
 * docs/133 §5-4 — 합성 고객 여정의 표지({@code User-Synthetic})는 손님 요청에 있을 때만 다음 서비스로 넘어간다.
 * catalog 가 이것으로 '합성 손님에게는 합성 상품만' 을 가른다 — 넘기지 않으면 합성 손님의 장바구니가 비어 보이고,
 * 없는 요청에 실으면 진짜 손님이 합성 상품을 담는다.
 * [JA] docs/133 §5-4 — 合成顧客の旅の印は顧客の要求にあるときだけ次のサービスへ渡る。
 */
@DisplayName("docs/133 P1-3 — Feign 은 합성 표지를 그대로 넘긴다")
class FeignSyntheticHeaderTest {

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static RequestTemplate applyWith(String headerValue) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer t");
        if (headerValue != null) {
            request.addHeader("User-Synthetic", headerValue);
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        RequestTemplate template = new RequestTemplate();
        new FeignConfig().requestInterceptor().apply(template);
        return template;
    }

    @Test
    @DisplayName("🔴 손님 요청이 합성이면 다음 호출에도 User-Synthetic: true")
    void forwardsTheMarker() {
        assertThat(applyWith("true").headers().get("User-Synthetic")).containsExactly("true");
    }

    @Test
    @DisplayName("🔴 표지가 없거나 true 가 아니면 싣지 않는다 — 진짜 손님의 호출은 예전 그대로")
    void realCallersSendNothing() {
        assertThat(applyWith(null).headers()).doesNotContainKey("User-Synthetic");
        assertThat(applyWith("false").headers()).doesNotContainKey("User-Synthetic");
        assertThat(applyWith("yes").headers()).doesNotContainKey("User-Synthetic");
    }

    @Test
    @DisplayName("요청 컨텍스트가 없으면(Kafka 리스너 등) 싣지 않는다")
    void noRequestContextSendsNothing() {
        RequestTemplate template = new RequestTemplate();
        new FeignConfig().requestInterceptor().apply(template);
        assertThat(template.headers()).doesNotContainKey("User-Synthetic");
    }
}
