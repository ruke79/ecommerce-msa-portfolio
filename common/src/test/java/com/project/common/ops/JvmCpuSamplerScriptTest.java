package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 롤아웃 중 GC 정지의 CPU 표본(docs/92 X-16) — ops/tools/jvm-cpu-sampler.sh · ops/tools/gc-cpu-report.py.
 *
 * <p>운영의 1초 넘는 정지 일곱은 모두 롤아웃 중 CodeCache GC 였고, 같은 GC 가 평시에는 0.23 ~ 0.42초였다. 운영에는 컨테이너 스로틀 ·
 * 노드 CPU 지표가 없어 '3 ~ 5배' 의 까닭을 실습에서 잰다. 지키는 것: ① 표본기는 운영 클러스터에서 exec 하나 없이 거절 ② 실습에서는 파드마다
 * cpu.stat · gc.log · codecache.log 를 흘려 받고 파드 → 노드를 남긴다 ③ 판정은 미리 정한 기준 — Real ≥ 2 × (User + Sys) 이고
 * Real ≥ 50ms 면 'CPU 굶음' ④ 정지 구간(앞뒤 1초)의 스로틀 ms · 노드 바쁨 · steal 과 직전 코드 캐시 문턱 줄을 같은 줄에.
 * [JA] 本番では exec せずに拒否、実習では Pod ごとに cpu.stat とログを流し受け、Real ≥ 2×(User+Sys) を CPU 飢餓と判定する。
 */
