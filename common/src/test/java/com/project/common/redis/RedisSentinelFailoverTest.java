package com.project.common.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.redisson.Redisson;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.mock.env.MockEnvironment;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * 실제 Sentinel 전환(docs/119 §7) — 주 · 복제 · Sentinel 셋을 띄우고 주를 멈춘다.
 *
 * <p>앱은 Sentinel 에 주를 물어 그 주의 컨테이너 주소로 바로 붙는다 — 그 주소(도커 브리지)에 시험 프로세스가 닿지 못하는 곳에서는 건너뛴다.
 *
 * <p>[JA] 実際の Sentinel 切り替え — 主 · レプリカ · Sentinel 三つを立て主を止める。主のコンテナのアドレスに届かない環境では飛ばす。
 */
@Tag("containers")
class RedisSentinelFailoverTest {

    private static final DockerImageName IMAGE = DockerImageName.parse("redis:7-alpine");
    private static final String PASSWORD = "sentinel-test-pw";
    private static final String MASTER = "ecommerce";

    private static Network network;
    private static GenericContainer<?> primary;
    private static GenericContainer<?> replica;
    private static final List<GenericContainer<?>> sentinels = new ArrayList<>();

    @BeforeAll
    static void start() {
        network = Network.newNetwork();
        primary = redis("--requirepass", PASSWORD, "--masterauth", PASSWORD);
        primary.start();
        String primaryIp = ip(primary);
        replica = redis("--requirepass", PASSWORD, "--masterauth", PASSWORD, "--replicaof", primaryIp, "6379")
                // 동기화가 끝나기 전에 주를 멈추면 복제는 빈 채로 승격된다(docs/119 §6 3단계 — 오프셋이 같아질 때까지) [JA] 同期が終わる前に主を止めるとレプリカは空のまま昇格する
                .waitingFor(Wait.forLogMessage(".*MASTER <-> REPLICA sync: Finished with success.*", 1));
        replica.start();
        for (int i = 0; i < 3; i++) {
            // Sentinel 은 자기 설정 파일을 고쳐 쓴다 — 쓸 수 있는 곳에 만든다(docs/119 §5) [JA] Sentinel は自分の設定ファイルを書き直す — 書ける場所に作る
            String conf = "port 26379\\n"
                    + "sentinel monitor " + MASTER + " " + primaryIp + " 6379 2\\n"
                    + "sentinel auth-pass " + MASTER + " " + PASSWORD + "\\n"
                    + "sentinel down-after-milliseconds " + MASTER + " 2000\\n"
                    + "sentinel failover-timeout " + MASTER + " 10000\\n"
                    + "sentinel parallel-syncs " + MASTER + " 1\\n";
            GenericContainer<?> s = new GenericContainer<>(IMAGE)
                    .withNetwork(network)
                    .withExposedPorts(26379)
                    .withCommand("sh", "-c", "printf '" + conf + "' > /tmp/s.conf && exec redis-sentinel /tmp/s.conf")
                    .waitingFor(Wait.forLogMessage(".*Sentinel ID is.*", 1));
            s.start();
            sentinels.add(s);
        }
    }

    @AfterAll
    static void stop() {
        sentinels.forEach(GenericContainer::stop);
        if (replica != null) replica.stop();
        if (primary != null) primary.stop();
        if (network != null) network.close();
    }

    private static GenericContainer<?> redis(String... args) {
        String[] command = new String[args.length + 1];
        command[0] = "redis-server";
        System.arraycopy(args, 0, command, 1, args.length);
        GenericContainer<?> c = new GenericContainer<>(IMAGE)
                .withNetwork(network)
                .withExposedPorts(6379)
                .withCommand(command)
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
        return c;
    }

    private static String ip(GenericContainer<?> c) {
        return c.getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next().getIpAddress();
    }

