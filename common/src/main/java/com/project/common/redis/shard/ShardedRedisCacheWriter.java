package com.project.common.redis.shard;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.cache.BatchStrategies;
import org.springframework.data.redis.cache.CacheStatistics;
import org.springframework.data.redis.cache.CacheStatisticsCollector;
import org.springframework.data.redis.cache.RedisCacheWriter;

/**
 * 캐시층 샤드 작성기(docs/120 §4-2) — Spring 의 잠그지 않는 작성기(샤드마다 하나, {@code SCAN 500} — B-122)를 주인에 따라 고른다.
 *
 * <table>
 *   <tr><th>연산</th><th>동작</th></tr>
 *   <tr><td>get · put · putIfAbsent · retrieve · store</td><td>직렬화된 키 전체 바이트의 주인 하나(지금 링) — 캐시 이름으로 나누지 않는다
 *       (그러면 {@code search_cache} 하나가 한 샤드에 몰린다)</td></tr>
 *   <tr><td>remove</td><td>두 링의 주인 모두(§4-4)</td></tr>
 *   <tr><td>clean({@code allEntries})</td><td>모든 샤드 — 가장 느린 샤드가 전체 시간(DDIA 7장 '흩어 모으기', 대안 세대 번호는 §12-2)</td></tr>
 *   <tr><td>차단기 열림</td><td>get 은 없음(→ DB) · 쓰기는 버린다 · 지우기는 버리고 센다</td></tr>
 * </table>
 *
 * <p>지우기의 부분 실패(§12-3): 한 샤드의 지우기가 실패하면 100ms 뒤 <b>한 번 다시</b> — 그래도 실패면 계수기
 * ({@code cache_shard_evict_failures_total})를 올리고, 다른 샤드는 계속 지운 뒤 마지막에 던진다(→ {@code CacheErrorHandler} 가 경고).
 * 마지막 안전망은 수명 — 모든 캐시에 수명이 있다(B-124 ③).
 *
 * <p>[JA] シャード作成器 — 読み書きは主一つ、remove は二つのリングの主すべて、clean は全シャード。削除の部分失敗は一度だけ再試行し、
 * 数えてから最後に投げる。最後の安全網は寿命。
 */
public final class ShardedRedisCacheWriter implements RedisCacheWriter {

    private static final Logger log = LoggerFactory.getLogger(ShardedRedisCacheWriter.class);
    static final long RETRY_DELAY_MS = 100;

    private final CacheShards shards;
    private final Map<String, RedisCacheWriter> writers;
    private final CacheStatisticsCollector statistics;

    // Boot 4(Spring Data Redis 4) — nonLockingRedisCacheWriter 의 쓰기 · 지우기가 비동기로 바뀌었다: @CacheEvict 직후의 읽기가
    // 옛 값을 본다(ShardedCacheRedisTest 가 낡은 읽기 213 으로 잡았다). immediateWrites() 로 예전처럼 끝난 뒤 돌아온다.
    // [JA] Boot 4(Spring Data Redis 4) で書き込み · 削除が非同期になった — @CacheEvict 直後の読み取りが古い値を見る。immediateWrites() で従来どおり同期にする。
    public ShardedRedisCacheWriter(CacheShards shards) {
        this(shards, id -> RedisCacheWriter.create(shards.factory(id), c -> c.batchStrategy(BatchStrategies.scan(500)).immediateWrites()),
                CacheStatisticsCollector.none());
    }

    /** 시험용 — 샤드마다 작성기를 바꿔 끼운다. */
    // [JA] 試験用 — シャードごとのライターを差し替える。
    ShardedRedisCacheWriter(CacheShards shards, Function<String, RedisCacheWriter> writerFor, CacheStatisticsCollector statistics) {
        this.shards = shards;
        this.statistics = statistics;
        Map<String, RedisCacheWriter> w = new LinkedHashMap<>();
        for (String id : shards.allIds()) {
            w.put(id, writerFor.apply(id).withStatisticsCollector(statistics));
        }
        this.writers = Map.copyOf(w);
    }

    // ── 읽기 · 쓰기: 지금 링의 주인 하나 ───────────────────────────────────────────────
    // [JA] 読み書き: 今のリングの主一つ

    @Override
    public byte[] get(String name, byte[] key) {
        return get(name, key, null);
    }

