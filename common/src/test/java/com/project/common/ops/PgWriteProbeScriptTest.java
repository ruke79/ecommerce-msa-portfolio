package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PostgreSQL 쓰기 탐침(docs/125 §10-2) — ops/tools/pg-write-probe.sh.
 *
 * <p>장애 재현의 두 숫자 — 쓰기가 멈춘 시간과 잃은 커밋 — 을 이 도구가 낸다. 지키는 것: ① 운영 클러스터에서는 파드 하나 만들지 않고 거절
 * ② 잃은 커밋 = ack 를 받았는데 지금의 주에 없는 번호(실패한 번호는 결과를 모르므로 세지 않는다) ③ 가장 긴 멈춤 = 이웃한 ack 사이 간격,
 * 마지막 ack 뒤 실패만 이어졌으면 따로 알린다 ④ 로그가 길어도 report 가 말없이 끝나지 않는다(head 의 SIGPIPE · pipefail — 실습에서 한 번 났다)
 * ⑤ PROBE_NODE 를 주면 그 노드에 고정(고립 재현에서 닿는 앱 노드로).
 * [JA] 本番では Pod を作らずに拒否 · 失ったコミット = ack を受けたのに今の主にない番号 · 最長の停止 = 隣り合う ack の間隔 ·
 *      長いログでも report が黙って終わらない(head の SIGPIPE) · PROBE_NODE でノード固定。
 */
