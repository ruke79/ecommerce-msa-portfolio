package com.project.order_service.config.redis;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisConfiguration;
import com.project.common.redis.RedisEndpoints;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;


import io.lettuce.core.ClientOptions;
import io.lettuce.core.SslOptions;
import io.lettuce.core.protocol.ProtocolVersion;
import lombok.RequiredArgsConstructor;

import java.io.IOException;

@Configuration
@RequiredArgsConstructor
public class RedisCacheConfig implements org.springframework.context.EnvironmentAware {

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

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    @Bean
    public RedisConnectionFactory redisConnectionFactory() throws IOException {
        // 단일 또는 Sentinel(docs/119) — 주소는 RedisEndpoints 에서만(가드 RedisEndpointGuardTest)
        // [JA] 単一か Sentinel — アドレスは RedisEndpoints でだけ作る
        RedisConfiguration redisConfig = RedisEndpoints.from(environment);

        LettuceClientConfiguration.LettuceClientConfigurationBuilder lettuceClientConfigurationBuilder = LettuceClientConfiguration
                .builder();

        if (useSsl) {
            // ⚠️ 인증서 경로가 비어 있으면 SslOptions 를 아예 만들지 않는다 — JVM 기본 신뢰 저장소
            //    (공개 CA)로 검증한다. 관리형 Redis(Upstash 등)가 바로 이 경우다: 공개 CA 인증서에
            //    비밀번호 인증이고 클라이언트 인증서는 존재하지 않는다. 빈 경로를 열면 TLS 를 켜는 순간
            //    FileNotFoundException 으로 기동이 죽는다(docs/32 §4).
            // [JA] 証明書パスが空なら SslOptions を作らない — JVM 既定のトラストストア(公開 CA)で検証する。マネージド Redis(Upstash など)がこれ: 公開 CA 証明書 + パスワード認証で
            //      クライアント証明書はない。空のパスを開くと TLS を有効にした瞬間 FileNotFoundException で起動が死ぬ(docs/32 §4)。
            ClientOptions.Builder clientOptions = ClientOptions.builder()
                    .protocolVersion(ProtocolVersion.RESP3);

            if (isSet(cacertFileLocation) || isSet(keystoreFileLocation)) {
                SslOptions.Builder ssl = SslOptions.builder();
                if (isSet(cacertFileLocation)) {
                    ssl.trustManager(resourceLoader.getResource("file:" + cacertFileLocation).getFile());
                }
                if (isSet(keystoreFileLocation)) {
                    ssl.keystore(resourceLoader.getResource("file:" + keystoreFileLocation).getFile(),
                            storePassword == null ? null : storePassword.toCharArray());
                }
                clientOptions.sslOptions(ssl.build());
            }

            lettuceClientConfigurationBuilder
                    .clientOptions(clientOptions.build())
                    .useSsl();//.disablePeerVerification();
        }

        LettuceClientConfiguration lettuceClientConfiguration = lettuceClientConfigurationBuilder.build();

        return new LettuceConnectionFactory(redisConfig, lettuceClientConfiguration);

    }

    @Bean
    public RedisTemplate<String, Object> redisTemplate() throws IOException {
        RedisTemplate<String, Object> redisTemplate = new RedisTemplate<>();

        redisTemplate.setConnectionFactory(redisConnectionFactory());

        redisTemplate.setKeySerializer(new StringRedisSerializer());
        redisTemplate.setValueSerializer(cacheValueSerializer());
        redisTemplate.setHashKeySerializer(new StringRedisSerializer());
        redisTemplate.setHashValueSerializer(cacheValueSerializer());

        return redisTemplate;
    }

    // 캐시 관리자(@EnableCaching · RedisCacheManager)를 두지 않는다(docs/120 C0) — 캐시 어노테이션을 쓰지 않는다
    //    (OrderCacheClearScanTest.noSpringCacheAnnotations). 아래 직렬화기는 redisTemplate 이 쓴다.
    // [JA] キャッシュマネージャーを置かない — キャッシュアノテーションは使わない。下のシリアライザは redisTemplate が使う。

    /**
     * 캐시 값 직렬화기 — 기본 {@link GenericJacksonJsonRedisSerializer}(타입 정보 {@code @class} 그대로)에 <b>날짜·시각</b>을 더한다.
     *
     * <p>기본 직렬화기는 {@code LocalDateTime} 을 쓰지 못한다("Java 8 date/time type not supported by default"). 주문 DTO 에는
     * 결제·배송·구매확정 시각, 입금 기한, 재고 예약 만료({@code stockHoldUntil}, docs/59 §10)가 있어, 날짜 모듈이 없으면 값이 <b>있는</b>
     * 주문을 캐시에 넣는 순간 예외가 나 주문 조회가 400 이 된다.
     *
     * <p>모르는 필드는 무시한다 — DTO 에서 필드를 지운 배포 직후, 캐시에 남은 옛 값이 역직렬화 실패로 같은 400 을 내지 않게.
     *
     * <p>[JA] キャッシュ値のシリアライザー — 既定の {@link GenericJacksonJsonRedisSerializer}(型情報 {@code @class} そのまま)に <b>日付・時刻</b> を足す。
     * 🐛 既定のシリアライザーは {@code LocalDateTime} を書けない("Java 8 date/time type not supported by default")。注文 DTO には
     * 決済・配送・購入確定の時刻、入金期限、在庫の仮押さえの期限があり、値が <b>ある</b> 注文をキャッシュに入れた瞬間に例外が出て注文照会が
     */
    static GenericJacksonJsonRedisSerializer cacheValueSerializer() {
        // Jackson 2 때의 기본값에서 시작한다 — 원시값 자리의 null 을 거절하지 않고 프로퍼티 순서가 그대로다(docs/104 §2-3-3).
        // 검증기 없는 기본 타이핑은 Jackson 2 때의 기본 직렬화기와 같다(이 템플릿은 지금 쓰는 곳이 없다 — 값을 담게 되면 허용 목록으로 좁힌다).
        // [JA] Jackson 2 の頃の既定値から始める — プリミティブの位置の null を拒否せず、プロパティの順序もそのまま。
        return GenericJacksonJsonRedisSerializer.builder(tools.jackson.databind.json.JsonMapper::builderWithJackson2Defaults)
                .enableUnsafeDefaultTyping()
                .enableSpringCacheNullValueSupport()
                .customize(mapper -> mapper
                        .disable(tools.jackson.databind.cfg.DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                        .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES))
                .build();
    }
}
