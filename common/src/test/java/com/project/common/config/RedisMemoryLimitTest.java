package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 공용 Redis(k8s/90 redis)는 메모리 상한(maxmemory)과 쫓아내기 정책을 둔다 — 상한이 limits.memory 보다 넉넉히 작아야 한다.
 *
 * <p>🐛 2026-12-02 실습: 상한이 없어(기본 0 · noeviction) 검색 결과 캐시(한 건 ~65KB · 60분)가 1GB 까지 쌓여 OOMKilled → 다시 뜰 때
 * AOF 로 같은 양을 읽어 또 죽기를 21번, 그동안 catalog 검색마다 Redis 시간 초과로 7초. 운영도 같은 설정이었다(384Mi · 상한 없음).
 *
 * <p>[JA] 共用 Redis はメモリー上限と追い出し方針を持つ — 上限は limits.memory より十分小さく。上限がないと OOMKilled の繰り返しになった。
 */
@DisplayName("공용 Redis — maxmemory · volatile-lru · 상한은 limits 의 3/4 이하(베이스 · 실습 오버레이)")
class RedisMemoryLimitTest {

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /** "256mb" · "1Gi" · "384Mi" → 바이트. */
    // [JA] "256mb" · "1Gi" · "384Mi" → バイト。
    static long bytes(String v) {
        Matcher m = Pattern.compile("(?i)^(\\d+)\\s*(mb|gb|mi|gi|m|g)$").matcher(v.trim());
        assertThat(m.matches()).as("크기 형식: " + v).isTrue();
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2).toLowerCase()) {
            case "mb", "m" -> n * 1_000_000L;     // Redis 의 mb 는 1,048,576 이지만 보수적으로 1e6 이 아니라 아래에서 크게 잡는다
            // [JA] Redis の mb は 1,048,576 だが、保守的に 1e6 ではなく下で大きく取る
            case "gb", "g" -> n * 1_000_000_000L;
            case "mi" -> n * 1_048_576L;
            case "gi" -> n * 1_073_741_824L;
            default -> throw new IllegalArgumentException(v);
        };
    }

    /** Redis 의 mb · gb 는 2^20 · 2^30(redis.conf 의 1mb = 1048576) — 상한 쪽은 크게 잡아 비교한다. */
    // [JA] Redis の mb · gb は 2^20 · 2^30(redis.conf の 1mb = 1048576) — 上限側は大きく取って比較する。
    static long redisBytes(String v) {
        String s = v.trim().toLowerCase();
        if (s.endsWith("mb")) {
            return Long.parseLong(s.substring(0, s.length() - 2)) * 1_048_576L;
        }
        if (s.endsWith("gb")) {
            return Long.parseLong(s.substring(0, s.length() - 2)) * 1_073_741_824L;
        }
        return bytes(v);
    }

    private static String redisDeployment(String yaml) {
        // 라벨이 있어야 `apply -l ecommerce.io/infra=redis` 로 이 블록만 고를 수 있다(없으면 아무것도 적용되지 않는다)
        // [JA] ラベルがあってこそ `apply -l ecommerce.io/infra=redis` でこのブロックだけを選べる(なければ何も適用されない)
        int i = yaml.indexOf("kind: Deployment\nmetadata:\n  name: redis\n  namespace: redis\n  labels: { ecommerce.io/infra: redis }");
        assertThat(i).as("k8s/90 의 공용 redis Deployment").isNotNegative();
        int end = yaml.indexOf("\n---", i);
        return end < 0 ? yaml.substring(i) : yaml.substring(i, end);
    }

    private static String envValue(String block, String name) {
        Matcher m = Pattern.compile("- name: " + name + "\\s*\\n\\s*value: \"([^\"]+)\"").matcher(block);
        assertThat(m.find()).as(name + " 값").isTrue();
        return m.group(1);
    }

    private static String limit(String block) {
        Matcher m = Pattern.compile("limits: \\{ memory: (\\S+) \\}").matcher(block);
        assertThat(m.find()).as("limits.memory").isTrue();
        return m.group(1);
    }

    @Test
    @DisplayName("🔴 베이스(운영) — args 에 --maxmemory $(REDIS_MAXMEMORY) · volatile-lru, 값은 limits 의 3/4 이하")
    void baseHasMaxmemoryBelowLimit() throws Exception {
        String d = redisDeployment(Files.readString(root().resolve("k8s/90-dev-infra.yaml")));
        // 실행 인자(args: [...] — 주석은 빼고)만 본다
        // [JA] 実行引数(args: [...] — コメントは除く)だけを見る
        Matcher a = Pattern.compile("(?s)\\n\\s*args: (\\[.*?\\])").matcher(d);
        assertThat(a.find()).as("args").isTrue();
        assertThat(a.group(1)).contains("\"--maxmemory\", \"$(REDIS_MAXMEMORY)\"").contains("\"--maxmemory-policy\", \"volatile-lru\"")
                .doesNotContain("noeviction");
        long max = redisBytes(envValue(d, "REDIS_MAXMEMORY"));
        assertThat(max).as("AOF 재작성 fork · 단편화 몫을 남긴다").isPositive().isLessThanOrEqualTo(bytes(limit(d)) * 3 / 4);
    }
}
