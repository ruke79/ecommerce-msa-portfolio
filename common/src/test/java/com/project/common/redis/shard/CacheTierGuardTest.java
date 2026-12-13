package com.project.common.redis.shard;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 가드 B-124(docs/120 §5) — 캐시층과 상태층을 섞지 않는다.
 * <ol>
 *   <li>Spring 캐시 관리자({@code RedisCacheManager})는 catalog 하나 · 그 작성기는 샤드 작성기를 고를 수 있어야 한다, 장바구니 캐시는
 *       {@code CartCacheStore} 로만(공용 {@code redisTemplate} 에 직접 쓰지 않는다)
 *   <li>{@code CacheShards} 를 쓰는 코드에 Lua · 잠금({@code SET NX}) · pub/sub 금지 — 캐시 샤드는 잃어도 되고 샤드 수가 바뀌면 주인이 옮는다
 *   <li>수명 없는 캐시 설정 금지 — {@code defaultCacheConfig()} 사슬에는 {@code entryTtl} (수명 없는 키는 샤드를 바꿀 때 옛 샤드에 영원히 남는다)
 *   <li>매니페스트의 {@code CACHE_REDIS_SHARDS*} 값은 비었거나 {@code id@이름:포트} — IP 금지, 이름은 k8s/90 의 Service
 *   <li>k8s/90 의 캐시 샤드는 캐시답게 — 영속화 없음 · {@code allkeys-lru} · PVC 없음
 * </ol>
 * [JA] ガード B-124 — キャッシュ層と状態層を混ぜない。キャッシュマネージャは catalog 一つ、カートは CartCacheStore だけ、シャードに Lua ·
 * ロック · pub/sub 禁止、寿命なし禁止、マニフェストの値は名前、キャッシュシャードは永続化なし · allkeys-lru。
 */
