package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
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
 * JVM 사실 표(ops/60-jvm-facts.sh) — docs/92 §2.
 *
 * <p>가짜 kubectl 의 {@code exec} 가 파드 대신 <b>이 시험의 실제 JVM</b> 으로 스크립트의 탐침을 돌린다 — 그래서 표의 값은 진짜
 * 에르고노믹스다. 컨테이너 한도는 {@code -XX:ActiveProcessorCount} · {@code -XX:MaxRAM} 으로 흉내 낸다(JVM 이 cgroup 대신 쓰는 입력).
 * 지키는 것: ① 1 코어면 Serial · ForkJoin 병렬도 1, 4 코어면 G1 · 3 — 표가 JVM 의 실제 선택을 옮긴다. ② 최대 힙 = 한도 × 50%(이미지의
 * JVM_MAX_RAM_PERCENTAGE). ③ JAVA_OPTS 의 {@code -Xlog:…:file=} 은 빼고 띄운다 — 돌고 있는 JVM 의 gc.log 를 덮지 않는다.
 * ④ 운영 클러스터는 ALLOW_PROD=1 없이는 파드에 아무것도 하지 않는다. ⑤ 파드가 없거나 JVM 이 못 떠도 다른 서비스는 계속한다.
 *
 * <p>[JA] JVM 事実表(ops/60-jvm-facts.sh)— docs/92 §2。
 * 偽 kubectl の {@code exec} が Pod の代わりに<b>このテストの本物の JVM</b> でスクリプトのプローブを回す — そのため表の値は本物の
 * エルゴノミクスである。コンテナの上限は {@code -XX:ActiveProcessorCount} · {@code -XX:MaxRAM} で模倣する(JVM が cgroup の代わりに使う入力)。
 * 守ること: ① 1 コアなら Serial · ForkJoin 並列度 1、4 コアなら G1 · 3 — 表が JVM の実際の選択を写す。② 最大ヒープ = 上限 × 50%(イメージの
 * JVM_MAX_RAM_PERCENTAGE)。③ JAVA_OPTS の {@code -Xlog:…:file=} は外して起動する — 動いている JVM の gc.log を上書きしない。
 * ④ 本番クラスターは ALLOW_PROD=1 なしには Pod に何もしない。⑤ Pod がないか JVM が起動できなくても、他のサービスは続ける。
 *
 * <p>[JA] 偽 kubectl の exec がこのテストの本物の JVM でプローブを回す — 表の値は本物のエルゴノミクス。
 *
 * <p>[JA] 偽 kubectl の exec がこのテストの本物の JVM でプローブを回す — 表の値は本物のエルゴノミクス。
 *
 * <p>[JA] 偽 kubectl の exec がこのテストの本物の JVM でプローブを回す — 表の値は本物のエルゴノミクス。
 */
