package com.project.common.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConfiguration;
import org.springframework.data.redis.connection.RedisNode;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

/**
 * 공용 Redis 주소(단일 · Sentinel)와 Sentinel 감시(docs/119 §4). 실제 전환은 {@code RedisSentinelFailoverTest}(containers).
 * [JA] 共用 Redis のアドレスと Sentinel の監視。実際の切り替えは RedisSentinelFailoverTest。
 */
class RedisEndpointsTest {

    @Test
    @DisplayName("마스터 이름이 없으면 지금과 같은 단일 노드 — 호스트 · 포트 · 비밀번호")
    void standaloneWithoutSentinel() {
        RedisConfiguration c = RedisEndpoints.from(new MockEnvironment()
                .withProperty(RedisEndpoints.HOST, "redis.redis.svc.cluster.local")
                .withProperty(RedisEndpoints.PORT, "6380")
                .withProperty(RedisEndpoints.PASSWORD, "pw"));
        assertThat(c).isInstanceOf(RedisStandaloneConfiguration.class);
        RedisStandaloneConfiguration single = (RedisStandaloneConfiguration) c;
        assertThat(single.getHostName()).isEqualTo("redis.redis.svc.cluster.local");
        assertThat(single.getPort()).isEqualTo(6380);
        assertThat(single.getPassword().get()).containsExactly('p', 'w');
    }

    @Test
    @DisplayName("빈칸뿐인 마스터 이름도 단일 노드")
    void blankMasterIsStandalone() {
        assertThat(RedisEndpoints.from(new MockEnvironment().withProperty(RedisEndpoints.SENTINEL_MASTER, "  ")))
                .isInstanceOf(RedisStandaloneConfiguration.class);
    }

    @Test
    @DisplayName("마스터 이름이 있으면 Sentinel — 노드 셋 · 데이터 노드 비밀번호 · Sentinel 비밀번호")
    void sentinelWhenMasterIsSet() {
        RedisConfiguration c = RedisEndpoints.from(new MockEnvironment()
                .withProperty(RedisEndpoints.SENTINEL_MASTER, " ecommerce ")
                .withProperty(RedisEndpoints.SENTINEL_NODES, "s-a-0:26379, s-a-1:26379 ,s-d-0:26379")
                .withProperty(RedisEndpoints.PASSWORD, "data-pw")
                .withProperty(RedisEndpoints.SENTINEL_PASSWORD, "sentinel-pw"));
        assertThat(c).isInstanceOf(RedisSentinelConfiguration.class);
        RedisSentinelConfiguration s = (RedisSentinelConfiguration) c;
        assertThat(s.getMaster().getName()).isEqualTo("ecommerce");
        assertThat(s.getSentinels()).extracting(RedisNode::getHost).containsExactlyInAnyOrder("s-a-0", "s-a-1", "s-d-0");
        assertThat(s.getSentinels()).extracting(RedisNode::getPort).containsOnly(26379);
        assertThat(new String(s.getPassword().get())).isEqualTo("data-pw");
        assertThat(new String(s.getSentinelPassword().get())).isEqualTo("sentinel-pw");
    }