    @Override
    public byte[] get(String name, byte[] key, Duration ttl) {
        String id = shards.owner(key);
        ShardBreaker b = shards.breaker(id);
        if (!b.allow()) return null;     // 열린 샤드 — 캐시 없음으로 / [JA] 開いたシャード — キャッシュなし
        try {
            byte[] v = ttl == null ? writers.get(id).get(name, key) : writers.get(id).get(name, key, ttl);
            b.success();
            return v;
        } catch (RuntimeException e) {
            b.failure();
            throw e;
        }
    }

    @Override
    public boolean supportsAsyncRetrieve() {
        return writers.values().stream().allMatch(RedisCacheWriter::supportsAsyncRetrieve);
    }

    @Override
    public CompletableFuture<byte[]> retrieve(String name, byte[] key, Duration ttl) {
        String id = shards.owner(key);
        ShardBreaker b = shards.breaker(id);
        if (!b.allow()) return CompletableFuture.completedFuture(null);
        return writers.get(id).retrieve(name, key, ttl).whenComplete((v, e) -> {
            if (e == null) b.success(); else b.failure();
        });
    }

    @Override
    public void put(String name, byte[] key, byte[] value, Duration ttl) {
        String id = shards.owner(key);
        ShardBreaker b = shards.breaker(id);
        if (!b.allow()) return;          // 버린다 — 캐시는 없어도 된다 / [JA] 捨てる
        try {
            writers.get(id).put(name, key, value, ttl);
            b.success();
        } catch (RuntimeException e) {
            b.failure();
            throw e;
        }
    }

    @Override
    public CompletableFuture<Void> store(String name, byte[] key, byte[] value, Duration ttl) {
        String id = shards.owner(key);
        ShardBreaker b = shards.breaker(id);
        if (!b.allow()) return CompletableFuture.completedFuture(null);
        return writers.get(id).store(name, key, value, ttl).whenComplete((v, e) -> {
            if (e == null) b.success(); else b.failure();
        });
    }

    @Override
    public byte[] putIfAbsent(String name, byte[] key, byte[] value, Duration ttl) {
        String id = shards.owner(key);
        ShardBreaker b = shards.breaker(id);
        if (!b.allow()) return null;
        try {
            byte[] v = writers.get(id).putIfAbsent(name, key, value, ttl);
            b.success();
            return v;
        } catch (RuntimeException e) {
            b.failure();
            throw e;
        }
    }

    // ── 지우기: 두 링의 주인 모두 · 모든 샤드 ─────────────────────────────────────────
    // [JA] 削除: 両リングの主すべて · 全シャード

    @Override
    public void evict(String name, byte[] key) {
        evict(name, shards.evictTargets(key), w -> w.evict(name, key));
    }

    @Override
    public void clear(String name, byte[] pattern) {
        evict(name, shards.allIds(), w -> w.clear(name, pattern));
    }

    private void evict(String name, List<String> targets, java.util.function.Consumer<RedisCacheWriter> op) {
        RuntimeException last = null;
        for (String id : targets) {
            ShardBreaker b = shards.breaker(id);
            if (!b.allow()) {
                // 열린 샤드의 지우기는 버리고 센다 — 돌아오면 그 동안의 낡은 값이 수명까지 보일 수 있다(§12-3)
                // [JA] 開いたシャードの削除は捨てて数える — 戻ると、その間の古い値が寿命まで見えうる(§12-3)
                shards.countEvictFailure(id, name);
                continue;
            }
            try {
                op.accept(writers.get(id));
                b.success();
            } catch (RuntimeException first) {
                b.failure();
                try {
                    Thread.sleep(RETRY_DELAY_MS);
                    op.accept(writers.get(id));
                    b.success();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    shards.countEvictFailure(id, name);
                    last = first;
                } catch (RuntimeException again) {
                    b.failure();
                    shards.countEvictFailure(id, name);
                    log.warn("캐시 샤드 지우기 실패(다시 시도 뒤) — 수명 안에 풀린다. shard={} cache={} ({})",
                            id, name, again.getClass().getSimpleName());
                    last = again;
                }
            }
        }
        if (last != null) throw last;
    }

    // ── 통계 ─────────────────────────────────────────────────────────────────────
    // [JA] 統計

    @Override
    public void clearStatistics(String name) {
        statistics.reset(name);
    }

    @Override
    public RedisCacheWriter withStatisticsCollector(CacheStatisticsCollector collector) {
        Map<String, RedisCacheWriter> current = writers;
        return new ShardedRedisCacheWriter(shards, current::get, collector);
    }

    @Override
    public CacheStatistics getCacheStatistics(String name) {
        return statistics.getCacheStatistics(name);
    }
}
