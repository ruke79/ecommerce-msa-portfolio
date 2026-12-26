package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/dependency-check/gate.py — 의존성 점검의 CI 게이트(docs/137 P1). 기준 목록에 없는 CVSS 7 이상 · 기한 지난 기준은 실패,
 * 낮은 점수 · 기준에 있는 것은 통과, 더 나오지 않는 기준은 알림만. Boot jar 안쪽 jar 는 안쪽 이름으로 센다.
 *
 * [JA] 基準一覧にない CVSS 7 以上 · 期限切れの基準は失敗、低い点数 · 基準にあるものは通過、もう出ない基準は通知だけ。
 */
@DisplayName("ops/dependency-check/gate.py · 의존성 점검 게이트")
class DependencyCheckGateTest {

    @TempDir
    Path tmp;

    private Path report;
    private Path baseline;

    private record Run(int code, String out) {}

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @BeforeEach
    void files() throws Exception {
        Process p = new ProcessBuilder("bash", "-c", "command -v python3").start();
        assumeTrue(p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0, "python3 가 없다");
        report = tmp.resolve("report.json");
        // 안쪽 jar(패키지 없음) · maven 패키지 · npm 하나씩 — 점수 9.8 · 7.5 · 5.0 ／ [JA] 内側の jar · maven · npm
        Files.writeString(report, """
                {"dependencies": [
                  {"fileName": "catalog-service-0.0.1-SNAPSHOT.jar: spring-core-6.2.19.jar", "packages": [],
                   "vulnerabilities": [{"name": "CVE-2026-1111", "cvssv3": {"baseScore": 9.8}}]},
                  {"fileName": "x.jar: netty-codec-4.1.142.Final.jar", "packages": [{"id": "pkg:maven/io.netty/netty-codec@4.1.142.Final"}],
                   "vulnerabilities": [{"name": "CVE-2026-2222", "cvssv3": {"baseScore": 7.5}}]},
                  {"fileName": "ws:8.0.0", "packages": [{"id": "pkg:npm/ws@8.0.0"}],
                   "vulnerabilities": [{"name": "GHSA-low", "cvssv3": {"baseScore": 5.0}}]}
                ]}
                """);
        baseline = tmp.resolve("baseline.txt");
    }

    private Run gate(String... extra) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("python3", repoRoot().resolve("ops/dependency-check/gate.py").toString(),
                report.toString(), "--baseline", baseline.toString(), "--today", "2027-01-15"));
        cmd.addAll(List.of(extra));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    @Test
    @DisplayName("기준이 비어 있으면 CVSS 7 이상 둘로 실패 — 안쪽 jar 이름 · maven 좌표로 센다, 5.0 은 세지 않는다")
    void newFindingsFail() throws Exception {
        Run r = gate();
        assertThat(r.code()).as(r.out()).isEqualTo(1);
        assertThat(r.out()).contains("jar:spring-core|CVE-2026-1111", "maven:io.netty/netty-codec|CVE-2026-2222")
                .doesNotContain("GHSA-low").doesNotContain("catalog-service|");
    }

    @Test
    @DisplayName("기준에 있으면 통과 · 기한이 지나면 실패 · 더 나오지 않는 줄은 알림만")
    void baselineAndExpiry() throws Exception {
        Files.writeString(baseline, String.join("\n",
                "# 주석",
                "jar:spring-core|CVE-2026-1111|2027-03-31|Boot 4 로 고친다",
                "maven:io.netty/netty-codec|CVE-2026-2222|2027-03-31|까닭",
                "npm:old|GHSA-gone|2027-03-31|이미 고침", ""));
        Run ok = gate();
        assertThat(ok.code()).as(ok.out()).isZero();
        assertThat(ok.out()).contains("新しいもの 0").contains("::notice::").contains("npm:old|GHSA-gone");

        Files.writeString(baseline, "jar:spring-core|CVE-2026-1111|2027-01-01|기한 지남\nmaven:io.netty/netty-codec|CVE-2026-2222|2027-03-31|까닭\n");
        Run late = gate();
        assertThat(late.code()).isEqualTo(1);
        assertThat(late.out()).contains("基準の期限(2027-01-01)が過ぎた");
    }

    @Test
    @DisplayName("저장소의 baseline.txt 는 모양이 맞고 줄마다 까닭이 있다")
    void repoBaselineIsWellFormed() throws Exception {
        for (String line : Files.readAllLines(repoRoot().resolve("ops/dependency-check/baseline.txt"))) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\\|", 4);
            assertThat(f).as(line).hasSize(4);
            assertThat(f[2]).as(line).matches("\\d{4}-\\d{2}-\\d{2}");
            assertThat(f[3].strip()).as(line).isNotEmpty().doesNotContain("TODO");
        }
    }
}
