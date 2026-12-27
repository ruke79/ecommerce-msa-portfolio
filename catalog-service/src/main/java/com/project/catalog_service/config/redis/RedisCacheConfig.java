package com.project.catalog_service.config.redis;

import tools.jackson.databind.DefaultTyping;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import tools.jackson.databind.jsontype.PolymorphicTypeValidator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;
import org.springframework.cache.Cache;
import org.springframework.data.redis.cache.BatchStrategies;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisConfiguration;
import com.project.common.redis.RedisEndpoints;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import com.project.common.dto.ProductDto;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SslOptions;
import io.lettuce.core.protocol.ProtocolVersion;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

@Configuration
@EnableCaching
@RequiredArgsConstructor
public class RedisCacheConfig implements org.springframework.cache.annotation.CachingConfigurer, org.springframework.context.EnvironmentAware {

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

    /**
     * Redis 명령 시간 제한. 직접 만든 Lettuce 설정은 {@code spring.data.redis.timeout} 을 읽지 않아 두지 않으면 기본값 60초다 — Redis 가
     * 멈추면 상품 조회 요청마다 스레드가 60초씩 묶여 톰캣 스레드가 바닥난다. 캐시는 늦느니 없는 편이 낫다.
     * [JA] Redis コマンドのタイムアウト。自前の Lettuce 設定は置かないと既定 60 秒で、Redis が止まると要求ごとにスレッドが 60 秒拘束される。
     */
    @Value("${catalog.redis.command-timeout:PT1S}")
    private Duration commandTimeout = Duration.ofSeconds(1);

    @Value("${catalog.redis.connect-timeout:PT1S}")
    private Duration connectTimeout = Duration.ofSeconds(1);

    /** 상품 목록 · 상세 캐시(products)의 수명 — 쓰기마다 비우지만, 놓친 무효화(다른 파드의 할인 맵 등)도 이 시간 안에는 풀린다. */
    // [JA] 商品一覧 · 詳細キャッシュ(products)の寿命 — 書き込みごとに消すが、取りこぼした無効化(他のポッドの割引マップなど)もこの時間内には解消する。
    static final Duration PRODUCTS_TTL = Duration.ofMinutes(30);

    /**
     * 필터 메뉴 캐시(brands · colors · sizes · details)의 수명 — 값에 계산 시각이 있어 다시 계산 주기({@code catalog.facets.refresh-after}, 기본 24시간)가 지나면
     * 옛 값을 내주며 뒤에서 다시 계산한다({@code SearchFilterFacets}). 수명은 그보다 훨씬 길어야 그 '옛 값' 이 남아 있다.
     *
     * <p>이 넷이 설정 맵에 없으면 기본 수명이라, 다시 계산할 때가 오기 전에 Redis 에서 사라져 첫 쪽 검색이 메뉴 계산(큰 카탈로그에서
     * 수십 초)을 1.5초 기다린 뒤 빈 메뉴로 나간다(docs/83 §2.8). [JA] フィルターメニューのキャッシュの寿命 — 設定マップになければ既定の寿命で、
     * 再計算の時刻より先に Redis から消え、1 ページ目がメニューを 1.5 秒待って空で返る。
     */
    // 48시간: 다시 계산 주기 24시간에 흩어짐(최대 20%) 뒤 최소 38.4시간 > 24시간으로 옛 값이 남게.
    // [JA] 48 時間 — 再計算周期が 24 時間になり、散らした後の最小 38.4 時間 > 24 時間で古い値が残るように。
    static final Duration FACETS_TTL = Duration.ofHours(48);

    /** 필터 메뉴 캐시 이름 — SearchFilterFacets 가 쓴다. */
    // [JA] フィルタメニューのキャッシュ名 — SearchFilterFacets が使う。
    static final java.util.List<String> FACET_CACHES = java.util.List.of("brands_cache", "colors_cache", "sizes_cache", "details_cache");

    /** 만료의 흩어짐 — 키마다 수명을 이만큼까지(비율) 줄인다. */
    // [JA] 有効期限の分散 — キーごとに寿命をこの分まで(比率)縮める。
    static final double TTL_JITTER = 0.2;