@DisplayName("ops/tools/jvm-cpu-sampler.sh · gc-cpu-report.py — 롤아웃 중 GC 정지의 CPU 굶음 판정 (docs/92 X-16)")
class JvmCpuSamplerScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean posix() {
        return Files.isExecutable(Path.of("/bin/bash")) && !System.getProperty("os.name").toLowerCase().contains("win");
    }

    private static boolean python() {
        try {
            return new ProcessBuilder("python3", "--version").start().waitFor(10, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private record Run(int code, String out) {
    }

    private Run exec(List<String> cmd, Map<String, String> env) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** 가짜 kubectl — 공개 주소 · 서비스마다 파드 하나(cart 는 Pending 하나 더) · exec 는 표본 한 번을 찍고 끝난다. */
    // [JA] 偽の kubectl — 公開アドレス · サービスごとに Pod 一つ(cart は Pending がもう一つ) · exec は標本を一度出して終わる。
    private static final String FAKE_KUBECTL = """
            #!/usr/bin/env bash
            a="$*"
            echo "$a" >> "$CALLS"
            case "$a" in
              *"get configmap ecommerce-config"*) printf '%s' "$FAKE_URL" ;;
              *"get pods -l app=cart-service"*) printf 'cart-a Running node-a\\ncart-b Pending \\n' ;;
              *"get pods -l app=order-service"*) printf 'order-a Running node-b\\n' ;;
              *"exec "*" sh -c "*) printf 'T 100.0\\nusage_usec 5\\nnr_throttled 0\\nthrottled_usec 0\\n' ;;
              *"exec "*" tail "*) echo "[gc line from ${a##*/}]" ;;
              *) exit 0 ;;
            esac
            """;

    private Run sampler(String url, Path out) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path k = bin.resolve("kubectl");
        Files.writeString(k, FAKE_KUBECTL);
        Files.setPosixFilePermissions(k, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path n = bin.resolve("nodeexec");
        Files.writeString(n, "#!/usr/bin/env bash\necho \"node $*\" >> \"$CALLS\"\nprintf 'T 100.0\\ncpu  1 0 1 10 0 0 0 0 0 0\\n'\n");
        Files.setPosixFilePermissions(n, PosixFilePermissions.fromString("rwxr-xr-x"));
        // DURATION 1 이면 바쁜 러너에서 표본 프로세스가 뜨기 전에 끝난다(2026-12-29 CI). [JA] 1 秒だと混んだランナーで標本プロセスの起動前に終わる。
        return exec(List.of("bash", repoRoot().resolve("ops/tools/jvm-cpu-sampler.sh").toString(), out.toString(),
                        "cart-service", "order-service"),
                Map.of("PATH", bin + ":" + System.getenv("PATH"), "CALLS", tmp.resolve("calls.log").toString(),
                        "FAKE_URL", url, "DURATION", "4", "SCAN", "1", "NODES", "node-a", "NODE_EXEC", "nodeexec"));
    }

    @Test
    @DisplayName("🔴 운영 클러스터(APP_PUBLIC_URL 이 운영 주소)면 exec 없이 거절 — 실험은 실습에서만(docs/83 §1)")
    void samplerRefusesProduction() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = sampler("https://www.ysyproject.com", tmp.resolve("out"));
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("本番クラスタ");
        assertThat(Files.readString(tmp.resolve("calls.log"))).doesNotContain("exec").doesNotContain("get pods");
        assertThat(tmp.resolve("out")).doesNotExist();
    }

    @Test
    @DisplayName("🔴 실습 — Running 파드마다 cpu.stat · gc.log · codecache.log 를 흘려 받고 pods.tsv 에 파드 → 노드(Pending 은 건너뜀)")
    void samplerStreamsEveryRunningPod() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path out = tmp.resolve("out");
        Run r = sampler("http://lab.local", out);
        assertThat(r.code()).as(r.out()).isZero();
        String calls = Files.readString(tmp.resolve("calls.log"));
        assertThat(calls).contains("exec cart-a -c cart-service -- sh -c")
                .contains("exec cart-a -c cart-service -- tail -n +1 -F /var/log/jvm/gc.log")
                .contains("exec cart-a -c cart-service -- tail -n +1 -F /var/log/jvm/codecache.log")
                .contains("exec order-a -c order-service -- sh -c")
                .as("Pending 파드에는 붙지 않는다").doesNotContain("exec cart-b");
        assertThat(calls.lines().filter(l -> l.contains("exec cart-a") && l.contains("sh -c")).count())
                .as("다시 찾아도 같은 파드에 두 번 붙지 않는다").isEqualTo(1);
        assertThat(Files.readString(out.resolve("pods.tsv"))).contains("cart-a\tcart-service\tnode-a")
                .contains("order-a\torder-service\tnode-b");
        assertThat(Files.readString(out.resolve("cart-a.cpu.log"))).contains("throttled_usec 0");
        assertThat(Files.readString(out.resolve("cart-a.gc.log"))).contains("gc.log");
        assertThat(calls).as("노드 /proc/stat 은 NODE_EXEC 로").contains("node node-a -- sh -c");
        assertThat(Files.readString(out.resolve("node-node-a.cpu.log"))).contains("cpu  1 0 1 10");
    }

    private static final String GC_LOG = String.join("\n",
            // 평시 — Real ≈ User + Sys: GC 일
            // [JA] 平常時 — Real ≈ User + Sys: GC の仕事
            "[2026-12-18T10:00:00.400+0000][100.0s][info][gc          ] GC(5) Pause Full (CodeCache GC Threshold) 200M->90M(371M) 300.000ms",
            "[2026-12-18T10:00:00.400+0000][100.0s][info][gc,cpu      ] GC(5) User=0.28s Sys=0.01s Real=0.30s",
            // 롤아웃 — Real 1.2초 · User+Sys 0.32: CPU 굶음
            // [JA] ロールアウト — Real 1.2 秒 · User+Sys 0.32: CPU 飢餓
            "[2026-12-18T10:30:01.200+0000][1900.0s][info][gc,start    ] GC(9) Pause Full (CodeCache GC Threshold)",
            "[2026-12-18T10:30:01.200+0000][1900.0s][info][gc          ] GC(9) Pause Full (CodeCache GC Threshold) 210M->95M(371M) 1200.000ms",
            "[2026-12-18T10:30:01.200+0000][1900.0s][info][gc,cpu      ] GC(9) User=0.30s Sys=0.02s Real=1.20s",
            // 짧은 정지 — 기본 --min-ms 100 에서 빠진다
            // [JA] 短い停止 — 既定の --min-ms 100 で除かれる
            "[2026-12-18T10:31:00.000+0000][1960.0s][info][gc          ] GC(10) Pause Young (Allocation Failure) 50M->20M(371M) 12.000ms",
            "[2026-12-18T10:31:00.000+0000][1960.0s][info][gc,cpu      ] GC(10) User=0.01s Sys=0.00s Real=0.01s",
            "");

    @Test
    @DisplayName("🔴 판정 — Real ≥ 2 × (User + Sys) 면 'CPU 굶음', 아니면 'GC 일' · 짧은 정지는 뺀다 · 스로틀 ms · 노드 바쁨 · steal · 직전 문턱 줄을 같은 줄에")
    void reportFlagsCpuStarvationWithThrottleAndTrigger() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        Path d = Files.createDirectories(tmp.resolve("run"));
        Files.writeString(d.resolve("cart-a.gc.log"), GC_LOG);
        Files.writeString(d.resolve("pods.tsv"), "cart-a\tcart-service\tnode-a\t2026-12-18T09:00:00Z\n");
        long t = 1797589800L; // 2026-12-18T10:30:00Z — 정지 GC(9) 는 10:30:00.0 ~ 10:30:01.2
        // [JA] 2026-12-18T10:30:00Z — 停止 GC(9) は 10:30:00.0 〜 10:30:01.2
        Files.writeString(d.resolve("cart-a.cpu.log"), String.join("\n",
                "T " + (t - 2), "usage_usec 1000", "nr_throttled 10", "throttled_usec 50000",
                "T " + (t + 3), "usage_usec 2000", "nr_throttled 18", "throttled_usec 950000", ""));
        // 노드: 바쁨 = 1 − idle 차 / 합계 차 → 1 − 10/100 = 90%, steal 20/100 = 20%
        // [JA] ノード: 忙しさ = 1 − idle の差 / 合計の差 → 90%、steal 20/100 = 20%
        Files.writeString(d.resolve("node-node-a.cpu.log"), String.join("\n",
                "T " + (t - 2), "cpu  100 0 100 1000 0 0 0 0 0 0",
                "T " + (t + 3), "cpu  150 0 120 1010 0 0 0 20 0 0", ""));
        Files.writeString(d.resolve("cart-a.codecache.log"),
                "[2026-12-18T10:29:59.500+0000][1898.3s][debug][codecache   ] Triggering threshold (7.500%) GC due to allocating 9.000% since last unloading (50.000% used -> 59.000% used)\n");

        Run r = exec(List.of("python3", "-I", repoRoot().resolve("ops/tools/gc-cpu-report.py").toString(), d.toString()), Map.of());
        assertThat(r.code()).as(r.out()).isZero();
        String starved = r.out().lines().filter(l -> l.contains("| 9 |")).findFirst().orElseThrow();
        assertThat(starved).contains("Pause Full (CodeCache GC Threshold)").contains("| 1200.0 |").contains("| 3.8 |")
                .as("스로틀 950000 − 50000 µs").contains("| 900 |")
                .as("노드 바쁨 · steal").contains("node-a 90 · 20")
                .contains("Triggering threshold (7.500%)").endsWith("| CPU 飢餓 |");
        String calm = r.out().lines().filter(l -> l.contains("| 5 |")).findFirst().orElseThrow();
        assertThat(calm).endsWith("| GC の仕事 |").as("표본이 구간을 덮지 않으면 비운다").contains("| - |");
        assertThat(r.out()).doesNotContain("| 10 |").contains("停止 2 件 — CPU 飢餓 1 · GC の仕事 1");
    }

    @Test
    @DisplayName("반대 방향 — Real 이 User+Sys 의 2배 바로 아래면 'GC 일'(문턱을 느슨하게 당기지 않는다) · 50ms 아래는 굶음이 아니다")
    void reportDoesNotFlagBelowThreshold() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        Path d = Files.createDirectories(tmp.resolve("run2"));
        Files.writeString(d.resolve("p.gc.log"), String.join("\n",
                "[2026-12-18T11:00:00.000+0000][1.0s][info][gc] GC(1) Pause Full (CodeCache GC Threshold) 1M->1M(9M) 390.000ms",
                "[2026-12-18T11:00:00.000+0000][1.0s][info][gc,cpu] GC(1) User=0.19s Sys=0.01s Real=0.39s",
                "[2026-12-18T11:00:01.000+0000][2.0s][info][gc] GC(2) Pause Young (Allocation Failure) 1M->1M(9M) 40.000ms",
                "[2026-12-18T11:00:01.000+0000][2.0s][info][gc,cpu] GC(2) User=0.00s Sys=0.00s Real=0.04s", ""));
        Run r = exec(new ArrayList<>(List.of("python3", "-I", repoRoot().resolve("ops/tools/gc-cpu-report.py").toString(),
                d.toString(), "--min-ms", "10")), Map.of());
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out().lines().filter(l -> l.contains("| 1 |")).findFirst().orElseThrow()).endsWith("| GC の仕事 |");
        assertThat(r.out().lines().filter(l -> l.contains("| 2 |")).findFirst().orElseThrow()).endsWith("| GC の仕事 |");
    }
}