    @Test
    @DisplayName("마스터 이름이 있는데 노드가 없거나 포트가 없으면 기동을 멈춘다 — 조용히 단일로 떨어지지 않는다")
    void sentinelNeedsNodes() {
        assertThatThrownBy(() -> RedisEndpoints.from(new MockEnvironment()
                .withProperty(RedisEndpoints.SENTINEL_MASTER, "ecommerce")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(RedisEndpoints.SENTINEL_NODES);
        assertThatThrownBy(() -> RedisEndpoints.from(new MockEnvironment()
                .withProperty(RedisEndpoints.SENTINEL_MASTER, "ecommerce")
                .withProperty(RedisEndpoints.SENTINEL_NODES, "s-a-0")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("host:port");
    }

    /** 켜는 창의 ConfigMap 값 셋 — 비밀번호는 Secret 의 값을 자리표시자로 가리킨다(ConfigMap 에 비밀을 두지 않는다, docs/119 §6). */
    // [JA] 有効にする窓の ConfigMap の値三つ — パスワードは Secret の値をプレースホルダーで指す(ConfigMap に秘密を置かない)
    private static final Map<String, Object> SWITCH_ENV = Map.of(
            "SPRING_DATA_REDIS_SENTINEL_MASTER", "ecommerce",
            "SPRING_DATA_REDIS_SENTINEL_NODES", "s-a-0:26379,s-a-1:26379,s-s-0:26379",
            "SPRING_DATA_REDIS_SENTINEL_PASSWORD", "${spring.data.redis.password}",
            "SPRING_DATA_REDIS_PASSWORD", "data-pw");

    @Test
    @DisplayName("켜는 ConfigMap 의 Sentinel 비밀번호 자리표시자 ${spring.data.redis.password} 는 Secret 의 값으로 풀린다 — 도우미 · Boot 자동 구성 둘 다")
    void sentinelPasswordPlaceholderResolvesFromSecret() {
        // 클러스터처럼 환경 변수 이름(SPRING_DATA_…)으로 — envFrom 의 ConfigMap · Secret 이 이렇게 들어온다
        // [JA] クラスタと同じく環境変数名で — envFrom の ConfigMap · Secret はこの形で入る
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("switch-systemEnvironment", SWITCH_ENV));
        RedisSentinelConfiguration s = (RedisSentinelConfiguration) RedisEndpoints.from(env);
        assertThat(new String(s.getSentinelPassword().get())).isEqualTo("data-pw");
        assertThat(new String(s.getPassword().get())).isEqualTo("data-pw");

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                        .addFirst(new SystemEnvironmentPropertySource("switch-systemEnvironment", SWITCH_ENV)))
                .run(ctx -> {
                    assertThat(ctx.getStartupFailure()).isNull();
                    RedisSentinelConfiguration boot = ctx.getBean(LettuceConnectionFactory.class).getSentinelConfiguration();
                    assertThat(boot.getMaster().getName()).isEqualTo("ecommerce");
                    assertThat(new String(boot.getSentinelPassword().get())).as("cart · chat · notification · gateway").isEqualTo("data-pw");
                });
    }

    @Test
    @DisplayName("🔴 Boot 자동 구성은 빈 마스터 이름에 기동이 깨진다(단일로 물러나지 않는다) — ConfigMap 에 빈 SPRING_DATA_REDIS_SENTINEL_* 를 두면 안 되는 까닭")
    void bootTreatsEmptyMasterAsSentinel() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
                .withPropertyValues("spring.data.redis.sentinel.master=", "spring.data.redis.sentinel.nodes=")
                .run(ctx -> assertThat(ctx.getStartupFailure()).as("빈 값이면 cart · chat · notification · gateway 가 뜨지 못한다").isNotNull());
    }

    @Test
    @DisplayName("감시 자동 구성 — 마스터 이름이 있을 때만 · Sentinel 을 아는 팩토리만 고른다")
    void watchdogOnlyWithSentinel() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class, RedisSentinelWatchdogAutoConfiguration.class));
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(RedisSentinelWatchdog.class));
        // 빈칸 이름 — Boot 쪽은 위 시험대로 깨지므로 감시 조건만 본다 [JA] 空白の名前 — Boot 側は上の試験どおり壊れるので監視の条件だけ見る
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RedisSentinelWatchdogAutoConfiguration.class))
                .withPropertyValues("spring.data.redis.sentinel.master= ")
                .run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(RedisSentinelWatchdog.class));
        runner.withPropertyValues("spring.data.redis.sentinel.master=ecommerce", "spring.data.redis.sentinel.nodes=s-a-0:26379")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(RedisSentinelWatchdog.class);
                    assertThat(ctx.getBean(LettuceConnectionFactory.class).isRedisSentinelAware()).isTrue();
                });
    }

    /** 감시 한 회차 — Sentinel 의 대답을 차례로 준다. [JA] 監視の一回 — Sentinel の答えを順に与える */
    static final class ScriptedWatchdog extends RedisSentinelWatchdog {
        final Deque<String> answers = new ArrayDeque<>();

        ScriptedWatchdog(List<LettuceConnectionFactory> factories, List<RedisMessageListenerContainer> listeners) {
            super(factories, () -> listeners, "ecommerce", java.time.Duration.ofSeconds(1));
        }

        @Override
        String lookup() {
            return answers.poll();
        }
    }

    static final class CountingFactory extends LettuceConnectionFactory {
        final AtomicInteger resets = new AtomicInteger();

        @Override
        public void resetConnection() {
            resets.incrementAndGet();
        }
    }

    static final class CountingListener extends RedisMessageListenerContainer {
        final AtomicInteger restarts = new AtomicInteger();

        @Override
        public void stop() {
        }

        @Override
        public void start() {
            restarts.incrementAndGet();
        }
    }

    @Test
    @DisplayName("🔴 주가 바뀔 때만 연결을 버리고 구독을 다시 한다 — 첫 대답 · 같은 주 · Sentinel 무응답은 그대로")
    void watchdogResetsOnlyOnChange() {
        CountingFactory factory = new CountingFactory();
        CountingListener listener = new CountingListener();
        ScriptedWatchdog w = new ScriptedWatchdog(List.of(factory), List.of(listener));
        w.answers.addAll(List.of("10.0.0.1:6379", "10.0.0.1:6379"));
        w.check();
        w.check();
        w.check(); // 무응답(null) [JA] 無応答
        assertThat(factory.resets).as("첫 대답 · 같은 주 · 무응답").hasValue(0);
        assertThat(listener.restarts).hasValue(0);

        w.answers.addAll(List.of("10.0.0.2:6379", "10.0.0.2:6379"));
        w.check();
        assertThat(factory.resets).as("주가 바뀌었다").hasValue(1);
        assertThat(listener.restarts).as("구독을 다시").hasValue(1);
        assertThat(w.changes()).isEqualTo(1);
        w.check();
        assertThat(factory.resets).as("바뀐 뒤 같은 주").hasValue(1);
    }
}
