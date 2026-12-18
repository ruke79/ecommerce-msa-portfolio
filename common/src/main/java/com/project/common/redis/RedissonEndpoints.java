package com.project.common.redis;

import java.io.File;
import java.net.MalformedURLException;

import org.redisson.config.BaseConfig;
import org.redisson.config.Config;
import org.redisson.config.ReadMode;
import org.redisson.config.SentinelServersConfig;
import org.redisson.config.SingleServerConfig;
import org.redisson.config.SubscriptionMode;
import org.springframework.core.env.PropertyResolver;
import org.springframework.data.redis.connection.RedisNode;

/**
 * 공용 Redis 의 Redisson 설정 — 단일 노드 또는 Sentinel({@link RedisEndpoints} 와 같은 키, docs/119 §4).
 *
 * <p>Redisson 클라이언트는 여기서만 만든다(가드 B-123). 손으로 {@code useSingleServer(spring.data.redis.host)} 로 만들면 Sentinel 값을
 * 넣어도 옛 주에 그대로 붙고, Spring Data Redis 도 그 클라이언트를 거친다(starter 의 {@code RedissonConnectionFactory}). starter 기본값은
 * <b>복제에서 읽고</b> 복제에도 연결 풀을 연다.
 *
 * <p>Sentinel 이면 읽기 · 구독 모두 주에서만({@link ReadMode#MASTER} · {@link SubscriptionMode#MASTER}) — 복제는 비동기라 방금 쓴 것을
 * 못 읽을 수 있고, 잠금 해제 알림(pub/sub)을 놓치면 잠금 대기가 시간 끝까지 간다. 복제에는 연결도 열지 않는다.
 *
 * <p>[JA] 共用 Redis の Redisson 設定 — 単一か Sentinel(RedisEndpoints と同じキー)。Redisson クライアントはここだけで作る(B-123) —
 * useSingleServer で手作りすると Sentinel の値を入れても古い主に付いたままで、Spring Data Redis もそのクライアントを通る。
 * starter の既定は複製から読む。
 * Sentinel なら読み取り · 購読とも主だけ(複製は非同期 · ロック解除通知を逃すと待ちがタイムアウトまで続く)。
 */
public final class RedissonEndpoints {

    public static final String SSL_ENABLED = "spring.data.redis.ssl.enabled";
    public static final String SSL_TRUSTSTORE = "spring.data.redis.ssl.truststore";
    public static final String SSL_KEYSTORE = "spring.data.redis.ssl.keystore";
    public static final String SSL_STORE_PASSWORD = "spring.data.redis.ssl.storePassword";

    private RedissonEndpoints() {
    }

    /** 설정에서 Redisson 설정을 만든다 — {@code Redisson.create(...)} 에 그대로 넘긴다. [JA] そのまま Redisson.create に渡す */
    public static Config config(PropertyResolver env) {
        Config config = new Config();
        boolean ssl = env.getProperty(SSL_ENABLED, Boolean.class, false);
        // 스킴은 SSL 사용 여부를 따라간다 — rediss:// 고정이면 평문 Redis 에 TLS 핸드셰이크를 시도해 기동이 죽는다(docs/14 B-14)
        // [JA] スキームは SSL の有無に従う — rediss:// 固定だと平文 Redis に TLS ハンドシェイクを試みて起動が落ちる
        String scheme = ssl ? "rediss://" : "redis://";
        String password = blankToNull(env.getProperty(RedisEndpoints.PASSWORD));
        BaseConfig<?> base;
        if (!RedisEndpoints.sentinel(env)) {
            SingleServerConfig single = config.useSingleServer()
                    .setAddress(scheme + env.getProperty(RedisEndpoints.HOST, "localhost") + ":"
                            + env.getProperty(RedisEndpoints.PORT, Integer.class, 6379))
                    .setPassword(password);
            base = single;
        } else {
            SentinelServersConfig sentinel = config.useSentinelServers()
                    .setMasterName(env.getProperty(RedisEndpoints.SENTINEL_MASTER).trim())
                    .setPassword(password)
                    .setSentinelPassword(blankToNull(env.getProperty(RedisEndpoints.SENTINEL_PASSWORD)))
                    .setReadMode(ReadMode.MASTER)
                    .setSubscriptionMode(SubscriptionMode.MASTER);
            for (RedisNode node : RedisEndpoints.nodes(env.getProperty(RedisEndpoints.SENTINEL_NODES))) {
                sentinel.addSentinelAddress(scheme + node.getHost() + ":" + node.getPort());
            }
            base = sentinel;
        }
        if (ssl) {
            applySsl(base, env);
        }
        return config;
    }

    /**
     * ⚠️ 경로가 비어 있으면 아무것도 설정하지 않는다 — JVM 기본 트러스트스토어(관리형 Redis 는 공개 CA · 클라이언트 인증서 없음).
     * 빈 문자열을 {@code new File("")} 로 감싸면 작업 디렉터리를 스토어로 넘겨 기동이 죽었다(docs/32 §4).
     * [JA] パスが空なら何も設定しない — JVM 既定のトラストストア。
     */
    private static void applySsl(BaseConfig<?> base, PropertyResolver env) {
        String truststore = env.getProperty(SSL_TRUSTSTORE);
        String keystore = env.getProperty(SSL_KEYSTORE);
        String storePassword = blankToNull(env.getProperty(SSL_STORE_PASSWORD));
        try {
            if (blankToNull(truststore) != null) {
                base.setSslTruststore(new File(truststore).toURI().toURL());
                base.setSslTruststorePassword(storePassword);
            }
            if (blankToNull(keystore) != null) {
                base.setSslKeystore(new File(keystore).toURI().toURL());
                base.setSslKeystorePassword(storePassword);
            }
        } catch (MalformedURLException e) {
            throw new IllegalStateException("Failed to load SSL certificates for Redis.", e);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
