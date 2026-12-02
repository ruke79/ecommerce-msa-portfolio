package com.project.gatewayserver.resolver;

import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.support.ConfigurationService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.util.StringUtils;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.resource.ClientResources;

/**
 * 유입 제한(RequestRateLimiter)만 <b>전용 Redis</b> 에 — {@code gateway.rate-limiter.redis.host}({@code GATEWAY_RATE_LIMITER_REDIS_HOST})가
 * 있을 때만. 없으면 지금처럼 공용 Redis(spring.data.redis.*)를 쓴다(SCG 의 기본 {@code RedisRateLimiter}).
 *
 * <h3>왜</h3>
 *
 * <p>2026-11-30 운영 HPA 소크 두 번(docs/107 §7)의 5xx 는 공용 Redis 가 0.3 ~ 0.7초 멈춘 순간에 몰렸다 — Redis 지연 모니터가
 * {@code aof-write-alone} 734ms(AOF 의 {@code write()} 가 노드 디스크에 막힘)를, 같은 분의 게이트웨이 {@code EVALSHA} 최대가 776ms 를 보였다.
 * 그동안 줄 선 요청이 한꺼번에 catalog 로 가 격벽(파드마다 25)을 넘겼다. 유입 제한 토큰은 몇 초만 사는 버려도 되는 값인데,
 * 세션 · 로그인 해제(cutoff)를 위해 AOF 를 켠 공용 Redis 에 섞여 <b>요청마다 디스크 쓰기</b>가 됐다(부하 중 초당 ~500 — RDB 도 매분).
 * 영속화 없는 전용 Redis(k8s/90 {@code ratelimit-redis})로 옮기면 게이트웨이 입구가 노드 디스크와 끊어지고, 공용 Redis 의 AOF 쓰기도 준다.
 *
 * <h3>무엇은 그대로인가</h3>
 *
 * <ul>
 *   <li>로그인 해제 확인({@code auth:cutoff})은 공용 Redis — user-service 가 거기에 쓴다. 이 클래스는 그 템플릿을 건드리지 않는다:
 *       연결 팩토리를 빈으로 내지 않는다(내면 Boot 의 공용 {@code RedisConnectionFactory} 가 {@code @ConditionalOnMissingBean} 으로 사라진다).
 *   <li>명령 타임아웃 · 연결 타임아웃은 공용과 같은 값(B-84 — 1초 아래, 넘으면 fail-open), 스크립트는 같은 빈(기동 때 글자로 고정),
 *       Lettuce {@code ClientResources} 도 공용 것 — 명령 지연 지표({@code lettuce_command_*})가 그대로 남는다(태그 remote 로 구별).
 *   <li>비밀번호는 공용과 같다(같은 Secret {@code redis-auth} — 같은 네임스페이스). 따로 주려면 {@code GATEWAY_RATE_LIMITER_REDIS_PASSWORD}.
 * </ul>
 *
 * <p>[JA] 流入制限だけを専用 Redis へ(ホストを設定したときだけ — なければ従来通り共用 Redis)。2026-11-30 の本番ソークの 5xx は共用 Redis の
 * AOF 書き込みがノードのディスクに止められた瞬間に集中した。レート制限のトークンは捨ててよい値なので永続化なしの専用 Redis へ。
 * cutoff は共用のまま。接続ファクトリーは Bean にしない(共用の自動設定が消えるため)。
 */
@Configuration(proxyBeanMethods = false)
@Conditional(RateLimiterRedisConfig.DedicatedHostSet.class)
public class RateLimiterRedisConfig {

    static final String HOST = "gateway.rate-limiter.redis.host";

    /** 빈 값 · 공백도 '없음' — ConfigMap 의 기본값이 빈 글자다({@code @ConditionalOnProperty} 는 빈 글자를 '있음' 으로 본다). [JA] 空値 · 空白も「なし」— ConfigMap の既定値が空文字だ({@code @ConditionalOnProperty} は空文字を「あり」とみなす)。 */
    static final class DedicatedHostSet implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return StringUtils.hasText(context.getEnvironment().getProperty(HOST));
        }
    }

    /** 전용 연결 — 빈 타입이 Redis 의 것이 아니라 공용 자동 설정 · 공용 템플릿 주입과 겹치지 않는다. 컨텍스트가 닫힐 때 연결을 닫는다. [JA] 専用の接続 — Bean の型が Redis のものではないので、共用の自動設定 · 共用テンプレートの注入と重ならない。コンテキストが閉じるときに接続を閉じる。 */
    public static final class DedicatedRedis implements DisposableBean {
        private final LettuceConnectionFactory factory;
        private final ReactiveStringRedisTemplate template;

        DedicatedRedis(LettuceConnectionFactory factory) {
            this.factory = factory;
            this.template = new ReactiveStringRedisTemplate(factory);
        }

        public ReactiveStringRedisTemplate template() {
            return template;
        }

        public String host() {
            return factory.getHostName();
        }

        @Override
        public void destroy() {
            factory.destroy();
        }
    }

    @Bean
    DedicatedRedis rateLimiterDedicatedRedis(
            @Value("${" + HOST + "}") String host,
            @Value("${gateway.rate-limiter.redis.port:6379}") int port,
            @Value("${gateway.rate-limiter.redis.password:${spring.data.redis.password:}}") String password,
            @Value("${spring.data.redis.timeout:500ms}") Duration timeout,
            @Value("${spring.data.redis.connect-timeout:1s}") Duration connectTimeout,
            ObjectProvider<ClientResources> clientResources) {
        RedisStandaloneConfiguration server = new RedisStandaloneConfiguration(host.trim(), port);
        if (StringUtils.hasText(password)) {
            server.setPassword(password);
        }
        LettuceClientConfiguration.LettuceClientConfigurationBuilder client = LettuceClientConfiguration.builder()
                .commandTimeout(timeout)
                .clientOptions(ClientOptions.builder()
                        .socketOptions(SocketOptions.builder().connectTimeout(connectTimeout).build())
                        .build());
        ClientResources shared = clientResources.getIfAvailable();
        if (shared != null) {
            client.clientResources(shared);
        }
        LettuceConnectionFactory factory = new LettuceConnectionFactory(server, client.build());
        factory.afterPropertiesSet();
        factory.start();
        return new DedicatedRedis(factory);
    }

    /** SCG 의 {@code redisRateLimiter}({@code @ConditionalOnMissingBean})를 대신한다 — 같은 스크립트 · 설정, 템플릿만 전용. [JA] SCG の {@code redisRateLimiter}({@code @ConditionalOnMissingBean})の代わり — 同じスクリプト · 設定で、テンプレートだけ専用。 */
    @Bean
    RedisRateLimiter redisRateLimiter(DedicatedRedis dedicated,
            @Qualifier(RateLimiterScriptConfig.SCRIPT_BEAN) RedisScript<List<Long>> script,
            ConfigurationService configurationService) {
        return new RedisRateLimiter(dedicated.template(), script, configurationService);
    }
}
