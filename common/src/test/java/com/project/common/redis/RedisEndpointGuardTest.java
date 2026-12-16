package com.project.common.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B-123 공용 Redis 주소는 {@link RedisEndpoints} 에서만(docs/119 §4).
 *
 * <p>손으로 만든 {@code RedisStandaloneConfiguration} 은 {@code spring.data.redis.sentinel.*} 를 읽지 않는다 — Sentinel 로 바꿔도 그 서비스만
 * 옛 단일 주소에 붙어, 주가 바뀌면 혼자 멈춘다. 전용 Redis(게이트웨이 유입 제한 · 자동완성 Trie)는 대상이 아니다(docs/119 §1).
 * 그리고 매니페스트에 빈 {@code SPRING_DATA_REDIS_SENTINEL_*} 를 두지 않는다 — Boot 자동 구성은 빈 마스터 이름도 Sentinel 로 본다
 * ({@code RedisEndpointsTest.bootTreatsEmptyMasterAsSentinel}).
 *
 * <p>[JA] 共用 Redis のアドレスは RedisEndpoints でだけ作る。手作りの単一設定は sentinel 設定を読まず、そのサービスだけ古い主に残る。
 * マニフェストに空の SPRING_DATA_REDIS_SENTINEL_* を置かない — Boot は空のマスター名も Sentinel とみなす。
 */
class RedisEndpointGuardTest {

    /** 전용 Redis — 공용 Sentinel 대상 밖(docs/119 §1). [JA] 専用 Redis — 共用 Sentinel の対象外。 */
    private static final Set<String> DEDICATED = Set.of(
            "common/src/main/java/com/project/common/redis/RedisEndpoints.java",
            "common/src/main/java/com/project/common/redis/RedissonEndpoints.java",
            "gateway-server/src/main/java/com/project/gatewayserver/resolver/RateLimiterRedisConfig.java",
            "autocomplete-service/src/main/java/com/project/autocomplete_service/engine/TrieRedisEngine.java",
            // 캐시층 샤드(docs/120 C1) — 공용 Redis 가 아니라 CACHE_REDIS_SHARDS 의 전용 Redis 들(캐시만 · 잃어도 된다, 가드 B-124)
            // [JA] キャッシュ層シャード — 共用 Redis ではなく専用の Redis 群
            "common/src/main/java/com/project/common/redis/shard/CacheShardsAutoConfiguration.java");

    // Redisson 의 use…Servers 도 — 2026-12-17 실습 리허설에서 cart · chat 의 손으로 만든 useSingleServer 가 옛 redis 에 남았다(이 가드가 놓쳤다)
    // [JA] Redisson の use…Servers も — リハーサルで cart · chat の手作り useSingleServer が古い redis に残った(このガードが見逃した)
    private static final Pattern HAND_BUILT = Pattern.compile(
            "new\\s+Redis(Standalone|Sentinel)Configuration\\s*\\(|\\.use(SingleServer|SentinelServers|MasterSlaveServers|ClusterServers|ReplicatedServers)\\s*\\(");
    private static final Pattern EMPTY_SENTINEL = Pattern.compile("SPRING_DATA_REDIS_SENTINEL_[A-Z_]+\\s*[:=]\\s*(\"\"|''|$)");

