package com.project.autocomplete_service.engine;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.project.autocomplete_service.config.AutocompleteProperties;

import io.lettuce.core.KeyScanCursor;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.SetArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.api.sync.RedisCommands;

/**
 * Trie 엔진 — 전용 Redis 에 세대 키(docs/105 §1 · §14-3, 원본 저장소의 세대 포인터).
 *
 * <ul>
 *   <li>빌드: 새 세대 {@code ac:g:<id>:<접두사>} = 상위 K 를 줄바꿈으로 이은 값(+ 수명 {@code generationTtl})을 모두 쓴 뒤
 *       {@code ac:current} 를 <b>한 번의 SET</b> 으로 옮긴다 — 빌드가 중간에 죽어도 반쪽 세대가 보이지 않는다. 그다음 바로 앞 세대만
 *       남기고 더 옛 세대를 지운다(되돌리기 한 번 몫).</li>
 *   <li>쓰기 전에 크기를 본다: 예상 바이트 ≤ maxmemory × {@code memoryShare}(세대 둘 + 여유) — 아니면 쓰지 않고 실패
 *       (전용 Redis 는 noeviction 이라 넘치면 쓰기가 OOM 으로 멈춘다 — 반쪽 세대를 만들지 않게 먼저 거절).</li>
 *   <li>조회: GET 하나. 지금 세대 id 는 파드 메모리에 5초.</li>
 * </ul>
 *
 * <p>[JA] Trie エンジン — 専用 Redis の世代キー。新世代を全部書いてから ac:current を一回の SET で移す(途中で落ちても半端な世代は
 * 見えない)。書く前に maxmemory × memoryShare を超えないか確かめる。照会は GET 一つ。
 */
public class TrieRedisEngine implements SuggestEngine, AutoCloseable {

    public static final String NAME = "trie";
    static final String CURRENT = "ac:current";
    static final String META = "ac:meta:";          // ac:meta:<id> → version \t builtAt \t terms
    static final String LOCK = "ac:build:lock";
    private static final int PIPELINE = 1000;

    private static final Logger log = LoggerFactory.getLogger(TrieRedisEngine.class);

    private final AutocompleteProperties props;
    private final RedisClient client;
    private volatile StatefulRedisConnection<String, String> connection;
    private volatile String cachedGen;
    private volatile long cachedAt;

    public TrieRedisEngine(AutocompleteProperties props) {
        this.props = props;
        AutocompleteProperties.Redis r = props.redis();
        RedisURI.Builder uri = RedisURI.builder().withHost(r.host()).withPort(r.port()).withSsl(r.ssl())
                .withTimeout(r.timeout());
        if (!r.password().isEmpty()) {
            uri.withPassword(r.password().toCharArray());
        }
        this.client = RedisClient.create(uri.build());
    }

    static String key(String gen, String prefix) {
        return "ac:g:" + gen + ":" + prefix;
    }

    private final java.util.concurrent.locks.ReentrantLock connectLock = new java.util.concurrent.locks.ReentrantLock();

