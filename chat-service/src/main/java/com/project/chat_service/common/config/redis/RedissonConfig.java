package com.project.chat_service.common.config.redis;

import org.redisson.api.RedissonClient;

import org.redisson.Redisson;

import com.project.common.redis.RedissonEndpoints;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.repository.configuration.EnableRedisRepositories;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Configuration
@EnableRedisRepositories(basePackages = "com.project.chat_service.repository.redis")
public class RedissonConfig {

    // 공용 Redis — 단일 또는 Sentinel(docs/119 §4). Redisson 클라이언트는 RedissonEndpoints 에서만 만든다(가드 B-123 —
    // 손으로 useSingleServer 를 쓰면 Sentinel 로 바꿔도 옛 주소에 붙는다). Spring Data Redis 도 이 클라이언트를 거친다.
    // [JA] 共用 Redis — 単一か Sentinel。Redisson クライアントは RedissonEndpoints でだけ作る(手作りの useSingleServer は古い主に残る)
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(Environment environment) {
        return Redisson.create(RedissonEndpoints.config(environment));
    }
}
