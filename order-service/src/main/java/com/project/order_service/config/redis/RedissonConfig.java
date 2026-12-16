package com.project.order_service.config.redis;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import com.project.common.redis.RedissonEndpoints;

/**
 * order 의 Redisson 클라이언트 — 공용 Redis 주소는 {@link RedissonEndpoints} 에서만(가드 B-123, docs/119 §4).
 *
 * <p>order 의 Redis 연결은 Lettuce 다({@code RedisCacheConfig}). 그래도 starter 가 있으면 자동 구성이 {@code RedissonClient} 를 만든다 —
 * Sentinel 값이 들어오면 그 클라이언트는 기본값대로 <b>복제에서 읽고</b> 복제에 연결 풀을 연다(2026-12-17 실습 리허설: 새 주 50 · 옛 redis(복제) 50).
 * 여기서 만들면 자동 구성은 물러나고(@ConditionalOnMissingBean), 읽기 · 구독은 주에서만이다.
 * (이 파일은 예전에 통째로 주석이던 설정이다 — 그 내용은 git 이력에 있다.)
 *
 * <p>[JA] order の Redisson クライアント — アドレスは RedissonEndpoints でだけ。order の接続は Lettuce だが、starter の自動構成が
 * RedissonClient を作り、Sentinel では既定どおり複製から読んでいた。ここで作れば自動構成は退き、読み取り · 購読は主だけ。
 */
@Configuration
public class RedissonConfig {

    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(Environment environment) {
        return Redisson.create(RedissonEndpoints.config(environment));
    }
}
