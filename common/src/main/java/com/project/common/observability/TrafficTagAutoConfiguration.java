package com.project.common.observability;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.http.server.observation.ServerRequestObservationConvention;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;

/**
 * 서블릿 서비스의 요청 지표 {@code http.server.requests} 에 태그 {@code traffic}(customer | synthetic) — docs/118 2단계.
 *
 * <p>Boot 의 {@code WebMvcObservationAutoConfiguration} 은 {@link ServerRequestObservationConvention} 빈이 있으면 그것을 쓴다
 * (없으면 기본 규칙). 기본 규칙의 태그(method · uri · status · outcome · exception · error)는 그대로 두고 하나만 더한다.
 * 서비스가 자기 규칙을 빈으로 두면 이것은 물러난다 — 그러면 태그가 조용히 사라지므로 시험 {@code TrafficTagTest} 가 막는다.
 * 끄려면 {@code ecommerce.metrics.traffic-tag.enabled=false}. 게이트웨이(WebFlux)는 자기 {@code TrafficTagsProvider}.
 *
 * <p>[JA] サーブレットのサービスのリクエスト指標 http.server.requests にタグ traffic を一つ足す。Boot は規約の Bean があれば
 *      それを使う。既定のタグはそのまま。サービスが自前の規約を置くとこれは退く(試験 TrafficTagTest が防ぐ)。
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(DefaultServerRequestObservationConvention.class)
@ConditionalOnProperty(name = "ecommerce.metrics.traffic-tag.enabled", havingValue = "true", matchIfMissing = true)
public class TrafficTagAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(ServerRequestObservationConvention.class)
    TrafficServerRequestObservationConvention trafficServerRequestObservationConvention(Environment env) {
        // Boot 와 같은 이름 설정을 따른다(바꾸면 SLO 규칙도 바뀌어야 한다). [JA] Boot と同じ名前の設定に従う
        return new TrafficServerRequestObservationConvention(
                env.getProperty("management.observations.http.server.requests.name", "http.server.requests"));
    }

    /** 기본 규칙 + traffic. [JA] 既定の規約 + traffic */
    public static class TrafficServerRequestObservationConvention extends DefaultServerRequestObservationConvention {

        public TrafficServerRequestObservationConvention(String name) {
            super(name);
        }

        @Override
        public KeyValues getLowCardinalityKeyValues(ServerRequestObservationContext context) {
            return super.getLowCardinalityKeyValues(context).and(KeyValue.of(SyntheticTraffic.TAG,
                    SyntheticTraffic.classify(context.getCarrier().getHeader(SyntheticTraffic.HEADER))));
        }
    }
}