    private static boolean reachable(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 1000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static MockEnvironment sentinelEnv() {
        StringBuilder nodes = new StringBuilder();
        for (GenericContainer<?> s : sentinels) {
            if (nodes.length() > 0) nodes.append(',');
            nodes.append(s.getHost()).append(':').append(s.getMappedPort(26379));
        }
        return new MockEnvironment()
                .withProperty(RedisEndpoints.SENTINEL_MASTER, MASTER)
                .withProperty(RedisEndpoints.SENTINEL_NODES, nodes.toString())
                .withProperty(RedisEndpoints.PASSWORD, PASSWORD);
    }

    @Test
    @DisplayName("주를 멈추면 Sentinel 이 복제를 승격하고 앱이 30초 안에 새 주에 쓴다 — 여러 키 Lua · pub/sub · Redisson(cart · chat · order) 도")
    void failsOverWithinThirtySeconds() throws Exception {
        assumeTrue(reachable(ip(primary), 6379), "도커 브리지 주소에 닿지 못한다 — Sentinel 이 알려 주는 주소로 붙을 수 없는 환경");

        LettuceConnectionFactory factory = new LettuceConnectionFactory(RedisEndpoints.from(sentinelEnv()),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1)).build());
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        RedisMessageListenerContainer listener = new RedisMessageListenerContainer();
        listener.setConnectionFactory(factory);
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        listener.addMessageListener((message, pattern) -> received.add(new String(message.getBody())), new ChannelTopic("fanout"));
        listener.afterPropertiesSet();
        listener.start();
        RedisSentinelWatchdog watchdog = new RedisSentinelWatchdog(List.of(factory), () -> List.of(listener), MASTER,
                Duration.ofMillis(500));
        watchdog.start();
        // cart · chat · order 의 클라이언트와 같은 설정(2026-12-17 리허설 — 손으로 만든 useSingleServer 는 옛 주에 남았다)
        // [JA] cart · chat · order のクライアントと同じ設定
        // Redisson 은 서로를 아는 Sentinel 이 둘 이상이어야 뜬다(checkSentinelsList) — 막 띄운 Sentinel 은 hello(2초)로 서로를 찾는다.
        // 운영 · 실습의 셋은 늘 서로를 안다 — 하나가 죽어도 둘이 닿으면 뜬다.
        // [JA] Redisson は互いを知る Sentinel が二つ以上で起動する — 起動直後の Sentinel は hello で互いを見つける
        long discover = System.nanoTime();
        while (sentinels.get(0).execInContainer("redis-cli", "-p", "26379", "SENTINEL", "SENTINELS", MASTER).getStdout()
                .split("\\bname\\b", -1).length - 1 < 2 && System.nanoTime() - discover < TimeUnit.SECONDS.toNanos(30)) {
            Thread.sleep(500);
        }
        RedissonClient redisson = Redisson.create(RedissonEndpoints.config(sentinelEnv()));
        try {
            redisson.getBucket("redisson:before").set("1");
            RLock lock = redisson.getLock("redisson:lock");
            lock.lock();
            lock.unlock();
            redis.opsForValue().set("before", "1");
            DefaultRedisScript<Long> twoKeys = new DefaultRedisScript<>(
                    "redis.call('SET', KEYS[1], ARGV[1]); return redis.call('INCR', KEYS[2])", Long.class);
            assertThat(redis.execute(twoKeys, List.of("lua:a", "lua:b"), "x")).isEqualTo(1L);
            Thread.sleep(500);
            redis.convertAndSend("fanout", "before");
            assertThat(received.poll(5, TimeUnit.SECONDS)).isEqualTo("before");

            // 주 멈춤 — 프로세스는 살아 있고 TCP 도 열린 채(DEBUG SLEEP · 응답 없는 노드와 같은 꼴) [JA] 主の停止 — プロセスは生きて TCP も開いたまま
            primary.getDockerClient().pauseContainerCmd(primary.getContainerId()).exec();
            long paused = System.nanoTime();
            long recovered = -1;
            int failures = 0;
            while (System.nanoTime() - paused < TimeUnit.SECONDS.toNanos(90)) {
                try {
                    redis.opsForValue().set("after", "1");
                    recovered = System.nanoTime();
                    break;
                } catch (RuntimeException e) {
                    failures++;
                    Thread.sleep(200);
                }
            }
            double seconds = recovered < 0 ? -1 : (recovered - paused) / 1e9;
            System.out.printf("[failover] 멈춤 → 첫 쓰기 성공 %.1f초 · 실패 %d번%n", seconds, failures);
            System.out.printf("[failover] Sentinel 이 아는 주 %s (원래 주 %s · 복제 %s)%n",
                    sentinels.get(0).execInContainer("redis-cli", "-p", "26379", "SENTINEL", "get-master-addr-by-name", MASTER).getStdout().replace('\n', ' '),
                    ip(primary), ip(replica));
            assertThat(recovered).as("90초 안에 쓰기가 돌아와야 한다").isPositive();
            assertThat(watchdog.changes()).as("감시가 주 변경을 봤다").isEqualTo(1);
            assertThat(seconds).as("docs/119 §7 끝난 조건 — 30초").isLessThan(30);

            // Redisson — 자기 Sentinel 구독(+switch-master) · 주기 확인으로 새 주를 찾는다(감시 RedisSentinelWatchdog 는 Lettuce 용)
            // [JA] Redisson は自前の Sentinel 購読 · 定期確認で新しい主を見つける
            long redissonRecovered = -1;
            int redissonFailures = 0;
            while (System.nanoTime() - paused < TimeUnit.SECONDS.toNanos(90)) {
                try {
                    redisson.getBucket("redisson:after").set("1");
                    redissonRecovered = System.nanoTime();
                    break;
                } catch (RuntimeException e) {
                    redissonFailures++;
                    Thread.sleep(200);
                }
            }
            double redissonSeconds = redissonRecovered < 0 ? -1 : (redissonRecovered - paused) / 1e9;
            System.out.printf("[failover] Redisson 멈춤 → 첫 쓰기 성공 %.1f초 · 실패 %d번%n", redissonSeconds, redissonFailures);
            assertThat(redissonRecovered).as("Redisson 도 90초 안에 새 주에 쓴다").isPositive();
            assertThat(redissonSeconds).as("Redisson — docs/119 §7 끝난 조건 30초").isLessThan(30);
            assertThat(redisson.<String>getBucket("redisson:before").get()).as("Redisson 은 주에서 읽는다 — 전환 전 쓰기").isEqualTo("1");
            assertThat(lock.tryLock(5, 10, TimeUnit.SECONDS)).as("새 주에서 잠금").isTrue();
            lock.unlock();

            assertThat(redis.opsForValue().get("before")).as("전환 전 쓰기가 복제에 있었다").isEqualTo("1");
            assertThat(redis.execute(twoKeys, List.of("lua:a", "lua:b"), "y")).as("여러 키 Lua 가 새 주에서").isEqualTo(2L);
            long published = System.nanoTime();
            String got = null;
            while (got == null && System.nanoTime() - published < TimeUnit.SECONDS.toNanos(30)) {
                redis.convertAndSend("fanout", "after");
                got = received.poll(1, TimeUnit.SECONDS);
            }
            System.out.printf("[failover] pub/sub 다시 받기까지 %.1f초%n", (System.nanoTime() - published) / 1e9);
            assertThat(got).as("구독이 새 주에서 다시 산다").isEqualTo("after");
        } finally {
            redisson.shutdown();
            watchdog.stop();
            primary.getDockerClient().unpauseContainerCmd(primary.getContainerId()).exec();
            listener.stop();
            listener.destroy();
            factory.destroy();
        }
    }
}
