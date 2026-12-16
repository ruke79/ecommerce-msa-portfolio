package com.project.common.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.config.Config;
import org.redisson.config.ReadMode;
import org.redisson.config.SentinelServersConfig;
import org.redisson.config.SingleServerConfig;
import org.redisson.config.SubscriptionMode;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

/**
 * B-123 Redisson 클라이언트의 공용 Redis 주소(docs/119 §4) — {@link RedissonEndpoints}.
 * 실제 전환은 {@code RedisSentinelFailoverTest}(컨테이너).
 *
 * <p>[JA] Redisson クライアントの共用 Redis アドレス。実際の切り替えは RedisSentinelFailoverTest。
 */
class RedissonEndpointsTest {

    /** Redisson 의 설정 객체는 비공개 필드라 공개 게터로만 본다. [JA] 公開ゲッターだけで見る */
    private static SingleServerConfig single(Config c) {
        assertThat(c.isSentinelConfig()).isFalse();
        return (SingleServerConfig) ReflectionAccess.get(c, "singleServerConfig");
    }

    private static SentinelServersConfig sentinel(Config c) {
        assertThat(c.isSentinelConfig()).as("Sentinel 이어야 한다").isTrue();
        return (SentinelServersConfig) ReflectionAccess.get(c, "sentinelServersConfig");
    }

    @Test
    @DisplayName("마스터 이름이 없으면 지금과 같은 단일 노드 — 주소 · 비밀번호, 빈 비밀번호는 보내지 않는다")
    void singleWhenNoMaster() {
        SingleServerConfig s = single(RedissonEndpoints.config(new MockEnvironment()
                .withProperty(RedisEndpoints.HOST, "redis.redis.svc").withProperty(RedisEndpoints.PORT, "6380")
                .withProperty(RedisEndpoints.PASSWORD, "data-pw")));
        assertThat(s.getAddress()).isEqualTo("redis://redis.redis.svc:6380");
        assertThat(s.getPassword()).isEqualTo("data-pw");

        assertThat(single(RedissonEndpoints.config(new MockEnvironment().withProperty(RedisEndpoints.PASSWORD, ""))).getPassword())
                .as("빈 비밀번호 → AUTH 를 보내지 않는다").isNull();
    }

    @Test
    @DisplayName("🔴 마스터 이름이 있으면 Sentinel — 노드 셋 · 비밀번호 둘 · 읽기와 구독은 주에서만(복제 연결 없음)")
    void sentinelWhenMasterIsSet() {
        SentinelServersConfig s = sentinel(RedissonEndpoints.config(new MockEnvironment()
                .withProperty(RedisEndpoints.HOST, "redis.redis.svc")
                .withProperty(RedisEndpoints.SENTINEL_MASTER, " ecommerce ")
                .withProperty(RedisEndpoints.SENTINEL_NODES, "s-a-0:26379, s-a-1:26379,s-s-0:26379")
                .withProperty(RedisEndpoints.PASSWORD, "data-pw")
                .withProperty(RedisEndpoints.SENTINEL_PASSWORD, "sentinel-pw")));
        assertThat(s.getMasterName()).isEqualTo("ecommerce");
        assertThat(s.getSentinelAddresses()).containsExactly("redis://s-a-0:26379", "redis://s-a-1:26379", "redis://s-s-0:26379");
        assertThat(s.getPassword()).isEqualTo("data-pw");
        assertThat(s.getSentinelPassword()).isEqualTo("sentinel-pw");
        // 복제는 비동기 — 방금 쓴 것을 못 읽고, 잠금 해제 알림을 놓치면 대기가 시간 끝까지 간다(리허설: order 가 복제에서 읽었다)
        // [JA] 複製は非同期 — 書いた直後を読めず、ロック解除通知を逃すと待ちがタイムアウトまで続く
        assertThat(s.getReadMode()).isEqualTo(ReadMode.MASTER);
        assertThat(s.getSubscriptionMode()).isEqualTo(SubscriptionMode.MASTER);
        assertThat(s.isSlaveNotUsed()).as("복제에 연결 풀을 열지 않는다").isTrue();
    }

    @Test
    @DisplayName("켜는 ConfigMap 의 Sentinel 비밀번호 자리표시자 ${spring.data.redis.password} 가 Redisson 에서도 풀린다")
    void sentinelPasswordPlaceholderResolves() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("switch-systemEnvironment", Map.of(
                "SPRING_DATA_REDIS_SENTINEL_MASTER", "ecommerce",
                "SPRING_DATA_REDIS_SENTINEL_NODES", "s-a-0:26379,s-a-1:26379,s-s-0:26379",
                "SPRING_DATA_REDIS_SENTINEL_PASSWORD", "${spring.data.redis.password}",
                "SPRING_DATA_REDIS_PASSWORD", "data-pw")));
        assertThat(sentinel(RedissonEndpoints.config(env)).getSentinelPassword()).isEqualTo("data-pw");
    }

    @Test
    @DisplayName("SSL 이면 rediss:// · 스토어 경로가 비면 JVM 기본(아무것도 설정하지 않음)")
    void sslSchemeAndEmptyStores() {
        MockEnvironment env = new MockEnvironment().withProperty(RedissonEndpoints.SSL_ENABLED, "true")
                .withProperty(RedissonEndpoints.SSL_TRUSTSTORE, "").withProperty(RedissonEndpoints.SSL_KEYSTORE, "");
        SingleServerConfig s = single(RedissonEndpoints.config(env));
        assertThat(s.getAddress()).startsWith("rediss://");
        assertThat(s.getSslTruststore()).isNull();
        assertThat(s.getSslKeystore()).isNull();

        env.withProperty(RedisEndpoints.SENTINEL_MASTER, "ecommerce").withProperty(RedisEndpoints.SENTINEL_NODES, "s:26379")
                .withProperty(RedissonEndpoints.SSL_TRUSTSTORE, "/app/certs/trust.p12");
        SentinelServersConfig t = sentinel(RedissonEndpoints.config(env));
        assertThat(t.getSentinelAddresses()).containsExactly("rediss://s:26379");
        assertThat(t.getSslTruststore().toString()).endsWith("/app/certs/trust.p12");
    }

    @Test
    @DisplayName("마스터 이름만 있고 노드가 없으면 기동을 멈춘다 — 조용히 단일로 떨어지지 않는다")
    void sentinelWithoutNodesFails() {
        assertThatThrownBy(() -> RedissonEndpoints.config(new MockEnvironment().withProperty(RedisEndpoints.SENTINEL_MASTER, "ecommerce")))
                .isInstanceOf(IllegalStateException.class);
    }
}
