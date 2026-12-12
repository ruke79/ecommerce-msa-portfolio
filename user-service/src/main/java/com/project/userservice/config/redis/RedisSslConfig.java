package com.project.userservice.config.redis;

import java.io.IOException;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ResourceLoader;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisConfiguration;
import com.project.common.redis.RedisEndpoints;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.repository.configuration.EnableRedisRepositories;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SslOptions;
import io.lettuce.core.protocol.ProtocolVersion;
import lombok.RequiredArgsConstructor;

@Configuration
@RequiredArgsConstructor
@EnableRedisRepositories(basePackages = "com.project.userservice.repository.redis")
public class RedisSslConfig implements org.springframework.context.EnvironmentAware {

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Value("${spring.data.redis.ssl.enabled}")
    private boolean useSsl;


    @Value("${spring.data.redis.ssl.cacert}")
    private String cacertFileLocation;

    @Value("${spring.data.redis.ssl.keystore}")
    private String keystoreFileLocation;

    // @Value("${spring.data.redis.ssl.truststore}")
    //private String truststoreFileLocation;

    @Value("${spring.data.redis.ssl.storePassword}")
    private String storePassword;

     private final ResourceLoader resourceLoader;
     // 생성자에 넣지 않는다 — 시험이 new RedisCacheConfig(resourceLoader) 로 만든다. [JA] コンストラクタに入れない(試験が直接作る)
     private Environment environment;

  @Bean
  RedisConnectionFactory redisConnectionFactory() throws IOException {
    // 단일 또는 Sentinel(docs/119) — 주소는 RedisEndpoints 에서만(가드 RedisEndpointGuardTest)
    // [JA] 単一か Sentinel — アドレスは RedisEndpoints でだけ作る
    RedisConfiguration redisStandaloneConfiguration = RedisEndpoints.from(environment);

    LettuceClientConfiguration.LettuceClientConfigurationBuilder lettuceClientConfigurationBuilder =
        LettuceClientConfiguration.builder();

    if (useSsl){
      SslOptions sslOptions = SslOptions.builder()
          .trustManager(resourceLoader.getResource("file:" + cacertFileLocation).getFile())
          //.truststore(resourceLoader.getResource("file:" + truststoreFileLocation).getFile(), storePassword)
          .keystore(resourceLoader.getResource("file:" + keystoreFileLocation).getFile(), storePassword.toCharArray())          
          .build();

      ClientOptions clientOptions = ClientOptions
          .builder()
          .sslOptions(sslOptions)
          .protocolVersion(ProtocolVersion.RESP3)
          .build();

      lettuceClientConfigurationBuilder
          .clientOptions(clientOptions)
          .useSsl(); //.disablePeerVerification();
    }

    LettuceClientConfiguration lettuceClientConfiguration = lettuceClientConfigurationBuilder.build();

    return new LettuceConnectionFactory(redisStandaloneConfiguration, lettuceClientConfiguration);
  }

   @Bean
   @Primary
   public RedisTemplate<String, Object> redisTemplate(@Qualifier("redisObjectMapper") ObjectMapper objectMapper) throws IOException {
       RedisTemplate<String, Object> redisTemplate = new RedisTemplate<>();
       redisTemplate.setKeySerializer(new StringRedisSerializer());
       //redisTemplate.setValueSerializer(new StringRedisSerializer());
       redisTemplate.setValueSerializer(new GenericJackson2JsonRedisSerializer(objectMapper));
       redisTemplate.setConnectionFactory(redisConnectionFactory());
       return redisTemplate;
   }

    @Bean(name = "redisObjectMapper")
    public ObjectMapper objectMapper() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());   // Java 8 date/time type `java.time.LocalDateTime` not supported by default
        objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return objectMapper;
    }
  

   @Bean
   public StringRedisTemplate stringRedisTemplate() throws IOException {
       final StringRedisTemplate stringRedisTemplate = new StringRedisTemplate();
       stringRedisTemplate.setKeySerializer(new StringRedisSerializer());
       stringRedisTemplate.setValueSerializer(new StringRedisSerializer());
       stringRedisTemplate.setConnectionFactory(redisConnectionFactory());
       return stringRedisTemplate;
   }
}