@DisplayName("B-124 — 캐시층 샤드: 관리자 하나 · 장바구니 입구 하나 · Lua/잠금/pubsub 없음 · 수명 · 이름 주소 · 캐시다운 Redis")
class CacheTierGuardTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean notCopy(Path relative) {
        String s = "/" + relative.toString().replace('\\', '/');
        return !s.contains("/build/") && !s.contains("/bin/") && !s.contains("/.");
    }

    private static List<Path> mainJava() throws IOException {
        try (Stream<Path> files = Files.walk(repoRoot())) {
            return files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> notCopy(repoRoot().relativize(p)))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/main/java/"))
                    .toList();
        }
    }

    /** 주석을 뺀 코드 — 설명 글의 낱말에 걸리지 않게. */
    // [JA] コメントを除いたコード — 説明文の単語に引っかからないように。
    private static String code(Path p) throws IOException {
        StringBuilder sb = new StringBuilder();
        boolean block = false;
        for (String line : Files.readAllLines(p)) {
            String t = line.trim();
            if (block) {
                if (t.contains("*/")) block = false;
                continue;
            }
            if (t.startsWith("/*")) {
                block = !t.contains("*/");
                continue;
            }
            if (t.startsWith("//") || t.startsWith("*")) continue;
            int c = line.indexOf("//");
            sb.append(c >= 0 && !line.substring(0, c).contains("\"") ? line.substring(0, c) : line).append('\n');
        }
        return sb.toString();
    }

    private static String rel(Path p) {
        return repoRoot().relativize(p).toString().replace('\\', '/');
    }

    @Test
    @DisplayName("① 캐시 관리자는 catalog 하나(샤드 작성기를 고른다) · 장바구니 캐시는 CartCacheStore 로만")
    void oneManagerOneCartEntry() throws IOException {
        List<String> managers = new ArrayList<>();
        for (Path p : mainJava()) {
            String c = code(p);
            if (Pattern.compile("new\\s+(?:[\\w.]+\\.)?RedisCacheManager\\b|RedisCacheManager\\s*\\.\\s*(builder|create)\\b|@(?:[\\w.]+\\.)?EnableCaching\\b").matcher(c).find()) {
                managers.add(rel(p));
            }
        }
        assertThat(managers).as("캐시 관리자 · @EnableCaching 이 있는 파일 — catalog 밖에서 생기면 공용 Redis 에 캐시가 다시 쌓인다")
                .containsExactly("catalog-service/src/main/java/com/project/catalog_service/config/redis/RedisCacheConfig.java");
        String catalog = code(repoRoot().resolve(managers.get(0)));
        assertThat(catalog).contains("new com.project.common.redis.shard.ShardedRedisCacheWriter(shards)");

        String cart = code(repoRoot().resolve("cart-service/src/main/java/com/project/cart_service/service/CartService.java"));
        assertThat(cart).as("장바구니 캐시를 공용 redisTemplate 에 직접 — CartCacheStore 를 거치지 않는다")
                .doesNotContainPattern("redisTemplate\\s*\\.\\s*(opsForValue|delete|opsForHash|expire)");
    }

    @Test
    @DisplayName("② CacheShards 를 쓰는 코드에 Lua · 잠금 · pub/sub 없음")
    void noLuaLocksPubSubOnShards() throws IOException {
        List<String> bad = new ArrayList<>();
        for (Path p : mainJava()) {
            String c = code(p);
            if (!c.contains("CacheShards")) continue;
            Matcher m = Pattern.compile("RedisScript|\\bEVAL|setIfAbsent|setNX|convertAndSend|\\bsubscribe\\(|RedisMessageListenerContainer|executePipelined").matcher(c);
            while (m.find()) bad.add(rel(p) + ": " + m.group());
        }
        assertThat(bad).isEmpty();
    }

    @Test
    @DisplayName("③ 수명 없는 캐시 설정 없음 — defaultCacheConfig() 사슬에 entryTtl")
    void everyCacheConfigHasTtl() throws IOException {
        List<String> bad = new ArrayList<>();
        for (Path p : mainJava()) {
            String c = code(p);
            Matcher m = Pattern.compile("defaultCacheConfig\\(\\)[^;]*;").matcher(c);
            while (m.find()) {
                if (!m.group().contains("entryTtl")) bad.add(rel(p) + ": " + m.group().replaceAll("\\s+", " "));
            }
        }
        assertThat(bad).isEmpty();
    }

    @Test
    @DisplayName("④ 매니페스트의 CACHE_REDIS_SHARDS* — 비었거나 id@이름:포트, IP 없음, 이름은 k8s/90 의 Service")
    void manifestShardsAreNames() throws IOException {
        String infra = Files.readString(repoRoot().resolve("k8s/90-dev-infra.yaml"));
        Pattern value = Pattern.compile("(CACHE_REDIS_SHARDS(?:_EVICT_ALSO)?)\\s*[:=]\\s*\"?([^\"\\n]*)\"?");
        int seen = 0;
        List<Path> yamls;
        try (Stream<Path> files = Files.walk(repoRoot())) {
            yamls = files.filter(p -> p.toString().endsWith(".yaml") || p.toString().endsWith(".yml"))
                    .filter(p -> notCopy(repoRoot().relativize(p)))
                    .filter(p -> rel(p).startsWith("k8s"))
                    .toList();
        }
        for (Path p : yamls) {
            Matcher m = value.matcher(Files.readString(p));
            while (m.find()) {
                seen++;
                String v = m.group(2).trim();
                if (v.isEmpty() || v.equals("-")) continue;
                if (m.group(1).equals("CACHE_REDIS_SHARDS") && v.startsWith("\"")) v = v.substring(1);
                for (CacheShardRing.Shard s : CacheShardRing.parse(v)) {
                    assertThat(s.host()).as("%s — IP 금지", rel(p)).doesNotMatch("\\d{1,3}(\\.\\d{1,3}){3}");
                    String service = s.host().split("\\.")[0];
                    assertThat(infra).as("%s — %s 는 k8s/90 의 Service 여야", rel(p), service)
                            .containsPattern("(?s)kind: Service\\s*\\nmetadata:\\s*\\n\\s*name: " + Pattern.quote(service) + "\\b");
                }
            }
        }
        assertThat(seen).as("k8s/10 에 두 키(빈 값이라도)").isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("⑤ k8s/90 의 캐시 샤드는 영속화 없음 · allkeys-lru · PVC 없음")
    void cacheShardsAreCacheLike() throws IOException {
        String infra = Files.readString(repoRoot().resolve("k8s/90-dev-infra.yaml"));
        List<String> docs = new ArrayList<>();
        for (String d : infra.split("(?m)^---\\s*$")) {
            if (d.contains("ecommerce.io/infra: cache-redis")) docs.add(d);
        }
        assertThat(docs).as("cache-redis 블록(Deployment · Service)").hasSizeGreaterThanOrEqualTo(2);
        for (String d : docs) {
            assertThat(d).doesNotContain("PersistentVolumeClaim", "persistentVolumeClaim");
            if (d.contains("kind: Deployment")) {
                assertThat(d).contains("\"--appendonly\", \"no\"", "\"--save\", \"\"", "\"allkeys-lru\"", "--maxmemory");
            }
        }
    }
}
