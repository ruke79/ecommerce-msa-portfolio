package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 운영을 내리기 전 기록 보관(ops/82) — 가짜 kubectl · docker · curl 로 돌려, 운영을 바꾸는 명령이 없고 비밀이 담기지 않으며
 * 한 단계가 실패해도 나머지를 모으고 실패를 숨기지 않는지 본다.
 * [JA] 本番を止める前の記録保管(ops/82) — 偽の kubectl · docker · curl で、本番を変える命令がなく、秘密が入らず、一つの段階が
 * 失敗しても残りを集めて失敗を隠さないことを確かめる。
 */
@DisplayName("ops/82-prod-archive.sh — 운영 기록 보관")
class ProdArchiveScriptTest {

    private static final String KUBECTL = "#!/usr/bin/env bash\necho \"kubectl $*\" >> \"$CALLS\"\necho 'kind: List'\n";
    private static final String DOCKER = """
            #!/usr/bin/env bash
            echo "docker $*" >> "$CALLS"
            case "$*" in
              *"$FAIL_VOLUME"*" tar "*) [ -n "$FAIL_VOLUME" ] && exit 1 ;;
            esac
            case "$*" in *" tar "*) d=$(mktemp -d); echo x > "$d/a"; echo y > "$d/b"; tar -C "$d" -cf - .; rm -rf "$d" ;; *) echo 'n i s' ;; esac
            """;
    /** ALERTS 는 표본 셋(둘은 이어지고 하나는 떨어짐), 나머지는 한 줄. [JA] ALERTS は標本三つ(二つは連続、一つは離れる)。 */
    private static final String CURL = """
            #!/usr/bin/env bash
            start=$(sed -nE 's/.*start=([0-9]+).*/\\1/p' <<<"$*"); end=$(sed -nE 's/.*end=([0-9]+).*/\\1/p' <<<"$*"); step=$(sed -nE 's/.*step=([0-9]+).*/\\1/p' <<<"$*")
            [ -z "$start" ] || [ $(( (end - start) / step )) -le 11000 ] || { echo 'exceeded maximum resolution of 11,000 points' >&2; exit 22; }
            [ -z "$start" ] || echo "range $step $start $end" >> "$CALLS"
            case "$*" in
              *ALERTS*) echo '{"status":"success","data":{"result":[{"metric":{"alertname":"ServiceDown","severity":"critical","service":"cart"},"values":[[1000,"1"],[1300,"1"],[9000,"1"]]}]}}' ;;
              *query_range*5..*) if [ -n "$EMPTY_5XX" ]; then echo '{"status":"success","data":{"result":[]}}'; else echo '{"status":"success","data":{"result":[{"metric":{"service":"cart"},"values":[[86400,"1"]]}]}}'; fi ;;
              *query_range*) echo '{"status":"success","data":{"result":[{"metric":{"service":"cart"},"values":[[86400,"12"]]}]}}' ;;
              *objective*) echo '{"status":"success","data":{"result":[{"metric":{"slo":"order"},"value":[1,"0.99"]}]}}' ;;
              *errors*) echo '{"status":"success","data":{"result":[{"metric":{"slo":"order"},"value":[1,"2"]}]}}' ;;
              *) echo '{"status":"success","data":{"result":[{"metric":{"slo":"order"},"value":[1,"1000"]}]}}' ;;
            esac
            """;

    @TempDir
    Path tmp;
    private Path home;
    private Path out;

    private record Run(int code, String text) { }

