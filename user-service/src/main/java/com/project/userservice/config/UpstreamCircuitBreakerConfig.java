package com.project.userservice.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import com.project.common.feign.UpstreamCircuitBreakers;
import com.project.userservice.client.CatalogServiceClient;
import com.project.userservice.client.OrderServiceClient;
import com.project.userservice.client.NotificationServiceClient;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * user → catalog · order · notification 서킷 브레이커(4단계 ④ 나머지 경로, 2026-12-26) — 같은 스레드에서 감싸고 원래 예외를 그대로 던진다(UpstreamCircuitBreakers).
 *
 * <p>부르는 쪽의 처리는 그대로다: 별점 반영은 실패해도 리뷰를 남기고(재조정이 고친다), 구매 확인 · SMS 2단계 인증은 실패로 답한다 —
 * 열린 동안은 읽기 상한을 기다리지 않고 바로 그 길을 탄다. 로그인 · 리뷰 요청 스레드가 아픈 상대를 기다리며 쌓이지 않는다.
 * [JA] user → catalog · order · notification のサーキットブレーカー — 呼ぶ側の処理はそのまま。開いている間は待たずにすぐその道を進む。
 */
@Configuration
public class UpstreamCircuitBreakerConfig {

    @Bean
    @Primary
    CatalogServiceClient catalogServiceClientWithBreaker(
            @Qualifier("rawCatalogServiceClient") CatalogServiceClient feign,
            @Autowired(required = false) MeterRegistry meters) {
        return UpstreamCircuitBreakers.wrap(CatalogServiceClient.class, feign,
                UpstreamCircuitBreakers.breaker("user-catalog", UpstreamCircuitBreakers.defaultConfig(), meters));
    }

    @Bean
    @Primary
    OrderServiceClient orderServiceClientWithBreaker(
            @Qualifier("rawOrderServiceClient") OrderServiceClient feign,
            @Autowired(required = false) MeterRegistry meters) {
        return UpstreamCircuitBreakers.wrap(OrderServiceClient.class, feign,
                UpstreamCircuitBreakers.breaker("user-order", UpstreamCircuitBreakers.defaultConfig(), meters));
    }

    @Bean
    @Primary
    NotificationServiceClient notificationServiceClientWithBreaker(
            @Qualifier("rawNotificationServiceClient") NotificationServiceClient feign,
            @Autowired(required = false) MeterRegistry meters) {
        return UpstreamCircuitBreakers.wrap(NotificationServiceClient.class, feign,
                UpstreamCircuitBreakers.breaker("user-notification", UpstreamCircuitBreakers.defaultConfig(), meters));
    }
}
