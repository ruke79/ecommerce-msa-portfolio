package com.project.coupon_service.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import com.project.common.feign.UpstreamCircuitBreakers;
import com.project.coupon_service.client.CartServiceClient;
import com.project.coupon_service.client.CatalogServiceClient;
import com.project.coupon_service.client.UserServiceClient;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * coupon → cart · catalog · user 서킷 브레이커(4단계 ④ 나머지 경로, 2026-12-26) — 같은 스레드에서 감싸고 원래 예외를 그대로 던진다(UpstreamCircuitBreakers).
 *
 * <p>부르는 쪽의 처리는 그대로다: 쿠폰 적용의 장바구니 · 상품 조회는 실패하면 적용을 거절하고, 기획전 쿠폰 · 세그먼트 조회는 없는 것으로 본다 —
 * 열린 동안은 읽기 상한(5초)을 기다리지 않고 바로 그 길을 탄다. 요청 스레드가 아픈 상대를 기다리며 쌓이지 않는다.
 * [JA] coupon → cart · catalog · user のサーキットブレーカー — 呼ぶ側の処理はそのまま。開いている間は読み取り上限(5 秒)を待たずにすぐその道を進む。
 */
@Configuration
public class UpstreamCircuitBreakerConfig {

    @Bean
    @Primary
    CartServiceClient cartServiceClientWithBreaker(
            @Qualifier("rawCartServiceClient") CartServiceClient feign,
            @Autowired(required = false) MeterRegistry meters) {
        return UpstreamCircuitBreakers.wrap(CartServiceClient.class, feign,
                UpstreamCircuitBreakers.breaker("coupon-cart", UpstreamCircuitBreakers.defaultConfig(), meters));
    }

    @Bean
    @Primary
    CatalogServiceClient catalogServiceClientWithBreaker(
            @Qualifier("rawCatalogServiceClient") CatalogServiceClient feign,
            @Autowired(required = false) MeterRegistry meters) {
        return UpstreamCircuitBreakers.wrap(CatalogServiceClient.class, feign,
                UpstreamCircuitBreakers.breaker("coupon-catalog", UpstreamCircuitBreakers.defaultConfig(), meters));
    }

    @Bean
    @Primary
    UserServiceClient userServiceClientWithBreaker(
            @Qualifier("rawUserServiceClient") UserServiceClient feign,
            @Autowired(required = false) MeterRegistry meters) {
        return UpstreamCircuitBreakers.wrap(UserServiceClient.class, feign,
                UpstreamCircuitBreakers.breaker("coupon-user", UpstreamCircuitBreakers.defaultConfig(), meters));
    }
}
