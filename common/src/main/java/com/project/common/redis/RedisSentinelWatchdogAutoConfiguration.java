package com.project.common.redis;

import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 공용 Redis 가 Sentinel 일 때만 {@link RedisSentinelWatchdog} 을 둔다(docs/119 §4) — Boot 자동 구성 팩토리(cart · chat · notification ·
 * gateway)와 손으로 만든 팩토리(user · catalog · order — {@link RedisEndpoints}) 모두, Sentinel 을 아는 팩토리면 함께 다시 맺는다.
 * 감시 간격 {@code ecommerce.redis.sentinel.watch-interval}(기본 1초).
 *
 * <p>[JA] 共用 Redis が Sentinel のときだけ監視を置く — Boot 自動構成のファクトリも手作りのファクトリも、Sentinel を知るものはまとめて張り直す。
 */
@AutoConfiguration(afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration")
@ConditionalOnClass({ LettuceConnectionFactory.class, RedisMessageListenerContainer.class })
@Conditional(RedisSentinelWatchdogAutoConfiguration.SentinelConfigured.class)
public class RedisSentinelWatchdogAutoConfiguration {

    static final String INTERVAL = "ecommerce.redis.sentinel.watch-interval";

    @Bean
    @ConditionalOnMissingBean
    RedisSentinelWatchdog redisSentinelWatchdog(ObjectProvider<LettuceConnectionFactory> factories,
            ObjectProvider<RedisMessageListenerContainer> listeners, Environment env) {
        List<LettuceConnectionFactory> aware = factories.orderedStream()
                .filter(LettuceConnectionFactory::isRedisSentinelAware)
                .toList();
        return new RedisSentinelWatchdog(aware, () -> listeners.orderedStream().toList(),
                env.getProperty(RedisEndpoints.SENTINEL_MASTER).trim(),
                env.getProperty(INTERVAL, Duration.class, Duration.ofSeconds(1)));
    }

    /** 마스터 이름이 비어 있지 않을 때 — {@code @ConditionalOnProperty} 는 빈 값도 '있음' 으로 본다. [JA] マスター名が空でないとき — @ConditionalOnProperty は空の値も「ある」とみなす。 */
    static class SentinelConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return RedisEndpoints.sentinel(context.getEnvironment());
        }
    }
}
