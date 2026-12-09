package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/28 의 유입 제한 전용 Redis 점검(check_ratelimit_redis — docs/107 §7 H1).
 *
 * <p>오버레이가 GATEWAY_RATE_LIMITER_REDIS_HOST 를 클러스터 Service 로 두었는데 그 Service 에 준비된 파드가 없으면 배포를 멈춘다 —
 * 그대로 가면 게이트웨이가 닿지 못해 유입 제한이 조용히 fail-open 한다. 값이 비면(공용 Redis) kubectl 도 부르지 않는다.
 * [JA] オーバーレイが流入制限 Redis を Service に向けたのに準備済みの Pod がなければデプロイを止める。空なら何も呼ばない。
 */
@DisplayName("ops/28 — 유입 제한 전용 Redis 가 없으면 배포를 멈춘다 (docs/107 §7 H1)")
class DeployRateLimiterRedisCheckScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static final String FAKE_KUBECTL = """
            #!/usr/bin/env bash
            echo "$*" >> "$CALLS"
            case "$*" in
              *"-n redis get endpoints ratelimit-redis"*) printf '%s' "$EP" ;;
              *) echo "unexpected: $*" >&2; exit 1 ;;
            esac
            """;

    private record Run(int code, String out, String calls) {}

    private Run run(String rendered, String endpoints) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path kubectl = bin.resolve("kubectl");
        Files.writeString(kubectl, FAKE_KUBECTL);
        Files.setPosixFilePermissions(kubectl, PosixFilePermissions.fromString("rwx------"));
        Path calls = tmp.resolve("calls-" + System.nanoTime());
        Files.writeString(calls, "");
        String body = "set -uo pipefail; "
                + "eval \"$(sed -n '/^info() {/p; /^warn() {/p; /^die()  {/p' ops/28-deploy.sh)\"; "
                + "eval \"$(sed -n '/^check_ratelimit_redis() {/,/^}/p' ops/28-deploy.sh)\"; "
                + "check_ratelimit_redis; echo \"done rc=$?\"";
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", body).directory(repoRoot().toFile()).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().put("CALLS", calls.toString());
        pb.environment().put("RENDERED", rendered);
        pb.environment().put("EP", endpoints);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out, Files.readString(calls));
    }

    private static final String SET = "data:\n  GATEWAY_RATE_LIMITER_REDIS_HOST: \"ratelimit-redis.redis.svc.cluster.local\"\n";

    @Test
    @DisplayName("🔴 값이 있는데 준비된 파드가 없으면 멈춘다 — 띄우는 명령을 알려 준다")
    void stopsWithoutReadyPods() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")));
        Run r = run(SET, "");
        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("fail-open").contains("-l ecommerce.io/infra=ratelimit-redis").doesNotContain("done rc=");
    }

    @Test
    @DisplayName("준비된 파드가 있으면 지나간다")
    void passesWithReadyPods() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")));
        Run r = run(SET, "10.42.3.21");
        assertThat(r.out()).contains("準備済み").contains("done rc=0");
    }

    @Test
    @DisplayName("값이 비면(공용 Redis) 아무것도 묻지 않는다")
    void emptyMeansSharedRedis() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")));
        Run r = run("data:\n  GATEWAY_RATE_LIMITER_REDIS_HOST: \"\"\n", "");
        assertThat(r.out()).contains("done rc=0");
        assertThat(r.calls()).isEmpty();
    }
}