    private static Path repoRoot() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("settings.gradle"))) {
            p = p.getParent();
        }
        return p;
    }

    @BeforeEach
    void setUp() throws IOException {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "bash · POSIX 권한이 없다");
        home = Files.createDirectories(tmp.resolve("home"));
        out = tmp.resolve("archive");
        Files.createDirectories(home.resolve("loadtest/journey"));
        Files.writeString(home.resolve("loadtest/journey/salt"), "do-not-copy");
        Files.writeString(home.resolve("loadtest/journey/runs.jsonl"), "{}\n");
        Files.createDirectories(home.resolve(".ecommerce-msa"));
        Files.writeString(home.resolve(".ecommerce-msa/deploy-journal.tsv"), "2026-12-29T16:49:00Z\tlocal\t96f1b0f4691c\tok\t-\n");
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        for (Map.Entry<String, String> e : Map.of("kubectl", KUBECTL, "docker", DOCKER, "fakecurl", CURL).entrySet()) {
            Files.setPosixFilePermissions(Files.writeString(bin.resolve(e.getKey()), e.getValue()), PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    private Run take(String failVolume) throws Exception {
        return take(failVolume, "");
    }

    private Run take(String failVolume, String empty5xx) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(List.of("bash", repoRoot().resolve("ops/82-prod-archive.sh").toString(), "take"));
        pb.environment().putAll(Map.of("HOME", home.toString(), "OUT", out.toString(), "CURL", "fakecurl", "MIN_FREE_GB", "0",
                "CALLS", tmp.resolve("calls.log").toString(), "FAIL_VOLUME", failVolume, "EMPTY_5XX", empty5xx,
                "PATH", tmp.resolve("bin") + ":" + System.getenv("PATH")));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String text = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), text);
    }

    @Test
    @DisplayName("🔴 운영은 읽기만 — kubectl 은 get · describe · top · version 뿐, Secret 은 이름만, 볼륨은 읽기 전용으로")
    void readsOnlyAndNeverDumpsSecrets() throws Exception {
        take("");
        List<String> calls = Files.readAllLines(tmp.resolve("calls.log"));
        assertThat(calls.stream().filter(c -> c.startsWith("kubectl "))).isNotEmpty().allSatisfy(c -> {
            assertThat(c).containsPattern("^kubectl (-n \\S+ )?(get|describe|top|version)\\b");
            if (c.contains("secret")) {
                assertThat(c).as("Secret 은 이름 · 종류 · 만든 날만").contains("custom-columns=NAME").doesNotContain("yaml");
            }
        });
        assertThat(calls.stream().filter(c -> c.contains("--volumes-from"))).hasSize(4)
                .allSatisfy(c -> assertThat(c).containsPattern("--volumes-from \\S+:ro ").contains("--network none"));
    }

    @Test
    @DisplayName("경보는 이어진 구간으로 묶고, SLO 는 비율까지 계산한다 · 여정의 소금은 담지 않는다 · 폴더는 본인만")
    void summarisesAndLeavesTheSaltOut() throws Exception {
        take("");
        assertThat(Files.readAllLines(out.resolve("metrics/alerts.csv"))).hasSize(3)
                .anySatisfy(l -> assertThat(l).contains("1970-01-01T00:16:40Z,1970-01-01T00:21:40Z,10,ServiceDown,critical"));
        assertThat(Files.readString(out.resolve("metrics/slo.csv"))).contains("order,1000,2.0").contains("99.8000");
        Process tar = new ProcessBuilder("tar", "-tzf", out.resolve("history/loadtest.tar.gz").toString()).start();
        assertThat(new String(tar.getInputStream().readAllBytes())).contains("runs.jsonl").doesNotContain("salt");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(out))).isEqualTo("rwx------");
    }

    @Test
    @DisplayName("🔴 한 단계가 실패해도 나머지는 모으고, 실패는 REPORT.md 와 종료 코드 1 로 알린다")
    void oneFailureDoesNotHideOrStop() throws Exception {
        Run r = take("loki:ro");
        assertThat(r.code()).isEqualTo(1);
        assertThat(Files.readString(out.resolve("REPORT.md"))).contains("| 原本 loki | ❌").contains("| 原本 prometheus | ✅")
                .contains("| 測定結果 | ✅");
        try (Stream<Path> volumes = Files.list(out.resolve("volumes"))) {
            assertThat(volumes.map(p -> p.getFileName().toString())).contains("prometheus.tar.gz", "grafana.tar.gz");
        }
        assertThat(Files.readString(out.resolve("SHA256SUMS"))).contains("metrics/alerts.csv");
    }

    @Test
    @DisplayName("🔴 경보 50일은 나눠 묻는다 — 한 질의의 11,000 점 상한을 넘지 않고, 구간 사이에 빈틈이 없다")
    void fiftyDaysOfAlertsAreAskedInParts() throws Exception {
        take("");
        assertThat(Files.readString(out.resolve("REPORT.md"))).contains("| 指標の要約(アラート · SLO · 日別) | ✅");
        List<long[]> parts = Files.readAllLines(tmp.resolve("calls.log")).stream().filter(c -> c.startsWith("range 300 "))
                .map(c -> c.split(" ")).map(c -> new long[] {Long.parseLong(c[2]), Long.parseLong(c[3])}).toList();
        assertThat(parts).hasSizeGreaterThan(1);
        assertThat(parts.get(parts.size() - 1)[1] - parts.get(0)[0]).isEqualTo(50 * 86400L);
        for (int i = 1; i < parts.size(); i++) {
            assertThat(parts.get(i)[0]).as("다음 구간은 5분 뒤부터").isEqualTo(parts.get(i - 1)[1] + 300);
        }
    }

    @Test
    @DisplayName("🔴 표가 비면 실패다 — 질의가 틀려 빈 파일만 남은 것을 '모았다' 고 하지 않는다")
    void anEmptyTableIsAFailure() throws Exception {
        assertThat(take("", "1").code()).isEqualTo(1);
        assertThat(Files.readString(out.resolve("REPORT.md"))).contains("| 指標の要約(アラート · SLO · 日別) | ❌");
        assertThat(Files.readString(out.resolve("errors.log"))).contains("daily-5xx.csv が空だ");
    }
}
