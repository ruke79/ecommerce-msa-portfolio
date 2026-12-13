package com.project.common.redis.shard;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/**
 * 캐시층 샤드 묶음(docs/120 §4-1) — 지금 링 · 지우기만 하는 다른 링(두 링 기간, §4-4) · 샤드마다 연결 · 차단기.
 *
 * <p>읽기 · 쓰기는 <b>지금 링의 주인 하나</b>에, 지우기는 <b>두 링의 주인 모두</b>에. 샤드 목록을 바꾸는 배포는 세 단계다 — ① 읽기 · 쓰기 옛 링,
 * 지우기 두 링 ② 읽기 · 쓰기 새 링, 지우기 두 링 ③ 지우기 새 링만. 한 번에 바꾸면 롤링 중 옛 설정 파드가 옛 주인에만 지워 새 주인의 낡은 값이
 * 수명까지 남는다(2026-12-13 구현 중 발견 — {@code ShardedCacheRedisTest}). 상태층(세션 · 잠금 · 유입 제한)은 여기에 없다 — 공용 Redis({@code RedisEndpoints}) 그대로.
 *
 * <p>[JA] キャッシュ層のシャード群 — 読み書きは今のリングの主一つ、削除は二つのリングの主すべてに。状態層はここにない。
 */
public final class CacheShards {

    private final CacheShardRing current;
    private final CacheShardRing evictAlso;    // 지우기만 하는 다른 링 — 없으면 null
    // [JA] 削除だけを行うもう一つのリング — なければ null
    private final Map<String, RedisConnectionFactory> factories;
    private final Map<String, ShardBreaker> breakers;
    private final BiConsumer<String, String> evictFailure;   // (샤드, 캐시) → 계수기
    // [JA] (シャード, キャッシュ) → 計数器

    public CacheShards(CacheShardRing current, CacheShardRing evictAlso,
            Function<CacheShardRing.Shard, RedisConnectionFactory> connect,
            LongSupplier nanoTime, BiConsumer<String, String> evictFailure) {
        this.current = current;
        this.evictAlso = evictAlso;
        this.evictFailure = evictFailure;
        Map<String, RedisConnectionFactory> f = new LinkedHashMap<>();
        Map<String, ShardBreaker> b = new LinkedHashMap<>();
        for (CacheShardRing.Shard s : allShards(current, evictAlso)) {
            f.put(s.id(), connect.apply(s));
            b.put(s.id(), new ShardBreaker(nanoTime));
        }
        // 목록 순서를 지킨다(Map.copyOf 는 순서가 없다 — clean 이 훑는 순서 · 지표가 실행마다 달라진다)
        // [JA] 一覧の順序を保つ(Map.copyOf は順序がない)
        this.factories = java.util.Collections.unmodifiableMap(f);
        this.breakers = java.util.Collections.unmodifiableMap(b);
    }

    private static Collection<CacheShardRing.Shard> allShards(CacheShardRing current, CacheShardRing evictAlso) {
        Map<String, CacheShardRing.Shard> all = new LinkedHashMap<>();
        current.shards().forEach(s -> all.put(s.id(), s));
        if (evictAlso != null) {
            // 같은 id 는 지금 링의 주소를 쓴다 / [JA] 同じ id は今のリングのアドレス
            evictAlso.shards().forEach(s -> all.putIfAbsent(s.id(), s));
        }
        return all.values();
    }

    /** 읽기 · 쓰기의 주인 — 지금 링만. */
    // [JA] 読み書きの主 — 今のリングだけ。
    public String owner(byte[] key) {
        return current.ownerOf(key).id();
    }

    /** 지우기 대상 — 지금 주인 + (두 링 기간이면) 다른 링의 주인. 겹치면 하나. */
    // [JA] 削除の対象 — 今の主 + (二つのリングの期間なら)もう一つのリングの主。重なれば一つ。
    public List<String> evictTargets(byte[] key) {
        String now = current.ownerOf(key).id();
        if (evictAlso == null) return List.of(now);
        String other = evictAlso.ownerOf(key).id();
        return other.equals(now) ? List.of(now) : List.of(now, other);
    }

    /** 모든 샤드(두 링의 합) — {@code clean} 이 훑는다. */
    // [JA] 全シャード(両リングの和) — clean が走査する。
    public List<String> allIds() {
        return new ArrayList<>(factories.keySet());
    }

    public RedisConnectionFactory factory(String id) {
        return factories.get(id);
    }

    public ShardBreaker breaker(String id) {
        return breakers.get(id);
    }

    public boolean twoRings() {
        return evictAlso != null;
    }

    void countEvictFailure(String shard, String cache) {
        evictFailure.accept(shard, cache);
    }

    public String owner(String key) {
        return owner(key.getBytes(StandardCharsets.UTF_8));
    }

    public List<String> evictTargets(String key) {
        return evictTargets(key.getBytes(StandardCharsets.UTF_8));
    }

    /** 연결을 닫는다 — 빈 소멸 때. / [JA] 接続を閉じる。 */
    public void close() {
        factories.values().forEach(f -> {
            if (f instanceof org.springframework.beans.factory.DisposableBean d) {
                try {
                    d.destroy();
                } catch (Exception ignored) {
                    // 닫기 실패는 무시 — 프로세스가 끝난다 / [JA] 閉じる失敗は無視
                }
            }
        });
    }
}
