package com.project.common.redis.shard;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 캐시 샤드 지우기 실패 계수기 — 경보 {@code CacheShardEvictFailures}(observability/alert-rules.yml)가 {@code increase()} 로 본다.
 *
 * <p>기동 때 샤드마다 {@code cache="_any"} 로 0 을 만든다(B-101) — 첫 실패에 계수기가 생기면 Prometheus 가 처음 보는 값이 이미 1 이라
 * {@code increase()} 가 0 이고, 두 링 기간의 첫 지우기 실패(낡은 값이 남을 수 있는 유일한 신호)를 놓친다. 샤드 목록은 설정에서
 * 바로 읽는다 — {@link CacheShards} 가 이 계수기를 콜백으로 받으므로 그보다 먼저 생긴다.
 *
 * <p>[JA] キャッシュシャード削除失敗のカウンター — 起動時にシャードごとに 0 で作る(B-101)。初回の失敗で生まれると increase() が 0 になり、
 *      二つのリングの期間の最初の失敗(古い値が残りうる唯一の信号)を見逃す。
 */
public class CacheShardMetrics {

    static final String EVICT_FAILURES = "cache.shard.evict.failures";

    private final MeterRegistry meters;   // 없으면 아무것도 세지 않는다
    // [JA] なければ何も数えない
    private final List<String> shardIds;
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    public CacheShardMetrics(MeterRegistry meters, List<String> shardIds) {
        this.meters = meters;
        this.shardIds = List.copyOf(shardIds);
    }

    @PostConstruct
    public void registerAlertCounters() {
        for (String id : shardIds) {
            counter(id, "_any");
        }
    }

    /** 다시 시도 뒤에도 실패한 지우기 · 차단기가 열려 버린 지우기 하나. */
    // [JA] 再試行後も失敗した削除 · 遮断器が開いて捨てた削除一つ。
    public void evictFailure(String shard, String cache) {
        Counter c = counter(shard, cache);
        if (c != null) {
            c.increment();
        }
    }

    private Counter counter(String shard, String cache) {
        if (meters == null) {
            return null;
        }
        return counters.computeIfAbsent(shard + "|" + cache, k -> Counter.builder(EVICT_FAILURES)
                .description("캐시 샤드 지우기 실패(다시 시도 뒤 · 차단기 열림) — docs/120 §12-3")
                .tag("shard", shard).tag("cache", cache).register(meters));
    }
}
