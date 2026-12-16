package com.project.cart_service.config.redis;

import org.redisson.api.RedissonClient;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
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

import com.fasterxml.jackson.annotation.JsonTypeInfo.As;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.databind.jsontype.PolymorphicTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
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
// 🗑 @EnableCaching · cacheManager 는 뺐다(2026-12-13, docs/120 C1) — 캐시 어노테이션이 0곳이었다(장바구니 캐시는 CartCacheStore 가
//    직접 쓴다). 쓰지 않는 캐시 관리자가 공용 Redis 에 남아 있으면 캐시층 샤드(가드 B-124)를 우회하는 길이 된다(order 는 C0 에서 같은 정리).
// [JA] 使われていない @EnableCaching · cacheManager を外した — キャッシュ層シャードを迂回する道になるため。
public class RedissonConfig {

    // 공용 Redis — 단일 또는 Sentinel(docs/119 §4). Redisson 클라이언트는 RedissonEndpoints 에서만 만든다(가드 B-123 —
    // 손으로 useSingleServer 를 쓰면 Sentinel 로 바꿔도 옛 주소에 붙는다, 2026-12-17 실습 리허설). Spring Data Redis 도 이 클라이언트를 거친다.
    // [JA] 共用 Redis — 単一か Sentinel。Redisson クライアントは RedissonEndpoints でだけ作る(手作りの useSingleServer は古い主に残る)
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(Environment environment) {
        return Redisson.create(RedissonEndpoints.config(environment));
    }


    // ObjectMapper를 주입받아 RedisTemplate을 설정합니다.
    // [JA] ObjectMapper を注入して RedisTemplate を設定する。
    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedissonClient redissonClient, 
     @Qualifier("cacheObjectMapper") ObjectMapper cacheObjectMapper) {       
        
        RedisTemplate<String, Object> redisTemplate = new RedisTemplate<>();

        // RedissonConnectionFactory를 사용하도록 설정합니다.
        // [JA] RedissonConnectionFactory を使うよう設定する。
        redisTemplate.setConnectionFactory(new RedissonConnectionFactory(redissonClient));

        // ObjectMapper를 사용하는 Jackson2JsonRedisSerializer를 생성합니다.
        // [JA] ObjectMapper を使う Jackson2JsonRedisSerializer を生成する。
        Jackson2JsonRedisSerializer<Object> jsonSerializer = new Jackson2JsonRedisSerializer<>(cacheObjectMapper, Object.class);
        

        // Key와 Hash Key는 String으로 직렬화
        // [JA] Key と Hash Key は String でシリアライズ
        redisTemplate.setKeySerializer(new StringRedisSerializer());
        redisTemplate.setHashKeySerializer(new StringRedisSerializer());

        // Value와 Hash Value는 설정된 ObjectMapper를 사용하는 JSON 직렬화기로 설정합니다.
        // [JA] Value と Hash Value は設定済みの ObjectMapper を使う JSON シリアライザにする。
        redisTemplate.setValueSerializer(jsonSerializer);
        redisTemplate.setHashValueSerializer(jsonSerializer);

        return redisTemplate;
    }

}
