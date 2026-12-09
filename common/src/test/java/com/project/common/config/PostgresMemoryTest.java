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
 * 운영 PostgreSQL(k8s/90 postgres)은 상품 표가 메모리에 올라갈 만큼의 버퍼 · 메모리 상한을 둔다.
 *
 * <p>🐛 2026-12-03 운영 매일 시험(docs/106 §9): 상한 512Mi · shared_buffers 기본 128MB — 상품 표 979MB 가 버퍼에도,
 * 파드의 페이지 캐시(메모리 상한 안에서만 쓰인다)에도 못 올라가 인기 검색어의 이름 검색이 매번 블록 ~1,000개를 디스크에서
 * 읽었다(0.7초, 실습 6Gi · 1536MB 에서는 같은 계획이 0.1초). 검색 격벽(자리 3)이 데움 구간에 차서 503.
 *
 * <p>[JA] 本番 PostgreSQL は商品表がメモリーに載るだけのバッファ · 上限を持つ。512Mi · 既定 128MB では名前検索が毎回ディスク読みだった。
 */
@DisplayName("운영 PostgreSQL — shared_buffers ≥ 1GB · 상한 ≥ 3Gi · 버퍼는 상한의 절반 이하")
class PostgresMemoryTest {

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /** "1GB" · "1536MB" · "3Gi" · "512Mi" → MiB. */
    static long mib(String v) {
        Matcher m = Pattern.compile("(?i)^(\\d+)\\s*(mb|gb|mi|gi)$").matcher(v.trim());
        assertThat(m.matches()).as("크기 형식: " + v).isTrue();
        long n = Long.parseLong(m.group(1));
        return m.group(2).toLowerCase().startsWith("g") ? n * 1024 : n;
    }

    private static String postgresContainer() throws Exception {
        String yaml = Files.readString(root().resolve("k8s/90-dev-infra.yaml"));
        int d = yaml.indexOf("kind: Deployment\nmetadata:\n  name: postgres\n  namespace: postgres");
        assertThat(d).as("k8s/90 의 postgres Deployment").isNotNegative();
        int end = yaml.indexOf("\n---", d);
        String dep = end < 0 ? yaml.substring(d) : yaml.substring(d, end);
        int c = dep.indexOf("      containers:\n        - name: postgres\n");
        assertThat(c).as("postgres 컨테이너(initContainer 가 아니라)").isNotNegative();
        int v = dep.indexOf("\n      volumes:", c);
        return dep.substring(c, v < 0 ? dep.length() : v);
    }

    private static String setting(String block, String name) {
        Matcher m = Pattern.compile("-\\s*\"" + name + "=([^\"]+)\"").matcher(block);
        assertThat(m.find()).as("args 의 -c " + name).isTrue();
        return m.group(1);
    }

    @Test
    @DisplayName("🔴 베이스(운영) — args 에 shared_buffers ≥ 1GB · effective_cache_size, limits.memory ≥ 3Gi, 버퍼 ≤ 상한/2")
    void baseHasEnoughMemoryForProductTable() throws Exception {
        String c = postgresContainer();
        long buffers = mib(setting(c, "shared_buffers"));
        long cache = mib(setting(c, "effective_cache_size"));
        Matcher l = Pattern.compile("limits: \\{ memory: (\\S+) \\}").matcher(c);
        assertThat(l.find()).as("limits.memory").isTrue();
        long limit = mib(l.group(1));

        assertThat(buffers).as("상품 표(979MB)가 버퍼에 올라간다").isGreaterThanOrEqualTo(1024);
        assertThat(limit).as("버퍼 + 페이지 캐시 + work_mem · 연결 몫").isGreaterThanOrEqualTo(3 * 1024);
        assertThat(buffers).as("버퍼가 상한을 다 먹으면 연결 · 정렬 메모리로 OOMKilled").isLessThanOrEqualTo(limit / 2);
        assertThat(cache).as("플래너가 보는 캐시 크기 ≥ 버퍼").isGreaterThanOrEqualTo(buffers).isLessThanOrEqualTo(limit);
    }
}
