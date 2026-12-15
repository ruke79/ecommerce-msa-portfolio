package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/76 repro(docs/120 §8-1) — C1-0 실습 재현에서 공용 Redis 상한을 잠깐 낮추고 되돌린다.
 *
 * <p>상한을 낮추면 손님 세션이 쫓겨난다 — 그래서 운영에서는 아무것도 보내지 않고 멈추고, 원래 상한은 상태 파일에 남겨 restore 가
 * 정확히 그 값으로 되돌린다. prepare 를 두 번 하면 낮춘 값이 '원래 값' 으로 적혀 restore 가 낮춘 채로 두게 되므로 두 번째는 거절한다.
 * [JA] 本番では何も送らず止まる。元の上限を状態ファイルに残し restore で正確に戻す。prepare の二度目は拒否する(下げた値を元の値として記録しない)。
 */
@DisplayName("ops/76 repro — 실습 공용 Redis 상한을 낮추고 되돌린다(운영 거절 · 원래 값 보존)")
class CacheReproScriptTest {

    private static final long MB = 1048576L;
    private static final String S0 = "cache-redis-0@cache-redis-0.redis.svc.cluster.local:6379";

    @TempDir
    Path tmp;

    record Run(int code, String out) { }

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX 가 아니다");
        Path f = tmp.resolve("kubectl");
        Files.writeString(f, """
                #!/bin/bash
                d="%s"
                echo "CALL $*" >> "$d/kubectl.log"
                if [[ " $* " == *" get configmap "* ]]; then
                  case "$*" in
                    *APP_PUBLIC_URL*) printf '%%s' "${FAKE_URL-https://shop.lab}" ;;
                    *CACHE_REDIS_SHARDS_EVICT_ALSO*) ;;
                    *CACHE_REDIS_SHARDS*) [ -f "$d/cm.shards" ] && cat "$d/cm.shards" ;;
                  esac
                  exit 0
                fi
                dep=""; for a in "$@"; do case "$a" in deploy/*) dep="${a#deploy/}";; esac; done
                while [ "$#" -gt 0 ] && [ "$1" != rcli ]; do shift; done; shift
                echo "REDIS $dep $*" >> "$d/kubectl.log"
                case "$*" in
                  "CONFIG GET maxmemory") printf 'maxmemory\\r\\n%%s\\r\\n' "$(cat "$d/maxmemory")" ;;
                  "CONFIG GET maxmemory-policy") printf 'maxmemory-policy\\r\\nvolatile-lru\\r\\n' ;;
                  "CONFIG SET maxmemory "*) [ -f "$d/set-fail" ] && exit 1; echo "${4}" > "$d/maxmemory"; printf 'OK\\r\\n' ;;
                  "CONFIG RESETSTAT") printf 'OK\\r\\n' ;;
                  "INFO memory") printf 'used_memory:%%s\\r\\nmaxmemory:%%s\\r\\n' "${FAKE_USED:-10485760}" "$(cat "$d/maxmemory")" ;;
                  "INFO stats") printf 'keyspace_hits:9\\r\\nkeyspace_misses:1\\r\\nevicted_keys:298\\r\\n' ;;
                  DBSIZE) printf '42\\r\\n' ;;
                esac
                """.formatted(tmp), StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.writeString(tmp.resolve("maxmemory"), String.valueOf(256 * MB));
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        Path cwd = Paths.get("").toAbsolutePath();
        Path root = cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
        String[] cmd = new String[args.length + 2];
        cmd[0] = "bash";
        cmd[1] = root.resolve("ops/76-cache-shards.sh").toString();
        System.arraycopy(args, 0, cmd, 2, args.length);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().remove("SHARDS");
        pb.environment().remove("EVICT_ALSO");
        Map<String, String> e = new HashMap<>(env);
        e.putIfAbsent("CACHE_REPRO_STATE", tmp.resolve("state/shared-redis.env").toString());
        pb.environment().putAll(e);
        pb.environment().put("PATH", tmp + ":" + System.getenv("PATH"));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private String log() throws Exception {
        Path l = tmp.resolve("kubectl.log");
        return Files.exists(l) ? Files.readString(l) : "";
    }

    private long maxmemory() throws Exception {
        return Long.parseLong(Files.readString(tmp.resolve("maxmemory")).trim());
    }

    @Test
    @DisplayName("🔴 운영 클러스터(APP_PUBLIC_URL 이 운영 주소)에서는 Redis 에 아무것도 보내지 않고 멈춘다 — 비어 있어도")
    void refusesOnProduction() throws Exception {
        for (String url : new String[] {"https://www.ysyproject.com", ""}) {
            Run r = run(Map.of("FAKE_URL", url), "repro", "prepare");
            assertThat(r.code()).as(r.out()).isNotZero();
            assertThat(r.out()).contains(url.isEmpty() ? "APP_PUBLIC_URL が空だ" : "本番クラスタだ");
            assertThat(log()).doesNotContain("REDIS ");
            assertThat(maxmemory()).isEqualTo(256 * MB);
            assertThat(tmp.resolve("state/shared-redis.env")).doesNotExist();
        }
    }

    @Test
    @DisplayName("🔴 prepare → 상한 = 사용량 + 여유 · 원래 상한을 남긴다 → 두 번째 prepare 는 거절 → restore 가 정확히 원래 값으로")
    void prepareThenRestore() throws Exception {
        Run p = run(Map.of(), "repro", "prepare", "3");
        assertThat(p.code()).as(p.out()).isZero();
        assertThat(maxmemory()).as("사용 10MB + 여유 3MB").isEqualTo(13 * MB);
        assertThat(p.out()).contains("256MB → 13MB").contains("ポリシー volatile-lru そのまま").contains("キャッシュ層オフ");
        assertThat(log()).contains("REDIS redis CONFIG RESETSTAT");
        assertThat(Files.readString(tmp.resolve("state/shared-redis.env"))).contains("ORIG_MAXMEMORY=" + 256 * MB);

        Run again = run(Map.of(), "repro", "prepare");
        assertThat(again.code()).isNotZero();
        assertThat(again.out()).contains("すでに下げてある");
        assertThat(Files.readString(tmp.resolve("state/shared-redis.env"))).as("낮춘 값으로 덮지 않는다").contains("ORIG_MAXMEMORY=" + 256 * MB);
        assertThat(maxmemory()).isEqualTo(13 * MB);

        Run rep = run(Map.of(), "repro", "report");
        assertThat(rep.code()).as(rep.out()).isZero();
        assertThat(rep.out()).contains("追い出し 298").contains("元の上限 256MB");

        Run r = run(Map.of(), "repro", "restore");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(maxmemory()).isEqualTo(256 * MB);
        assertThat(tmp.resolve("state/shared-redis.env")).doesNotExist();
        assertThat(run(Map.of(), "repro", "restore").out()).contains("状態ファイルがない");
    }

    @Test
    @DisplayName("🔴 되돌리기가 실패하면 상태 파일(원래 값)을 지우지 않는다 · 낮출 것이 없으면 아무것도 바꾸지 않는다")
    void keepsStateWhenRestoreFails() throws Exception {
        assertThat(run(Map.of(), "repro", "prepare").code()).isZero();
        Files.writeString(tmp.resolve("set-fail"), "");
        Run r = run(Map.of(), "repro", "restore");
        assertThat(r.code()).isNotZero();
        assertThat(tmp.resolve("state/shared-redis.env")).exists();
        Files.delete(tmp.resolve("set-fail"));
        assertThat(run(Map.of(), "repro", "restore").code()).isZero();
        assertThat(maxmemory()).isEqualTo(256 * MB);

        Run none = run(Map.of("FAKE_USED", String.valueOf(255 * MB)), "repro", "prepare", "4");
        assertThat(none.code()).isNotZero();
        assertThat(none.out()).contains("下げるものがない");
        assertThat(maxmemory()).isEqualTo(256 * MB);
        assertThat(tmp.resolve("state/shared-redis.env")).doesNotExist();
    }

    @Test
    @DisplayName("🔴 캐시층이 켜져 있으면 샤드의 계수도 0 으로 하고 '기대: 세션 쫓겨남 0' 을 알린다")
    void resetsShardStatsWhenOn() throws Exception {
        Files.writeString(tmp.resolve("cm.shards"), S0);
        Run p = run(Map.of(), "repro", "prepare");
        assertThat(p.code()).as(p.out()).isZero();
        assertThat(log()).contains("REDIS cache-redis-0 CONFIG RESETSTAT");
        assertThat(log()).as("상한은 공용 Redis 만 — 샤드는 그대로").doesNotContain("REDIS cache-redis-0 CONFIG SET");
        assertThat(p.out()).contains("キャッシュ層オン(cache-redis-0").contains("期待: セッション追い出し 0");
    }
}