    private RedisCommands<String, String> sync() {
        StatefulRedisConnection<String, String> c = connection;
        if (c == null || !c.isOpen()) {
            // 연결(네트워크 I/O)하는 동안 — synchronized 면 가상 스레드가 캐리어를 붙잡는다(pinning, docs/75 §5). Redis 가 죽어 있으면
            // 요청마다 여기서 연결을 다시 시도하니 1 코어 파드 전체가 멈출 수 있다. [JA] 接続中は ReentrantLock — synchronized だと pinning。
            connectLock.lock();
            try {
                c = connection;
                if (c == null || !c.isOpen()) {
                    c = client.connect();
                    connection = c;
                }
            } finally {
                connectLock.unlock();
            }
        }
        return c.sync();
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean deployed() {
        return props.redis().enabled();
    }

    @Override
    public List<String> suggest(String prefix, int limit) {
        String gen = currentId();
        if (gen == null) {
            return List.of();
        }
        String v = sync().get(key(gen, PrefixTable.keyOf(prefix, props.maxPrefix())));
        if (v == null || v.isEmpty()) {
            return List.of();
        }
        return PrefixTable.filter(Arrays.asList(v.split("\n")), prefix, limit, props.maxPrefix());
    }

    private String currentId() {
        long now = System.nanoTime();
        String g = cachedGen;
        if (g != null && now - cachedAt < TimeUnit.SECONDS.toNanos(5)) {
            return g;
        }
        g = sync().get(CURRENT);
        cachedGen = g;
        cachedAt = now;
        return g;
    }

    @Override
    public Generation current() {
        String id = sync().get(CURRENT);
        if (id == null) {
            return null;
        }
        String meta = sync().get(META + id);
        if (meta == null) {
            return new Generation(id, null, null, 0);
        }
        String[] f = meta.split("\t");
        return new Generation(id, f[0], Instant.parse(f[1]), Integer.parseInt(f[2]));
    }

    /** 여러 파드 가운데 하나만 빌드한다 — 잡으면 true. [JA] 複数 Pod のうち一つだけがビルドする。 */
    public boolean tryLock(String owner, Duration ttl) {
        return "OK".equals(sync().set(LOCK, owner, SetArgs.Builder.nx().px(ttl.toMillis())));
    }

    public void unlock(String owner) {
        if (owner.equals(sync().get(LOCK))) {
            sync().del(LOCK);
        }
    }

    static long estimateBytes(Map<String, List<String>> prefixes, String gen) {
        long bytes = 0;
        int keyBase = key(gen, "").length();
        for (Map.Entry<String, List<String>> e : prefixes.entrySet()) {
            bytes += 72 + keyBase + e.getKey().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            for (String t : e.getValue()) {
                bytes += t.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1;
            }
        }
        return bytes;
    }

    long maxMemory() {
        String info = sync().info("memory");
        for (String line : info.split("\r?\n")) {
            if (line.startsWith("maxmemory:")) {
                return Long.parseLong(line.substring("maxmemory:".length()).trim());
            }
        }
        return 0;
    }

    @Override
    public Generation build(PrefixTable table, String version) {
        String gen = Long.toString(System.currentTimeMillis(), 36);
        long estimate = estimateBytes(table.prefixes(), gen);
        long max = maxMemory();
        if (max > 0 && estimate > max * props.redis().memoryShare()) {
            throw new IllegalStateException("Trie 세대 예상 " + estimate + " 바이트 > maxmemory " + max + " × "
                    + props.redis().memoryShare() + " — 쓰지 않는다(지금 세대 그대로)");
        }
        String previous = sync().get(CURRENT);
        RedisAsyncCommands<String, String> async = connection.async();
        long ttl = props.redis().generationTtl().toSeconds();
        List<RedisFuture<String>> pending = new ArrayList<>(PIPELINE);
        try {
            for (Map.Entry<String, List<String>> e : table.prefixes().entrySet()) {
                pending.add(async.set(key(gen, e.getKey()), String.join("\n", e.getValue()), SetArgs.Builder.ex(ttl)));
                if (pending.size() >= PIPELINE) {
                    await(pending);
                }
            }
            await(pending);
        } catch (RuntimeException e) {
            // 쓰다 멈췄다 — ac:current 는 옛 세대 그대로. 반쪽 세대는 지운다(남아도 수명이 지나면 사라진다).
            // [JA] 書き込み途中で止まった — ac:current は旧世代のまま。半端な世代は削除する(残っても寿命が過ぎれば消える)。
            dropGeneration(gen);
            throw e;
        }
        Instant builtAt = Instant.now();
        sync().set(META + gen, version + "\t" + builtAt + "\t" + table.terms().size(), SetArgs.Builder.ex(ttl));
        sync().set(CURRENT, gen);
        cachedGen = null;
        dropOlderThan(previous, gen);
        log.info("자동완성 Trie 세대 {} — 검색어 {} · 접두사 {} · 약 {}KB (원본 {})", gen, table.terms().size(),
                table.prefixes().size(), estimate / 1024, version);
        return new Generation(gen, version, builtAt, table.terms().size());
    }

    private static void await(List<RedisFuture<String>> pending) {
        for (RedisFuture<String> f : pending) {
            try {
                f.get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("Trie 세대 쓰기 실패: " + e.getClass().getSimpleName(), e);
            }
        }
        pending.clear();
    }

    /** 지금(keep) · 바로 앞(previous) 밖의 세대를 지운다. [JA] 今(keep) · 直前(previous)以外の世代を削除する。 */
    private void dropOlderThan(String previous, String keep) {
        for (String g : generations()) {
            if (!g.equals(keep) && !g.equals(previous)) {
                dropGeneration(g);
            }
        }
    }

    List<String> generations() {
        List<String> out = new ArrayList<>();
        ScanCursor cursor = ScanCursor.INITIAL;
        do {
            KeyScanCursor<String> page = sync().scan(cursor, ScanArgs.Builder.matches(META + "*").limit(500));
            for (String k : page.getKeys()) {
                out.add(k.substring(META.length()));
            }
            cursor = page;
        } while (!cursor.isFinished());
        return out;
    }

    void dropGeneration(String gen) {
        ScanCursor cursor = ScanCursor.INITIAL;
        do {
            KeyScanCursor<String> page = sync().scan(cursor, ScanArgs.Builder.matches("ac:g:" + gen + ":*").limit(1000));
            if (!page.getKeys().isEmpty()) {
                sync().unlink(page.getKeys().toArray(String[]::new));
            }
            cursor = page;
        } while (!cursor.isFinished());
        sync().del(META + gen);
    }

    @Override
    public void close() {
        StatefulRedisConnection<String, String> c = connection;
        if (c != null) {
            c.close();
        }
        client.shutdown();
    }
}
