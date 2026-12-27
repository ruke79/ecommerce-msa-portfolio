package com.project.cart_service.config.redis;

import org.redisson.api.RedissonClient;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import com.project.common.config.RedisConfig;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.math.BigDecimal;

import org.redisson.Redisson;

import com.project.common.redis.RedissonEndpoints;
import org.springframework.core.env.Environment;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.serializer.RedisSerializationContext;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.function.Predicate;

@Configuration
// @EnableCaching · cacheManager 를 두지 않는다(docs/120 C1) — 장바구니 캐시는 CartCacheStore 가 직접 쓴다. 공용 Redis 의 캐시 관리자는
//    캐시층 샤드(가드 B-124)를 우회하는 길이 된다.
// [JA] @EnableCaching · cacheManager を置かない — カートキャッシュは CartCacheStore が直接使う。キャッシュ層シャードを迂回する道になるため。
public class RedissonConfig {

    // 공용 Redis — 단일 또는 Sentinel(docs/119 §4). Redisson 클라이언트는 RedissonEndpoints 에서만 만든다(가드 B-123 —
    // 손으로 useSingleServer 를 쓰면 Sentinel 로 바꿔도 옛 주소에 붙는다). Spring Data Redis 도 이 클라이언트를 거친다.
    // [JA] 共用 Redis — 単一か Sentinel。Redisson クライアントは RedissonEndpoints でだけ作る(手作りの useSingleServer は古い主に残る)
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(Environment environment) {
        return Redisson.create(RedissonEndpoints.config(environment));
    }


    // 값 직렬화기는 공용 캐시 매퍼(RedisConfig.cacheJsonMapper — Jackson 3, 저장 모양은 Jackson 2 때와 같다)를 쓴다.
    // [JA] 値シリアライザは共用キャッシュマッパー(Jackson 3、保存形式は Jackson 2 の頃と同じ)を使う
    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedissonClient redissonClient) {

        RedisTemplate<String, Object> redisTemplate = new RedisTemplate<>();

        // RedissonConnectionFactory를 사용하도록 설정합니다.
        // [JA] RedissonConnectionFactory を使うよう設定する。
        redisTemplate.setConnectionFactory(new RedissonConnectionFactory(redissonClient));

        JacksonJsonRedisSerializer<Object> jsonSerializer = new JacksonJsonRedisSerializer<>(RedisConfig.cacheJsonMapper(), Object.class);

        // Key와 Hash Key는 String으로 직렬화
        // [JA] Key と Hash Key は String でシリアライズ
        redisTemplate.setKeySerializer(new StringRedisSerializer());
        redisTemplate.setHashKeySerializer(new StringRedisSerializer());

        // Value와 Hash Value는 설정된 매퍼를 사용하는 JSON 직렬화기로 설정합니다.
        // [JA] Value と Hash Value は設定済みのマッパーを使う JSON シリアライザにする。
        redisTemplate.setValueSerializer(jsonSerializer);
        redisTemplate.setHashValueSerializer(jsonSerializer);

        return redisTemplate;
    }

}
