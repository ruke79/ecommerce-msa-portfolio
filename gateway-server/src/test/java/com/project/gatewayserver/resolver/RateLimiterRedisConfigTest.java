package com.project.gatewayserver.resolver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.support.ConfigurationService;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 유입 제한 전용 Redis 스위치(RateLimiterRedisConfig) — 컨테이너 없이. 실제 두 Redis 로 키 위치를 보는 시험은 {@code RateLimiterDedicatedRedisTest}.
 *
 * <p>[JA] 専用 Redis スイッチ — 空なら何も作らない(共用のまま)、設定すれば共用と同じタイムアウトで専用の RedisRateLimiter。
 */
@DisplayName("게이트웨이 유입 제한 전용 Redis 스위치")
class RateLimiterRedisConfigTest {

    @SuppressWarnings("unchecked")
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            // Boot 앱과 같은 변환(500ms → Duration) — 맨 컨텍스트에는 없다
            // [JA] Boot アプリと同じ変換(500ms → Duration) — 素のコンテキストにはない
            .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
            .withUserConfiguration(RateLimiterRedisConfig.class)
            .withBean(RateLimiterScriptConfig.SCRIPT_BEAN, RedisScript.class,
                    () -> new DefaultRedisScript<>("return {1, 1}", List.class))
            .withBean(ConfigurationService.class, () -> mock(ConfigurationService.class))
            .withPropertyValues("spring.data.redis.timeout=500ms", "spring.data.redis.connect-timeout=1s");

    @Test
    @DisplayName("🔴 호스트가 비었거나(ConfigMap 기본 빈 글자) 없으면 아무것도 만들지 않는다 — SCG 기본 RedisRateLimiter(공용 Redis) 그대로")
    void blankHostKeepsTheSharedRedis() {
        runner.withPropertyValues("gateway.rate-limiter.redis.host=").run(ctx -> {
            assertThat(ctx).hasNotFailed().doesNotHaveBean(RateLimiterRedisConfig.DedicatedRedis.class)
                    .doesNotHaveBean(RedisRateLimiter.class);
        });
        runner.withPropertyValues("gateway.rate-limiter.redis.host=  ").run(ctx ->
                assertThat(ctx).doesNotHaveBean(RateLimiterRedisConfig.DedicatedRedis.class));
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(RateLimiterRedisConfig.DedicatedRedis.class));
    }

    @Test
    @DisplayName("🔴 호스트가 있으면 전용 연결 · RedisRateLimiter — 명령 타임아웃은 공용 값(B-84 ≤ 1초), 연결 팩토리는 빈이 아니다(공용 자동 설정이 살아 있게)")
    void hostBuildsADedicatedLimiterWithSharedTimeouts() {
        runner.withPropertyValues("gateway.rate-limiter.redis.host=ratelimit-redis.redis.svc.cluster.local",
                "gateway.rate-limiter.redis.port=6380").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            RateLimiterRedisConfig.DedicatedRedis dedicated = ctx.getBean(RateLimiterRedisConfig.DedicatedRedis.class);
            assertThat(dedicated.host()).isEqualTo("ratelimit-redis.redis.svc.cluster.local");
            LettuceConnectionFactory factory = (LettuceConnectionFactory) dedicated.template().getConnectionFactory();
            assertThat(factory.getPort()).isEqualTo(6380);
            assertThat(factory.getClientConfiguration().getCommandTimeout()).isEqualTo(Duration.ofMillis(500));
            assertThat(ctx.getBeansOfType(LettuceConnectionFactory.class)).as("팩토리를 빈으로 내면 Boot 의 공용 팩토리가 사라진다").isEmpty();
            RedisRateLimiter limiter = ctx.getBean(RedisRateLimiter.class);
            assertThat(ReflectionTestUtils.getField(limiter, "redisTemplate")).isSameAs(dedicated.template());
            assertThat(ReflectionTestUtils.getField(limiter, "script")).isSameAs(ctx.getBean(RateLimiterScriptConfig.SCRIPT_BEAN));
        });
    }
}
