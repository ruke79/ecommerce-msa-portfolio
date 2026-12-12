package com.project.gatewayserver.metrics;

import org.springframework.cloud.gateway.support.tagsprovider.GatewayTagsProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.project.common.observability.SyntheticTraffic;

import io.micrometer.core.instrument.Tags;

/**
 * 게이트웨이 라우트 타이머 {@code spring.cloud.gateway.requests}(SLO gateway 의 SLI)에 태그 {@code traffic} — docs/118 2단계.
 *
 * <p>Spring Cloud Gateway 의 지표 필터는 {@link GatewayTagsProvider} 빈을 모두 합친다 — 기본 태그(routeId · httpStatusCode ·
 * httpMethod · outcome …)에 하나를 더한다. 값은 서블릿 서비스와 같은 허용 목록({@link SyntheticTraffic}). 머리는 지우지 않고
 * 서비스로 그대로 넘긴다 — 서비스의 {@code http.server.requests} 도 같은 값으로 가른다.
 *
 * <p>[JA] ゲートウェイのルートタイマーにタグ traffic。SCG はタグプロバイダーの Bean をすべて合わせる。値はサーブレットと同じ許可リスト。
 *      ヘッダーは消さずにサービスへそのまま渡す。
 */
@Component
public class TrafficTagsProvider implements GatewayTagsProvider {

    @Override
    public Tags apply(ServerWebExchange exchange) {
        return Tags.of(SyntheticTraffic.TAG,
                SyntheticTraffic.classify(exchange.getRequest().getHeaders().getFirst(SyntheticTraffic.HEADER)));
    }
}
