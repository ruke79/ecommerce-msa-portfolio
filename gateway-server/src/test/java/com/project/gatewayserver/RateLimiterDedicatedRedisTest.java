package com.project.gatewayserver;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.gatewayserver.resolver.RateLimiterRedisConfig;

import reactor.core.publisher.Flux;

/**
 * 유입 제한만 전용 Redis 로(RateLimiterRedisConfig) — 공용 Redis(로그인 해제 확인 · 세션)는 그대로.
 *
 * <p>🐛 2026-11-30 운영 소크(docs/107 §7): 공용 Redis 의 AOF 쓰기가 노드 디스크에 0.7초 막힌 순간 게이트웨이 유입 제한이 함께 멈춰
 * 격벽을 넘겼다. 유입 제한 토큰을 영속화 없는 전용 Redis 로 옮긴다 — 여기서는 두 Redis 를 띄워 키가 어디에 생기는지 본다.
 *
 * <p>[JA] 流入制限だけ専用 Redis へ — 共用 Redis(cutoff · セッション)はそのまま。二つの Redis を立ててキーがどちらにできるかを見る。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("게이트웨이 유입 제한 — 전용 Redis(GATEWAY_RATE_LIMITER_REDIS_HOST)")
class RateLimiterDedicatedRedisTest {

    @Container
    static GenericContainer<?> shared = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "testpw");

    @Container
    static GenericContainer<?> dedicated = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "testpw", "--save", "", "--appendonly", "no");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        NettyServerTest.properties(registry);
        registry.add("spring.data.redis.host", shared::getHost);
        registry.add("spring.data.redis.port", () -> shared.getMappedPort(6379));
        registry.add("REDIS_PASSWORD", () -> "testpw");
        registry.add("gateway.rate-limiter.redis.host", dedicated::getHost);
        registry.add("gateway.rate-limiter.redis.port", () -> dedicated.getMappedPort(6379));
    }

    @LocalServerPort
    int port;

    @Autowired
    ReactiveStringRedisTemplate sharedTemplate;

    @Autowired
    RateLimiterRedisConfig.DedicatedRedis dedicatedRedis;

    @Autowired
    RedisRateLimiter rateLimiter;

    @Test
    @DisplayName("🔴 버킷 · 데우기 키는 전용 Redis 에만 생기고 공용 Redis 에는 없다 · 제한(429)은 그대로 · 공용 템플릿은 공용을 가리킨다")
    void bucketsLiveOnlyInTheDedicatedRedis() {
        assertThat(ReflectionTestUtils.getField(rateLimiter, "redisTemplate"))
                .as("SCG 의 RedisRateLimiter 가 전용 템플릿을 쓴다").isSameAs(dedicatedRedis.template());

        WebClient client = WebClient.create("http://127.0.0.1:" + port);
        List<Integer> codes = Flux.range(0, 70)
                .flatMap(i -> client.get().uri("/catalog-service/api/category/categories")
                        .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode().value())), 70)
                .collectList().block(Duration.ofSeconds(60));
        Map<Integer, Long> byCode = codes.stream().collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        assertThat(byCode).as("응답 코드별 수 " + byCode).containsKey(429);

        List<String> own = dedicatedRedis.template().keys("request_rate_limiter.*").collectList().block(Duration.ofSeconds(10));
        List<String> common = sharedTemplate.keys("request_rate_limiter.*").collectList().block(Duration.ofSeconds(10));
        assertThat(own).as("전용 Redis 의 버킷").anyMatch(k -> k.contains("{gateway-warmup}"))
                .anyMatch(k -> !k.contains("{gateway-warmup}"));
        assertThat(common).as("공용 Redis 에는 유입 제한 키가 없다 — AOF 에 쓰이지 않는다").isEmpty();
    }
}