@DisplayName("ops/60 — JVM 사실 표 (docs/92 §2)")
class JvmFactsScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix") && Files.isExecutable(Path.of("/bin/bash"));
    }

    private record Run(int code, String out) {
    }

    private void exe(Path file, String body) throws IOException {
        Files.writeString(file, "#!/bin/bash\n" + body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /** 가짜 kubectl — 부른 것을 calls 에, exec 는 마지막 인자(탐침)를 이 기계에서 sh -c 로. FAKE_NOPOD · FAKE_EXEC_FAIL 의 서비스는 빠진다. */
    // [JA] 偽の kubectl — 呼んだものを calls に、exec は最後の引数(プローブ)をこのマシンで sh -c で。FAKE_NOPOD · FAKE_EXEC_FAIL のサービスは外れる。
    private Run run(Map<String, String> env, String... services) throws Exception {
        assumeTrue(posix(), "bash · POSIX 가 없다");
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        exe(bin.resolve("kubectl"), """
                echo "kubectl $*" >> "$FAKE/calls"
                case "$*" in
                  *configmap*ecommerce-config*) echo "${FAKE_URL-https://shop.lab}" ;;
                  *"get pods -l app="*) a="$*"; a="${a#*app=}"; s="${a%% *}"
                     for m in ${FAKE_NOPOD:-}; do [ "$m" = "$s" ] && exit 0; done; echo "$s-pod-1" ;;
                  *nodeName*) echo k3s-agent1 ;;
                  *limits.cpu*) echo 1 ;;
                  *limits.memory*) echo 768Mi ;;
                  *" exec "*)
                     for m in ${FAKE_EXEC_FAIL:-}; do case "$*" in *" exec $m-pod-1 "*) echo "OCI runtime exec failed"; exit 1 ;; esac; done
                     for last; do :; done; sh -c "$last" ;;
                esac
                """);
        List<String> cmd = new ArrayList<>(List.of("bash", repoRoot().resolve("ops/60-jvm-facts.sh").toString()));
        cmd.addAll(List.of(services));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(tmp.toFile()).redirectErrorStream(true);
        // 파드 안의 java 대신 이 시험의 JVM
        // [JA] ポッド内の java の代わりにこの試験の JVM
        pb.environment().put("PATH", bin + ":" + Path.of(System.getProperty("java.home"), "bin") + ":" + System.getenv("PATH"));
        pb.environment().put("FAKE", tmp.toString());
        pb.environment().put("OUT", tmp.resolve("out").toString());
        pb.environment().put("JVM_MAX_RAM_PERCENTAGE", "50");
        pb.environment().remove("JAVA_TOOL_OPTIONS");
        pb.environment().remove("JDK_JAVA_OPTIONS");
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private String row(Run r, String service) {
        return r.out().lines().filter(l -> l.startsWith("| " + service + " |")).findFirst().orElse("");
    }

    private String calls() throws IOException {
        Path c = tmp.resolve("calls");
        return Files.exists(c) ? Files.readString(c) : "";
    }

    @Test
    @DisplayName("🔴 1 코어 · 768Mi → Serial · 최대 힙 384M · ForkJoin 1, -Xlog 파일 옵션은 빼고 띄운다(돌고 있는 JVM 의 gc.log 를 덮지 않는다)")
    void oneCoreGivesSerialAndTheLogOptionIsStripped() throws Exception {
        Path gcLog = tmp.resolve("running-jvm-gc.log");
        Run r = run(Map.of("JAVA_OPTS", "-XX:ActiveProcessorCount=1 -XX:MaxRAM=805306368 -Xlog:gc*:file=" + gcLog),
                "catalog-service");
        assertThat(r.code()).as(r.out()).isZero();
        String row = row(r, "catalog-service");
        assertThat(row).as(r.out()).contains("| 1 / 768Mi |").contains("| Serial |").contains("| 384M |");
        assertThat(row.split("\\|")[15].strip()).as("ForkJoin 병렬도 — 본 CPU 1 이면 1").isEqualTo("1");
        assertThat(gcLog).as("-Xlog:…:file= 은 탐침에서 뺀다").doesNotExist();
        assertThat(tmp.resolve("out/jvm-facts.md")).content().contains("| catalog-service | catalog-service-pod-1 |");
        assertThat(tmp.resolve("out/raw/catalog-service.txt")).content().contains("MaxHeapSize");
    }

    @Test
    @DisplayName("🔴 힙 비율 옵션은 파드의 엔트리포인트(PID 1 명령줄)에서 — 첫 힙 = 최대 힙 이미지면 첫 힙도 384M, 엔트리포인트에 없으면 예전처럼 최대만")
    void heapFlagsComeFromThePodEntrypoint() throws Exception {
        // 🐛 2026-11-28 실습: 이미지는 -XX:InitialRAMPercentage(첫 힙 = 최대)인데 탐침은 MaxRAMPercentage 만 넣어 '첫 힙 12M' 으로 보였다
        //    (실제 JVM 은 GC 로그의 Heap Initial Capacity 384M).
        // [JA] 2026-11-28 実習: イメージは -XX:InitialRAMPercentage(最初のヒープ = 最大)なのに探針が MaxRAMPercentage だけを入れ「最初のヒープ 12M」に見えた(実際の JVM は GC ログの Heap Initial Capacity 384M)。
        Path ep = tmp.resolve("cmdline");
        Files.write(ep, ("sh\0-c\0java -XX:MaxRAMPercentage=${JVM_MAX_RAM_PERCENTAGE} -XX:InitialRAMPercentage=${JVM_MAX_RAM_PERCENTAGE}"
                + " -XX:ErrorFile=/var/log/jvm/hs_err_pid%p.log ${JAVA_OPTS} -jar /app/app.jar").getBytes(StandardCharsets.UTF_8));
        String opts = "-XX:ActiveProcessorCount=1 -XX:MaxRAM=805306368";
        Run withEntry = run(Map.of("JAVA_OPTS", opts, "JVM_FACTS_ENTRYPOINT", ep.toString()), "gateway-server");
        assertThat(withEntry.code()).as(withEntry.out()).isZero();
        assertThat(row(withEntry, "gateway-server")).as(withEntry.out()).contains("| 384M | 384M |");

        Files.write(ep, "/sbin/init\0splash".getBytes(StandardCharsets.UTF_8));
        Run without = run(Map.of("JAVA_OPTS", opts, "JVM_FACTS_ENTRYPOINT", ep.toString()), "gateway-server");
        assertThat(without.code()).as(without.out()).isZero();
        String row = row(without, "gateway-server");
        assertThat(row).as("엔트리포인트에 힙 옵션이 없으면 최대만 — 첫 힙은 JVM 기본(작다)").contains("| 384M |").doesNotContain("| 384M | 384M |");
    }

    @Test
    @DisplayName("🔴 4 코어 → G1 · ForkJoin 3(CPU − 1) — 표는 고정값이 아니라 JVM 의 실제 선택을 옮긴다")
    void fourCoresGiveG1AndForkJoinThree() throws Exception {
        Run r = run(Map.of("JAVA_OPTS", "-XX:ActiveProcessorCount=4 -XX:MaxRAM=805306368"), "gateway-server");
        assertThat(r.code()).as(r.out()).isZero();
        String row = row(r, "gateway-server");
        assertThat(row).as(r.out()).contains("| G1 |").contains("| 4 |");
        assertThat(row.split("\\|")[15].strip()).as("ForkJoin 병렬도").isEqualTo("3");
    }

    @Test
    @DisplayName("운영 클러스터는 ALLOW_PROD=1 없이는 파드에 아무것도 하지 않는다 — 있으면 돈다")
    void productionNeedsExplicitPermission() throws Exception {
        Run refused = run(Map.of("FAKE_URL", "https://www.ysyproject.com", "JAVA_OPTS", "-XX:ActiveProcessorCount=1"), "catalog-service");
        assertThat(refused.code()).isEqualTo(2);
        assertThat(refused.out()).contains("本番クラスタ").contains("ALLOW_PROD=1");
        assertThat(calls()).doesNotContain(" exec ").doesNotContain("get pods");

        Run allowed = run(Map.of("FAKE_URL", "https://www.ysyproject.com", "ALLOW_PROD", "1",
                "JAVA_OPTS", "-XX:ActiveProcessorCount=1 -XX:MaxRAM=805306368"), "catalog-service");
        assertThat(allowed.code()).as(allowed.out()).isZero();
        assertThat(allowed.out()).contains("本番クラスタ").contains("| Serial |");
    }

    @Test
    @DisplayName("파드가 없거나 JVM 을 못 띄운 서비스는 그 줄에 적고, 나머지는 계속한다")
    void missingPodOrFailedProbeDoesNotStopTheOthers() throws Exception {
        Run r = run(Map.of("JAVA_OPTS", "-XX:ActiveProcessorCount=1 -XX:MaxRAM=805306368",
                "FAKE_NOPOD", "config-server", "FAKE_EXEC_FAIL", "chat-service"),
                "config-server", "chat-service", "order-service");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(row(r, "config-server")).contains("Pod なし");
        assertThat(row(r, "chat-service")).contains("JVM を立ち上げられなかった");
        assertThat(row(r, "order-service")).contains("| Serial |");
    }

    @Test
    @DisplayName("서비스 이름은 영소문자 · 숫자 · - 만 — 파드 안 셸로 가는 값이다")
    void serviceNamesAreValidated() throws Exception {
        Run r = run(Map.of(), "catalog;rm -rf /");
        assertThat(r.code()).isEqualTo(2);
        assertThat(calls()).isEmpty();
    }
}
