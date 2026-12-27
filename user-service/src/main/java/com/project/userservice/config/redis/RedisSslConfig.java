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
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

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
          .keystore(resourceLoader.getResource("file:" + keystoreFileLocation).getFile(), storePassword.toCharArray())          
          .build();

      ClientOptions clientOptions = ClientOptions
          .builder()
          .sslOptions(sslOptions)
          .protocolVersion(ProtocolVersion.RESP3)
          .build();

      lettuceClientConfigurationBuilder
          .clientOptions(clientOptions)
          .useSsl();
    }

    LettuceClientConfiguration lettuceClientConfiguration = lettuceClientConfigurationBuilder.build();

    return new LettuceConnectionFactory(redisStandaloneConfiguration, lettuceClientConfiguration);
  }

   @Bean
   @Primary
   public RedisTemplate<String, Object> redisTemplate() throws IOException {
       RedisTemplate<String, Object> redisTemplate = new RedisTemplate<>();
       redisTemplate.setKeySerializer(new StringRedisSerializer());
       redisTemplate.setValueSerializer(pubSubValueSerializer());
       redisTemplate.setConnectionFactory(redisConnectionFactory());
       return redisTemplate;
   }

    /**
     * 파드 사이 알림(pub/sub {@code sse})의 값 직렬화기 — 타입 정보 없는 JSON.
     *
     * <p>⚠️ <b>Jackson 2 때의 기본값으로 만든다</b> — 배포 중 새 파드가 보낸 알림을 옛 파드(Jackson 2)가, 옛 파드가 보낸 것을 새 파드가 받는다
     * (docs/104 §2-3-3). 엔티티의 시각({@code createdAt})이 배열로 나가는 것 · 프로퍼티 순서가 그대로다({@code NotificationPubSubJsonTest}).
     * [JA] Pod 間通知(pub/sub)の値シリアライザ — 型情報なしの JSON。⚠️ Jackson 2 の頃の既定値で作る — デプロイ中、新しい Pod が送った通知を
     * 古い Pod(Jackson 2)が、古い Pod が送ったものを新しい Pod が受け取る。
     */
    static GenericJacksonJsonRedisSerializer pubSubValueSerializer() {
        return new GenericJacksonJsonRedisSerializer(JsonMapper.builderWithJackson2Defaults()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build());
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