@DisplayName("ops/tools/pg-write-probe.sh — 쓰기 멈춤 · 잃은 커밋 측정 (docs/125 §10-2)")
class PgWriteProbeScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean posix() {
        return Files.isExecutable(Path.of("/bin/bash")) && !System.getProperty("os.name").toLowerCase().contains("win");
    }

    private record Run(int code, String out) {
    }

    /** 가짜 kubectl — 공개 주소 · 탐침 로그 · 지금의 주에 있는 번호 · apply 한 매니페스트를 파일로. */
    // [JA] 偽の kubectl — 公開アドレス · プローブのログ · 今の主にある番号 · apply したマニフェストをファイルに。
    private static final String FAKE_KUBECTL = """
            #!/usr/bin/env bash
            a="$*"
            echo "$a" >> "$CALLS"
            case "$a" in
              *"get configmap ecommerce-config"*) printf '%s' "$FAKE_URL" ;;
              *"get secret"*) exit 0 ;;
              *"get pod "*) exit 1 ;;
              *"apply -f -"*) cat > "$APPLIED" ;;
              *"wait "*) exit 0 ;;
              *" logs "*) cat "$PROBE_LOG" ;;
              *" exec "*" psql "*) cat "$HAVE" ;;
              *" exec "*) exit 0 ;;
              *) exit 0 ;;
            esac
            """;

    private Run probe(Map<String, String> extra, String... args) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path k = bin.resolve("kubectl");
        Files.writeString(k, FAKE_KUBECTL);
        Files.setPosixFilePermissions(k, PosixFilePermissions.fromString("rwxr-xr-x"));
        Map<String, String> env = new HashMap<>(Map.of("PATH", bin + ":" + System.getenv("PATH"),
                "CALLS", tmp.resolve("calls.log").toString(), "APPLIED", tmp.resolve("applied.yaml").toString(),
                "PROBE_LOG", tmp.resolve("probe.log").toString(), "HAVE", tmp.resolve("have.txt").toString(),
                "FAKE_URL", "http://lab.local"));
        env.putAll(extra);
        List<String> cmd = new java.util.ArrayList<>(List.of("bash", repoRoot().resolve("ops/tools/pg-write-probe.sh").toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    @Test
    @DisplayName("🔴 운영 클러스터(APP_PUBLIC_URL 이 운영 주소)면 파드를 만들지 않고 거절 — 장애 재현은 실습에서만")
    void refusesProduction() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Files.writeString(tmp.resolve("probe.log"), "ack 1 100 1.0\n");
        Run r = probe(Map.of("FAKE_URL", "https://www.ysyproject.com", "PGHOST", "pg-rw.pg-ha.svc.cluster.local"), "start", "x");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("本番クラスタ");
        assertThat(Files.readString(tmp.resolve("calls.log"))).doesNotContain("apply").doesNotContain("exec").doesNotContain("logs");
        assertThat(tmp.resolve("applied.yaml")).doesNotExist();
    }

    @Test
    @DisplayName("빈 APP_PUBLIC_URL 도 거절 — 실습인지 확인할 수 없다")
    void refusesUnknownCluster() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = probe(Map.of("FAKE_URL", ""), "report", "x");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("確かめられない");
        assertThat(Files.readString(tmp.resolve("calls.log"))).doesNotContain("logs");
    }

    @Test
    @DisplayName("🔴 report — 잃은 커밋은 ack 인데 표에 없는 번호만(실패 번호는 빼고) · 가장 긴 멈춤은 이웃한 ack 사이 · 긴 로그에도 말없이 끝나지 않는다")
    void reportCountsLostAcksAndLongestGap() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        // ack 1 ~ 20000(0.01초 간격) · 그 사이 10001 ~ 10005 는 실패 · ack 10006 은 실패 뒤 3.5초 만에 — 로그 약 400KB(파이프 버퍼보다 훨씬 크다)
        // [JA] ack 1 〜 20000 · 10001 〜 10005 は失敗 · 10006 は 3.5 秒後 — ログ約 400KB(パイプのバッファよりずっと大きい)
        StringBuilder log = new StringBuilder("start 1 1000 50.00\n");
        double up = 50.0;
        for (int i = 1; i <= 20000; i++) {
            if (i >= 10001 && i <= 10005) {
                log.append("fail ").append(i).append(" 2000 ").append(String.format(java.util.Locale.ROOT, "%.2f", up += 0.5)).append('\n');
                continue;
            }
            up += (i == 10006) ? 1.0 : 0.01;
            log.append("ack ").append(i).append(" 2000 ").append(String.format(java.util.Locale.ROOT, "%.2f", up)).append('\n');
        }
        Files.writeString(tmp.resolve("probe.log"), log);
        // 지금의 주: ack 번호 가운데 7 과 15000 이 없다 · 실패한 10003 은 있다(커밋됐을 수도 — 세지 않는다)
        // [JA] 今の主: ack のうち 7 と 15000 がない · 失敗した 10003 はある(コミットされたかも — 数えない)
        Files.writeString(tmp.resolve("have.txt"), IntStream.rangeClosed(1, 20000)
                .filter(i -> i != 7 && i != 15000 && (i < 10001 || i > 10005 || i == 10003))
                .mapToObj(Integer::toString).collect(Collectors.joining("\n", "", "\n")));

        for (int round = 0; round < 3; round++) {
            Run r = probe(Map.of(), "report", "t");
            assertThat(r.code()).as(r.out()).isZero();
            assertThat(r.out()).as("매번 결과 줄이 나온다").contains("ack 19995 · fail 5 · 最長の停止 3.50秒").contains("失ったコミット 2")
                    .doesNotContain("最後の ack の後");
        }
        assertThat(Files.readString(tmp.resolve("calls.log"))).contains("exec pgprobe-t -- psql")
                .as("표에서 ack 범위만 읽는다").contains("between 1 and 20000");
    }

    @Test
    @DisplayName("report — 마지막 ack 뒤 실패만 이어졌으면 그 시간을 따로 알린다(두 ack 사이 간격에 잡히지 않는다)")
    void reportFlagsTrailingFailures() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Files.writeString(tmp.resolve("probe.log"), "ack 1 100 10.00\nack 2 100 10.10\nfail 3 101 11.00\nfail 4 160 70.10\n");
        Files.writeString(tmp.resolve("have.txt"), "1\n2\n");
        Run r = probe(Map.of(), "report", "t");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("ack 2 · fail 2").contains("失ったコミット 0").contains("最後の ack の後 60.00秒の間失敗だけ");
    }

    @Test
    @DisplayName("start — PGHOST 필수 · 이름 검사 · PROBE_NODE 면 그 노드에 고정 · 비밀번호는 Secret 참조로만")
    void startPinsNodeAndUsesSecret() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Files.writeString(tmp.resolve("probe.log"), "start 1 1 1.0\nack 1 1 1.1\n");
        assertThat(probe(Map.of(), "start", "a").out()).contains("PGHOST が必要");
        assertThat(probe(Map.of("PGHOST", "h"), "start", "Bad_Name").out()).contains("名前は");

        Run r = probe(Map.of("PGHOST", "pg-rw.pg-ha.svc.cluster.local", "PROBE_NODE", "node-a"), "start", "iso");
        assertThat(r.code()).as(r.out()).isZero();
        String y = Files.readString(tmp.resolve("applied.yaml"));
        assertThat(y).contains("name: pgprobe-iso").contains("kubernetes.io/hostname: node-a")
                .contains("value: \"pg-rw.pg-ha.svc.cluster.local\"")
                .contains("secretKeyRef: { name: pg-probe, key: password }")
                .contains("PGSSLMODE");

        Files.delete(tmp.resolve("applied.yaml"));
        probe(Map.of("PGHOST", "pg-rw.pg-ha.svc.cluster.local"), "start", "app");
        assertThat(Files.readString(tmp.resolve("applied.yaml"))).as("기본은 앱 역할 노드").contains("ecommerce.io/role: app");
    }
}