    /**
     * 수명을 키마다 조금씩 다르게 — {@code base} 에서 최대 20% 를 무작위로 뺀다.
     *
     * <p>한꺼번에 채워진 키는 한꺼번에 만료된다(docs/83 §5). 캐시를 통째로 비운 뒤(flush-cache · 기획전 경계의
     * {@code EventScheduler}) 다시 채워진 {@code search_cache} 키가 같은 초에 만료돼 DB 로 몰리고, 그때 다시 채워진 키가 또 함께
     * 만료된다 — 한 번 생긴 무리는 매시간 되풀이된다. 흩어 두면 한 바퀴 만에 무리가 풀린다.
     * [JA] 一度に埋まったキーは一度に切れ、その群れは毎時繰り返す。キーごとに寿命を最大 20% 縮めて散らす。
     */
    static RedisCacheWriter.TtlFunction jittered(Duration base) {
        long millis = base.toMillis();
        long spread = (long) (millis * TTL_JITTER);
        return (key, value) -> Duration.ofMillis(millis - ThreadLocalRandom.current().nextLong(spread + 1));
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    @Bean
    public RedisConnectionFactory redisConnectionFactory() throws IOException {
        // 단일 또는 Sentinel(docs/119) — 주소는 RedisEndpoints 에서만(가드 RedisEndpointGuardTest)
        // [JA] 単一か Sentinel — アドレスは RedisEndpoints でだけ作る
        RedisConfiguration redisConfig = RedisEndpoints.from(environment);

        LettuceClientConfiguration.LettuceClientConfigurationBuilder lettuceClientConfigurationBuilder = LettuceClientConfiguration
                .builder()
                .commandTimeout(commandTimeout);
        io.lettuce.core.SocketOptions socket = io.lettuce.core.SocketOptions.builder().connectTimeout(connectTimeout).build();

        if (!useSsl) {
            lettuceClientConfigurationBuilder.clientOptions(ClientOptions.builder().socketOptions(socket).build());
        }
        if (useSsl) {
            // ⚠️ 인증서 경로가 비어 있으면 SslOptions 를 아예 만들지 않는다 — JVM 기본 신뢰 저장소
            //    (공개 CA)로 검증한다. 관리형 Redis(Upstash 등)가 바로 이 경우다: 공개 CA 인증서에
            //    비밀번호 인증이고 클라이언트 인증서는 존재하지 않는다. 빈 경로를 열면
            //    TLS 를 켜는 순간 FileNotFoundException 으로 기동이 죽는다(docs/32 §4).
            // [JA] ⚠️ 証明書パスが空なら SslOptions を作らない — JVM デフォルトの信頼ストア(公開 CA)で検証する。マネージド Redis(Upstash 等)がこれ:
            //     公開 CA 証明書 + パスワード認証でクライアント証明書はない。空のパスを開くと TLS を有効にした瞬間 FileNotFoundException で起動が死ぬ(docs/32 §4)。
            ClientOptions.Builder clientOptions = ClientOptions.builder()
                    .socketOptions(socket)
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

        redisTemplate.setValueSerializer(permanentValueSerializer());
        redisTemplate.setHashKeySerializer(new StringRedisSerializer());

        redisTemplate.setHashValueSerializer(permanentValueSerializer());

        return redisTemplate;
    }

   
    /**
     * 캐시층 샤드(docs/120 C1) — {@code CACHE_REDIS_SHARDS} 에 값이 있으면 캐시는 샤드로, 공용 Redis 에는 상태(잠금 · 표시 · 유입 제한)만.
     * 비어 있으면 공용 Redis 하나. [JA] シャードがあればキャッシュはシャードへ、空なら共用 Redis のまま。
     */
    @Bean
    public RedisCacheManager redisCacheManager(RedisConnectionFactory redisConnectionFactory,
            org.springframework.beans.factory.ObjectProvider<com.project.common.redis.shard.CacheShards> cacheShards) {
        com.project.common.redis.shard.CacheShards shards = cacheShards.getIfAvailable();
        return redisCacheManager(shards == null
                ? RedisCacheWriter.create(redisConnectionFactory, c -> c.batchStrategy(BatchStrategies.scan(500)).immediateWrites())
                : new com.project.common.redis.shard.ShardedRedisCacheWriter(shards));
    }

    // immediateWrites() — Spring Data Redis 4 의 비동기 쓰기를 끈다(ShardedRedisCacheWriter 의 주석) ／ [JA] Spring Data Redis 4 の非同期書き込みを切る
    public RedisCacheManager redisCacheManager(RedisConnectionFactory redisConnectionFactory) {
        return redisCacheManager(RedisCacheWriter.create(redisConnectionFactory, c -> c.batchStrategy(BatchStrategies.scan(500)).immediateWrites()));
    }

    RedisCacheManager redisCacheManager(RedisCacheWriter writer) {
        // 캐시 이름별 설정 맵 생성 — 모두 수명이 있다(RedisCacheResilienceTest.noPermanentCaches)
        // [JA] キャッシュ名ごとの設定マップ — すべて寿命を持つ。
        Map<String, RedisCacheConfiguration> cacheConfigurations = new HashMap<>();

        // `products` 캐시 — 상품 목록 · 상세, 30분. 수명이 없으면 무효화를 하나 놓칠 때(상품 등록 · 색상 추가 · 별점 ·
        // 다른 파드의 할인 맵) 다음 쓰기까지 영원히 옛 값이고, 공개 조회의 임의 slug 마다 키가 영구로 쌓인다.
        // [JA] 期限なしだと無効化を一つ逃すと次の書き込みまで古いままで、任意の slug ごとにキーが永久に溜まる。30 分。
        cacheConfigurations.put("products", RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(jittered(PRODUCTS_TTL))
                .disableCachingNullValues()
                .serializeValuesWith(SerializationPair.fromSerializer(permanentValueSerializer())));
        
        // `search_cache` 캐시 설정: 60분 보관
        // [JA] `search_cache` キャッシュ設定: 60 分保持
        cacheConfigurations.put("search_cache", redisCacheConfiguration(Duration.ofMinutes(60)));

        

        // 공개 배너 후보(BannerService) — 관리자 변경은 커밋 뒤 비우고 시작 · 끝은 요청마다 판정하므로 수명은 비우기를 놓쳤을 때의 상한일 뿐.
        // [JA] 公開バナー候補 — 変更はコミット後に消し、開始 · 終了は要求ごとに判定。寿命は消し漏れの上限にすぎない。
        cacheConfigurations.put("banners_cache", redisCacheConfiguration(Duration.ofMinutes(10)));

        // 필터 메뉴 넷 — 48시간(다시 계산은 값의 계산 시각으로 24시간마다 뒤에서, FACETS_TTL)
        // [JA] フィルタメニュー 4 つ — 48 時間(再計算は値の計算時刻から 24 時間ごとに裏で、FACETS_TTL)
        for (String facets : FACET_CACHES) {
            cacheConfigurations.put(facets, redisCacheConfiguration(FACETS_TTL));
        }

        // 수명 없는 캐시는 두지 않는다(docs/120 C0) — 캐시 샤드를 바꿀 때 수명 없는 키는 옛 샤드에 영원히 남는다.
        // [JA] 寿命なしのキャッシュは置かない — シャード変更時に古い写しが永遠に残るため。

        // allEntries 비우기는 SCAN 으로(B-122) — 기본은 KEYS 다. 결제 차감 · 복원 한 건마다 캐시 다섯 개를 비우고, KEYS 는 공유
        // Redis(로그인 잠금 · 블랙리스트 · 유입 제한과 같이 쓴다)의 키 전체를 훑는 동안 Redis 를 막는다.
        // [JA] allEntries の消去は SCAN で。既定は KEYS で、共有 Redis 全体を走査する間ブロックする。
        // 잠그지 않는 작성기 + 키마다 한 번 계산(SingleFlightCache) — 잠그는 작성기는 캐시 이름 전체를 Redis 잠금 하나로 묶는다.
        // 감싸기는 getCache 에서 한다: 안쪽 맵에는 RedisCache 를 그대로 두어야 getCacheConfigurations 가 깨지지 않는다.
        // [JA] ロックしないライター + キーごとに一度だけ計算。包むのは getCache で — 内側のマップは RedisCache のまま。
        return new RedisCacheManager(
                writer,
                redisCacheConfiguration(Duration.ofMinutes(10)).disableCachingNullValues(),
                true,
                cacheConfigurations) {
            private final Map<String, Cache> singleFlight = new ConcurrentHashMap<>();

            @Override
            public Cache getCache(String name) {
                Cache cache = super.getCache(name);
                return cache == null ? null : singleFlight.computeIfAbsent(name, n -> new SingleFlightCache(cache));
            }
        };
    }

    /**
     * 캐시 오류는 조회를 막지 않는다 — 읽기 실패는 캐시 미스로, 쓰기 · 비우기 실패는 경고로(값은 TTL 안에 풀린다).
     * 처리기가 없으면 Redis 오류가 그대로 500 이라 Redis 하나가 멈출 때 검색 · 상세 · 홈이 모두 멈춘다.
     * [JA] キャッシュの失敗は照会を止めない。処理器がないと Redis の失敗がそのまま 500 で、検索 · 詳細 · ホームがすべて止まる。
     */
    @Override
    public org.springframework.cache.interceptor.CacheErrorHandler errorHandler() {
        return new LenientCacheErrorHandler();
    }

    static final class LenientCacheErrorHandler implements org.springframework.cache.interceptor.CacheErrorHandler {
        private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LenientCacheErrorHandler.class);

        @Override
        public void handleCacheGetError(RuntimeException e, org.springframework.cache.Cache cache, Object key) {
            log.warn("캐시 읽기 실패 — 원본에서 읽는다. cache={} ({})", cache.getName(), e.getClass().getSimpleName());
        }

        @Override
        public void handleCachePutError(RuntimeException e, org.springframework.cache.Cache cache, Object key, Object value) {
            log.warn("캐시 쓰기 실패 — 응답은 그대로. cache={} ({})", cache.getName(), e.getClass().getSimpleName());
        }

        @Override
        public void handleCacheEvictError(RuntimeException e, org.springframework.cache.Cache cache, Object key) {
            log.warn("캐시 비우기 실패 — TTL 안에 풀린다. cache={} ({})", cache.getName(), e.getClass().getSimpleName());
        }

        @Override
        public void handleCacheClearError(RuntimeException e, org.springframework.cache.Cache cache) {
            log.warn("캐시 전체 비우기 실패 — TTL 안에 풀린다. cache={} ({})", cache.getName(), e.getClass().getSimpleName());
        }
    }

    private RedisCacheConfiguration redisCacheConfiguration(Duration duration) {
        return RedisCacheConfiguration
                .defaultCacheConfig()
                .entryTtl(jittered(duration))
                .serializeValuesWith(SerializationPair.fromSerializer(cacheValueSerializer()));
    }

    /**
     * {@code products} 와 RedisTemplate 의 값 직렬화기 — {@link #cacheValueSerializer()} 와 같은 매퍼다(저장 모양이 같다).
     *
     * <p>Jackson 2 때는 Spring Data Redis 의 기본 직렬화기(검증기 없음 · 날짜 모듈 없음)에 '모르는 필드 무시' 만 더한 것이었다. 담는 값이
     * 상품 목록({@code List<ProductDto>})과 표지 글자뿐이라 저장 모양은 캐시 매퍼와 같다 — Jackson 3 로 옮기며 하나로 합쳤다(허용 목록 검증기도
     * 함께 받는다). 옛 파드가 쓴 값을 그대로 읽는 것은 {@code CacheSerializerCompatibilityTest} 의 고정된 바이트가 지킨다.
     *
     * <p>[JA] {@code products} と RedisTemplate の値シリアライザ — {@link #cacheValueSerializer()} と同じマッパー(保存形式は同じ)。Jackson 2 の頃は
     * Spring Data Redis の既定シリアライザに「未知のフィールドの無視」だけを足したものだった。持つ値は商品一覧と目印の文字列だけなので
     * Jackson 3 への移行で一つにまとめた(許可リストの検証器も一緒に受ける)。
     */
    static GenericJacksonJsonRedisSerializer permanentValueSerializer() {
        return cacheValueSerializer();
    }

    /**
     * 캐시 값을 <b>한 번만</b> 읽는 {@link GenericJacksonJsonRedisSerializer} — 저장 모양 · 쓰기는 그대로, 읽기의 타입 판정만 바꾼다.
     *
     * <p>캐시 값을 객체로 푸는 일은 catalog CPU 의 큰 몫이다(docs/83 §5). Spring Data Redis 의 이 직렬화기는 {@code deserialize(bytes)} 에서
     * 먼저 바이트 전체를 트리({@code readTree})로 읽어 {@code @class} 를 찾고, 그 타입으로 바이트를 처음부터 다시 읽는다
     * ({@code resolveType} → {@code TypeResolver.resolveType} — Jackson 3 판도 같다). 매퍼에 기본 타이핑이 켜져 있으면 {@code Object} 로
     * 읽어도 Jackson 이 {@code @class} 로 같은 타입을 고른다 — 그래서 타입 판정을 건너뛰고 {@code Object} 로 한 번에 읽는다
     * ({@code SinglePassJsonRedisSerializerTest}).
     *
     * <p>[JA] キャッシュ値を<b>一度だけ</b>読む。Spring Data Redis はまずバイト全体を木として読んで {@code @class} を探し、その型で
     * 最初から読み直す(Jackson 3 版も同じ)。既定のタイピングがあれば {@code Object} で読んでも Jackson が {@code @class} で同じ型を
     * 選ぶので、型の判定を飛ばして一度で読む。
     */
    static class SinglePassJsonRedisSerializer extends GenericJacksonJsonRedisSerializer {
        private final JsonMapper mapper;

        SinglePassJsonRedisSerializer(JsonMapper mapper) {
            super(mapper);
            this.mapper = mapper;
        }

        @Override
        protected tools.jackson.databind.JavaType resolveType(byte[] source, Class<?> type) {
            return mapper.constructType(type);
        }
    }

    /**
     * 캐시 값 직렬화기. 타입 정보({@code @class})를 남기고, {@link PageJacksonModule} 로 {@code Page} 를 되읽는다.
     * 이것이 없으면 검색 캐시가 히트하는 순간 역직렬화에 실패해 500 이 된다(docs/16 B-27).
     * <p>[JA] キャッシュ値のシリアライザ。既定の {@link GenericJacksonJsonRedisSerializer} と同様に型情報を
     *      残しつつ、{@link PageJacksonModule} を追加して {@code Page} を読み戻せるようにする。
     *      これがないと検索キャッシュがヒットした瞬間にデシリアライズに失敗して 500 になる(docs/16 B-27)。
     */
    static GenericJacksonJsonRedisSerializer cacheValueSerializer() {
        return new SinglePassJsonRedisSerializer(cacheValueMapper(JsonMapper.builder()));
    }

    /**
     * {@link #cacheValueSerializer()} 의 매퍼 설정 — 테스트가 같은 설정을 다른 빌더(세는 파서 공장)에 얹는다.
     *
     * <p>⚠️ <b>Jackson 2 때의 기본값으로 시작한다</b>({@code configureForJackson2}) — 배포 중 옛 파드(Jackson 2)가 쓴 값을 새 파드가 읽는다
     * (docs/104 §2-3-3). Jackson 3 의 기본값으로는 ① 원시값 자리의 {@code null}({@code ProductSkuDto} 등 — 옛 값에 흔하다)을 거절해
     * 캐시가 히트할 때마다 읽기가 실패하고 ② 프로퍼티를 가나다순으로 써 저장 모양이 달라진다.
     * [JA] ⚠️ Jackson 2 の頃の既定値から始める — デプロイ中、古い Pod(Jackson 2)が書いた値を新しい Pod が読む。Jackson 3 の既定値では
     * ① プリミティブの位置の null を拒否してキャッシュヒットのたびに読み取りが失敗し ② プロパティをアルファベット順に書いて保存形式が変わる。
     */
    static JsonMapper cacheValueMapper(JsonMapper.Builder builder) {
        // @class 로 되살릴 수 있는 타입을 캐시가 실제로 담는 것들로만 좁힌다 — 검증기가 없으면 @class 가 가리키는 어떤 non-final 타입이든
        // 만든다(Jackson 기본 타이핑 가젯의 전형). Redis 는 클러스터 안이라 공격자가 캐시 바이트를 직접 쓸 수는 없지만, common 의
        // RedisConfig 와 같은 방어를 둔다. 허용: 우리 DTO · 엔티티(com.project.), 검색 결과의 Page(org.springframework.data.domain.PageImpl —
        // pageable · sort 는 역직렬화기가 건너뛴다), 목록(java.util. — ArrayList · Page.getContent() 의 Collections$Unmodifiable* · facet 의
        // FacetEntry 안 ArrayList), 값 타입(java.time. · BigDecimal). 그 밖(java.io · javax · com.sun · org.springframework.context …)은
        // 거절 → 역직렬화가 막힌다.
        // [JA] @class で復元できる型をキャッシュが実際に持つものだけに絞る — 検証器が無ければ任意の non-final 型を作る
        //      (Jackson デフォルトタイピングのガジェットの典型)。Redis はクラスタ内だが、common の RedisConfig と同じ防御を置く。
        PolymorphicTypeValidator ptv = BasicPolymorphicTypeValidator.builder()
                .allowIfSubType("com.project.")
                .allowIfSubType("org.springframework.data.domain.")
                .allowIfSubType("java.util.")
                .allowIfSubType("java.time.")
                .allowIfSubType(java.math.BigDecimal.class)
                .build();
        return builder.configureForJackson2()
                .addModule(new PageJacksonModule())
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                // 모르는 필드는 무시한다. 캐시는 배포를 넘어 남으므로, 상품 DTO 에 필드를 더한 배포의 롤링 중 옛 파드가 새 파드가 쓴 값을
                // 읽다(또는 필드를 지운 뒤 새 파드가 옛 값을 읽다) 상품 조회가 깨진다. DTO 마다가 아니라 직렬화기에서 한 번에 막는다.
                // [JA] 未知のフィールドは無視する。キャッシュはデプロイをまたいで残るので、DTO にフィールドを足したデプロイのローリング中に壊れる。
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .activateDefaultTypingAsProperty(ptv, DefaultTyping.NON_FINAL, "@class")
                .build();
    }
}
