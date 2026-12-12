package com.project.common.redis;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.RedisSentinelConnection;
import org.springframework.data.redis.connection.RedisServer;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Sentinel 이 주를 바꾸면 연결을 새로 맺는다(docs/119 §4).
 *
 * <p>🐛 2026-12-13 컨테이너 시험(RedisSentinelFailoverTest): 주를 멈추자(프로세스 · TCP 는 산 채 — {@code DEBUG SLEEP} · 응답 없는 노드)
 * Sentinel 은 몇 초 만에 복제를 승격했는데 앱은 <b>90초 내내</b> 옛 주에 붙어 시간 초과만 냈다. Lettuce 는 연결이 끊길 때만 Sentinel 에
 * 주를 다시 묻고, 멈춘 주는 연결을 끊지 않는다. pub/sub 연결은 명령도 보내지 않아 시간 초과조차 없다.
 *
 * <p>그래서 이것이 {@code interval} 마다 Sentinel 에 주를 묻고, 바뀌면 ① 데이터 연결을 버리고({@link LettuceConnectionFactory#resetConnection()} —
 * 다음 명령이 Sentinel 에 다시 묻는다) ② 구독 컨테이너를 다시 시작한다(새 주에서 다시 구독). 명령마다 PING 하는
 * {@code validateConnection} 은 왕복이 둘이 되고 pub/sub 은 못 고친다.
 *
 * <p>[JA] Sentinel が主を替えたら接続を張り直す。主を止めると(プロセス · TCP は生きたまま)Sentinel は数秒で昇格したのに、アプリは 90 秒ずっと
 * 古い主でタイムアウトし続けた — Lettuce は接続が切れたときだけ主を問い直す。ここが一定間隔で Sentinel に主を聞き、替われば
 * データ接続を捨て購読コンテナを再起動する。
 */
public class RedisSentinelWatchdog implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RedisSentinelWatchdog.class);

    private final List<LettuceConnectionFactory> factories;
    private final Supplier<List<RedisMessageListenerContainer>> listeners;
    private final String master;
    private final Duration interval;
    private final AtomicInteger changes = new AtomicInteger();
    private volatile String current;
    private volatile ScheduledExecutorService executor;

    public RedisSentinelWatchdog(List<LettuceConnectionFactory> factories, Supplier<List<RedisMessageListenerContainer>> listeners,
            String master, Duration interval) {
        this.factories = List.copyOf(factories);
        this.listeners = listeners;
        this.master = master;
        this.interval = interval;
    }

    /** 한 번 묻고 바뀌었으면 연결을 새로 맺는다 — 시험이 직접 부른다. [JA] 一度聞き、替わっていれば張り直す */
    public void check() {
        String now = lookup();
        if (now == null) {
            return; // Sentinel 에 닿지 못함 — 다음 회차(지금 연결은 그대로) [JA] Sentinel に届かない — 次の回(今の接続はそのまま)
        }
        String before = current;
        current = now;
        if (before == null || before.equals(now)) {
            return;
        }
        changes.incrementAndGet();
        log.warn("Redis 주가 바뀌었다 {} → {} (Sentinel {}) — 연결을 새로 맺고 구독을 다시 한다", before, now, master);
        for (LettuceConnectionFactory factory : factories) {
            factory.resetConnection();
        }
        for (RedisMessageListenerContainer container : listeners.get()) {
            try {
                container.stop();
                container.start();
            } catch (RuntimeException e) {
                log.warn("구독 컨테이너를 다시 시작하지 못했다 — 다음 회차에 다시: {}", e.toString());
                current = before; // 다음 회차에 다시 시도하게 [JA] 次の回にもう一度試すように
            }
        }
    }

    /** Sentinel 이 아는 지금 주({@code 호스트:포트}) — 닿지 못하면 null. [JA] Sentinel が知る今の主 — 届かなければ null。 */
    String lookup() {
        try (RedisSentinelConnection sentinel = factories.get(0).getSentinelConnection()) {
            for (RedisServer server : sentinel.masters()) {
                if (master.equals(server.getName())) {
                    return server.getHost() + ":" + server.getPort();
                }
            }
        } catch (Exception e) {
            log.debug("Sentinel 에 주를 묻지 못했다: {}", e.toString());
        }
        return null;
    }

    /** 지금까지 본 주 변경 수 — 시험 · 진단용. [JA] これまで見た主の変更数 — 試験 · 診断用。 */
    public int changes() {
        return changes.get();
    }

    @Override
    public void start() {
        if (factories.isEmpty()) {
            // 공용 Redis 를 Sentinel 로 쓰는 팩토리가 없는 서비스(설정 ConfigMap 은 모든 서비스가 함께 읽는다) — 할 일이 없다
            // [JA] 共用 Redis を Sentinel で使うファクトリがないサービス(ConfigMap は全サービス共通)— 何もしない
            return;
        }
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "redis-sentinel-watchdog");
            t.setDaemon(true);
            return t;
        });
        long millis = interval.toMillis();
        exec.scheduleWithFixedDelay(() -> {
            try {
                check();
            } catch (RuntimeException e) {
                log.warn("Redis Sentinel 감시 한 회차 실패: {}", e.toString());
            }
        }, 0, millis, TimeUnit.MILLISECONDS);
        executor = exec;
    }

    @Override
    public void stop() {
        ScheduledExecutorService exec = executor;
        executor = null;
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }

    /** 연결 팩토리 · 구독 컨테이너보다 늦게 시작하고 먼저 멈춘다. [JA] 接続ファクトリ · 購読コンテナより後に始め先に止まる。 */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }
}