    @Test
    @DisplayName("B-123 공용 Redis 를 쓰는 코드에 손으로 만든 단일 · Sentinel 설정이 없다 — RedisEndpoints 만")
    void sharedRedisAddressComesFromRedisEndpoints() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(repoRoot())) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    .filter(p -> notCopy(repoRoot().relativize(p)))::iterator) {
                String rel = repoRoot().relativize(file).toString().replace('\\', '/');
                if (DEDICATED.contains(rel)) {
                    continue;
                }
                int n = 0;
                for (String line : Files.readAllLines(file)) {
                    n++;
                    String code = line.strip();
                    if (code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) {
                        continue;
                    }
                    if (HAND_BUILT.matcher(code).find()) {
                        offenders.add(rel + ":" + n);
                    }
                }
            }
        }
        assertThat(offenders).as("RedisEndpoints.from(environment) 로 바꾼다(전용 Redis 면 DEDICATED 에 이유와 함께)").isEmpty();
    }

    @Test
    @DisplayName("B-123 세 서비스(user · catalog · order)의 손으로 만든 팩토리는 RedisEndpoints 를 부른다")
    void handBuiltFactoriesUseRedisEndpoints() throws IOException {
        for (String rel : List.of(
                "user-service/src/main/java/com/project/userservice/config/redis/RedisSslConfig.java",
                "catalog-service/src/main/java/com/project/catalog_service/config/redis/RedisCacheConfig.java",
                "order-service/src/main/java/com/project/order_service/config/redis/RedisCacheConfig.java")) {
            assertThat(Files.readString(repoRoot().resolve(rel))).as(rel).contains("RedisEndpoints.from(environment)");
        }
    }

    @Test
    @DisplayName("B-123 Redisson starter 를 쓰는 모듈은 RedissonClient 를 RedissonEndpoints 로 만든다 — 자동 구성 클라이언트는 Sentinel 에서 복제를 읽는다")
    void redissonModulesBuildClientFromRedissonEndpoints() throws IOException {
        List<String> missing = new ArrayList<>();
        List<String> modules = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(repoRoot())) {
            for (Path dir : (Iterable<Path>) dirs.filter(Files::isDirectory)::iterator) {
                Path gradle = dir.resolve("build.gradle");
                if (!Files.isRegularFile(gradle) || !Files.readString(gradle).contains("org.redisson:redisson-spring-boot-starter")) {
                    continue;
                }
                modules.add(dir.getFileName().toString());
                boolean found = false;
                Path main = dir.resolve("src/main/java");
                if (Files.isDirectory(main)) {
                    try (Stream<Path> files = Files.walk(main)) {
                        for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                            if (Files.readString(f).contains("Redisson.create(RedissonEndpoints.config(")) {
                                found = true;
                                break;
                            }
                        }
                    }
                }
                if (!found) {
                    missing.add(dir.getFileName().toString());
                }
            }
        }
        assertThat(modules).as("starter 를 쓰는 모듈을 찾았다(cart · chat · order)").contains("cart-service", "chat-service", "order-service");
        assertThat(missing).as("@Bean RedissonClient = Redisson.create(RedissonEndpoints.config(environment)) 를 둔다").isEmpty();
    }

    @Test
    @DisplayName("B-123 매니페스트에 빈 SPRING_DATA_REDIS_SENTINEL_* 가 없다 — 켤 때만 값과 함께 넣는다")
    void noEmptySentinelKeysInManifests() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (String dir : List.of("k8s", "k8s-overlays")) {
            Path root = repoRoot().resolve(dir);
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".yaml") || p.toString().endsWith(".yml"))::iterator) {
                    int n = 0;
                    for (String line : Files.readAllLines(file)) {
                        n++;
                        String code = line.strip();
                        if (code.startsWith("#")) {
                            continue;
                        }
                        Matcher m = EMPTY_SENTINEL.matcher(code);
                        if (m.find()) {
                            offenders.add(repoRoot().relativize(file) + ":" + n);
                        }
                    }
                }
            }
        }
        assertThat(offenders).isEmpty();
    }

    @Test
    @DisplayName("B-123 빈 키 탐지 자체 — 빈 문자열 · 값 없음은 잡고 값이 있으면 통과")
    void emptyPatternSelfCheck() {
        assertThat(EMPTY_SENTINEL.matcher("SPRING_DATA_REDIS_SENTINEL_MASTER: \"\"").find()).isTrue();
        assertThat(EMPTY_SENTINEL.matcher("SPRING_DATA_REDIS_SENTINEL_NODES:").find()).isTrue();
        assertThat(EMPTY_SENTINEL.matcher("SPRING_DATA_REDIS_SENTINEL_MASTER: \"ecommerce\"").find()).isFalse();
        assertThat(HAND_BUILT.matcher("RedisStandaloneConfiguration c = new RedisStandaloneConfiguration();").find()).isTrue();
        assertThat(HAND_BUILT.matcher("SingleServerConfig serverConfig = config.useSingleServer();").find()).isTrue();
        assertThat(HAND_BUILT.matcher("config.useSentinelServers().setMasterName(m)").find()).isTrue();
        assertThat(HAND_BUILT.matcher("return Redisson.create(RedissonEndpoints.config(environment));").find()).isFalse();
    }

    /** 사본은 빼고 본다 — Gradle build · Eclipse bin · 숨은 디렉터리(작업 트리 사본 등). [JA] コピーは除く — build · bin · 隠しディレクトリ */
    private static boolean notCopy(Path relative) {
        String s = "/" + relative.toString().replace('\\', '/'); // 저장소 안 경로만 본다 — 저장소 자체가 숨은 디렉터리 아래여도 [JA] リポジトリ内のパスだけ見る
        return !s.contains("/build/") && !s.contains("/bin/") && !s.contains("/.");
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }
}
