package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/76 inventory(docs/120 C0) — 공용 Redis 의 캐시 몫을 읽기만으로 잰다: SCAN 으로 이름만 받아 접두사로 세고, 표본만 MEMORY USAGE · TTL.
 *
 * <p>키 이름에는 사용자 id · 이메일이 든 것이 있다(로그인 잠금 등) — 출력은 접두사와 수뿐이어야 한다. KEYS 는 공유 Redis 전체를 막는다(B-122).
 * [JA] 共用 Redis のキャッシュ分を読むだけで測る — 出力は接頭辞と数だけ、KEYS は使わない。
 */
@DisplayName("ops/76 inventory — 캐시 재고(읽기만 · 키 이름 없음 · KEYS 없음)")
class CacheInventoryScriptTest {

    @TempDir
    Path tmp;

    record Run(int code, String out) { }

    @BeforeEach
    void posix() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX 가 아니다");
    }

    /** kubectl exec … redis-cli 흉내 — 'rcli' 뒤의 인자가 redis-cli 인자. 받은 인자 · 표준 입력을 적는다. [JA] redis-cli の模倣 — 受けた引数と標準入力を記録する。 */
    private void fakeKubectl() throws Exception {
        Path f = tmp.resolve("kubectl");
        Files.writeString(f, """
                #!/bin/sh
                log="%s"
                # Sentinel 에게 지금 주를 묻는 것 — FAKE_MASTER 가 있으면 그 이름으로 답한다 / [JA] Sentinel への今の主の問い合わせ
                case "$*" in *"SENTINEL get-master-addr-by-name"*) [ -n "${FAKE_MASTER:-}" ] && printf '%%s\\r\\n6379\\r\\n' "$FAKE_MASTER"; exit 0 ;; esac
                echo "EXEC $*" >> "$log"
                while [ "$#" -gt 0 ] && [ "$1" != rcli ]; do shift; done
                [ "$1" = rcli ] && shift
                echo "ARGS $*" >> "$log"
                case "$*" in
                  "INFO memory") printf 'used_memory:10485760\\r\\nmaxmemory:0\\r\\nmaxmemory_policy:noeviction\\r\\n' ;;
                  --scan*) printf 'search_cache::q1\\nsearch_cache::q2\\nsearch_cache::q3\\nsearch_cache::q4\\nproduct_cache::p1\\nproduct_cache::p2\\nlogin:fail:someone@example.test\\nrefresh:42\\n0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0\\n9a8b7c6d-5e4f-4a3b-8c2d-1e0f9a8b7c6d\\n12345\\nsomeone@example.test\\n' ;;
                  "")
                    while IFS= read -r line; do
                      echo "IN $line" >> "$log"
                      case "$line" in
                        "MEMORY USAGE \\"search_cache"*) echo 2048 ;;
                        "MEMORY USAGE \\"product_cache"*) echo 1024 ;;
                        "MEMORY USAGE"*) echo 100 ;;
                        "TTL \\"product_cache"*) echo -1 ;;
                        TTL*) echo 3600 ;;
                      esac
                    done ;;
                esac
                """.formatted(tmp.resolve("kubectl.log")), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        Path cwd = Paths.get("").toAbsolutePath();
        Path root = cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
        String[] cmd = new String[args.length + 2];
        cmd[0] = "bash";
        cmd[1] = root.resolve("ops/76-cache-shards.sh").toString();
        System.arraycopy(args, 0, cmd, 2, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().putAll(env);
        pb.environment().put("PATH", tmp + ":" + System.getenv("PATH"));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    @Test
    @DisplayName("🔴 접두사별 키 수 · 수명 없는 키를 알리고, 키 이름 · 이메일은 출력하지 않으며 KEYS 를 부르지 않는다")
    void inventoryCountsByPrefixWithoutKeyNames() throws Exception {
        fakeKubectl();
        Run r = run(Map.of(), "inventory");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).containsPattern("search_cache\\s+4\\s").containsPattern("product_cache\\s+2\\s")
                .containsPattern("login\\s+1\\s").containsPattern("refresh\\s+1\\s")
                .contains("2/2  ⚠️ 寿命なしキー", "used_memory 10.0 MB")
                .doesNotContain("someone@example.test", "q1", "p2", ":42");
        // 🐛 운영 첫 실행: 접두사 없는 키(세션 id)가 그대로 찍혔다 — 모양(<uuid> · <숫자> · <기타>)으로만 묶는다
        // [JA] 🐛 本番の初回実行: 接頭辞のないキー(セッション id)がそのまま出力された — 形(<uuid> · <数字> · <その他>)でのみまとめる
        assertThat(r.out()).containsPattern("<uuid>\\s+2\\s").containsPattern("<数字>\\s+1\\s").containsPattern("<その他>\\s+1\\s")
                .doesNotContain("0f1e2d3c", "9a8b7c6d", "12345");
        // search_cache 가 가장 크다(4 × 2048) — 추정 큰 순서
        // [JA] search_cache が最大 — 推定の大きい順。
        assertThat(r.out().indexOf("search_cache")).isLessThan(r.out().indexOf("product_cache"));
        String log = Files.readString(tmp.resolve("kubectl.log"));
        assertThat(log).doesNotContainPattern("(?i)\\bKEYS\\b").contains("ARGS --scan --count 1000 -i 0.01");
    }

    @Test
    @DisplayName("🔴 공용 Redis 는 Sentinel 이 아는 지금 주(redis 컨테이너) — Sentinel 이 없으면 옛 redis(docs/136 §3 ③)")
    void sharedRedisIsSentinelMaster() throws Exception {
        fakeKubectl();
        Run r = run(Map.of("FAKE_MASTER", "redis-ha-s-0.redis-ha.redis.svc.cluster.local"), "inventory");
        assertThat(r.code()).as(r.out()).isZero();
        String log = Files.readString(tmp.resolve("kubectl.log"));
        assertThat(log).contains("EXEC -n redis exec -i pod/redis-ha-s-0 -c redis -- ").doesNotContain("deploy/redis");

        Files.delete(tmp.resolve("kubectl.log"));
        Run old = run(Map.of(), "inventory");
        assertThat(old.code()).as(old.out()).isZero();
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).contains("EXEC -n redis exec -i deploy/redis -- ").doesNotContain("redis-ha");
    }

    @Test
    @DisplayName("🔴 SAMPLE 은 접두사마다 표본 수 — 키 전부에 MEMORY USAGE 를 묻지 않는다")
    void sampleLimitsPerPrefix() throws Exception {
        fakeKubectl();
        Run r = run(Map.of("SAMPLE", "1"), "inventory");
        assertThat(r.code()).as(r.out()).isZero();
        String log = Files.readString(tmp.resolve("kubectl.log"));
        assertThat(log.lines().filter(l -> l.startsWith("IN MEMORY USAGE")).count()).as("접두사 일곱(<uuid> · <숫자> · <기타> 포함) × 1").isEqualTo(7);
        assertThat(r.out()).as("search_cache 는 표본 하나로도 키 넷으로 늘려 잡는다").containsPattern("search_cache\\s+4\\s+0\\.01");

        Run bad = run(Map.of("SAMPLE", "0"), "inventory");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("SAMPLE は 1 以上");
    }
}
