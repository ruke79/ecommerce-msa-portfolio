package com.project.chat_service.common.config.redis;

import org.redisson.api.RedissonClient;

import java.time.Duration;

import org.redisson.Redisson;

import com.project.common.redis.RedissonEndpoints;
import org.springframework.core.env.Environment;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.repository.configuration.EnableRedisRepositories;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import com.fasterxml.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Configuration
@EnableRedisRepositories(basePackages = "com.project.chat_service.repository.redis")
public class RedissonConfig {

    // 공용 Redis — 단일 또는 Sentinel(docs/119 §4). Redisson 클라이언트는 RedissonEndpoints 에서만 만든다(가드 B-123 —
    // 손으로 useSingleServer 를 쓰면 Sentinel 로 바꿔도 옛 주소에 붙는다, 2026-12-17 실습 리허설). Spring Data Redis 도 이 클라이언트를 거친다.
    // [JA] 共用 Redis — 単一か Sentinel。Redisson クライアントは RedissonEndpoints でだけ作る(手作りの useSingleServer は古い主に残る)
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(Environment environment) {
        return Redisson.create(RedissonEndpoints.config(environment));
    }
     

    // ObjectMapper를 주입받아 RedisTemplate을 설정합니다.
    // @Bean
    // public RedisTemplate<String, Object> redisTemplate(RedissonClient redissonClient, 
    //  @Qualifier("cacheObjectMapper") ObjectMapper cacheObjectMapper) {       
    // [JA] (コメントアウトされたコード) ObjectMapper を注入して RedisTemplate を設定する。
        
    //     RedisTemplate<String, Object> redisTemplate = new RedisTemplate<>();

    //     // RedissonConnectionFactory를 사용하도록 설정합니다.
    //     redisTemplate.setConnectionFactory(new RedissonConnectionFactory(redissonClient));
    // [JA] (コメントアウトされたコード) RedissonConnectionFactory を使うよう設定する。

    //     // ObjectMapper를 사용하는 Jackson2JsonRedisSerializer를 생성합니다.
    //     Jackson2JsonRedisSerializer<Object> jsonSerializer = new Jackson2JsonRedisSerializer<>(cacheObjectMapper, Object.class);
    // [JA] (コメントアウトされたコード) ObjectMapper を使う Jackson2JsonRedisSerializer を生成する。
        

    //     // Key와 Hash Key는 String으로 직렬화
    //     redisTemplate.setKeySerializer(new StringRedisSerializer());
    //     redisTemplate.setHashKeySerializer(new StringRedisSerializer());
    // [JA] (コメントアウトされたコード) Key と Hash Key は String でシリアライズ

    //     // Value와 Hash Value는 설정된 ObjectMapper를 사용하는 JSON 직렬화기로 설정합니다.
    //     redisTemplate.setValueSerializer(jsonSerializer);
    //     redisTemplate.setHashValueSerializer(jsonSerializer);
    // [JA] (コメントアウトされたコード) Value と Hash Value は設定された ObjectMapper を使う JSON シリアライザに設定する。

    //     return redisTemplate;
    // }

    // @Bean
    // public CacheManager cacheManager(RedissonConnectionFactory connectionFactory, 
    //  @Qualifier("cacheObjectMapper") ObjectMapper cacheObjectMapper) {
     
    //     Jackson2JsonRedisSerializer<Object> jsonSerializer = new Jackson2JsonRedisSerializer<>(cacheObjectMapper,Object.class);
        

    //     RedisCacheConfiguration cacheConfig = RedisCacheConfiguration.defaultCacheConfig()
    //             .entryTtl(Duration.ofMinutes(60))
    //             .serializeKeysWith(RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()))
    //             .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(jsonSerializer));

    //     return RedisCacheManager.builder(connectionFactory)
    //             .cacheDefaults(cacheConfig)
    //             .build();
    // }
}
