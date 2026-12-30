package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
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
 * ops/aws-prod/verify.sh — 검증 모드(docs/143 §6): 한 달 시간 한도 안에서만 띄우고, 쓴 시간은 보수적으로 센다.
 *
 * <p>계속 켜 두면 월 약 $530 ~ 580 인 구성을 예산 $80 안에서 쓰려고 '켠 시간만' 낸다. 한도를 넘거나 이미 떠 있으면
 * apply 를 부르지 않는다 · 운영 작업 공간(default)은 거절 · apply 는 확인을 묻는다(-auto-approve 없음) · 지난달에 걸친 시간은
 * 이달 첫날로 자른다. 진짜 terraform 대신 부른 인자를 적는 가짜를 쓴다(AWS 에 닿지 않는다). 기록 · 변수 파일은 임시 디렉터리.
 *
 * <p>[JA] 検証モードのラッパー — 月の時間上限内だけ立てる。上限超過・起動中なら apply を呼ばない、default ワークスペースは拒否、
 *      -auto-approve なし、先月にまたがる時間は月初で切る。偽の terraform で回す(AWS に触れない)。
 */
@DisplayName("ops/aws-prod/verify.sh — 월 시간 한도 · 이미 떠 있으면 거절 · default 작업 공간 거절 · 확인 없는 apply 없음 · 달 경계")
class AwsProdVerifyScriptTest {

    /** 2027-01-01T00:00:00Z */
    private static final long JAN1 = 1798761600L;

    @TempDir
    Path tmp;

    private Path calls;
    private Path log;
    private Path vars;
    private Path fakeTf;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")) && onPath("python3"), "bash · python3 가 없다");
        calls = tmp.resolve("calls.txt");
        log = tmp.resolve("hours.log");
        vars = tmp.resolve("verify.tfvars");
        Files.writeString(vars, "region = \"ap-northeast-2\"\n");
        fakeTf = tmp.resolve("terraform");
        // output 은 실패 — 토큰 파라미터를 지우는 aws 호출까지 가지 않는다
        // [JA] output は失敗 — トークンパラメータを消す aws の呼び出しまで行かない
        Files.writeString(fakeTf, "#!/bin/bash\necho \"$*\" >> '" + calls + "'\n[ \"$1\" = output ] && exit 1\nexit 0\n");
        Files.setPosixFilePermissions(fakeTf, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private static boolean onPath(String tool) {
        for (String d : System.getenv().getOrDefault("PATH", "").split(":")) {
            if (!d.isEmpty() && Files.isExecutable(Path.of(d, tool))) return true;
        }
        return false;
    }

    private record Run(int code, String out) {}

    private Run run(String action, long now, Map<String, String> extra) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", repoRoot().resolve("ops/aws-prod/verify.sh").toString(), action)
                .redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("TERRAFORM", fakeTf.toString());
        env.put("HOURS_LOG", log.toString());
        env.put("VARS", vars.toString());
        env.put("NOW_EPOCH", Long.toString(now));
        env.remove("TF_VERIFY_WORKSPACE");
        env.remove("HOURS_LIMIT");
        env.putAll(extra);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private String calls() throws Exception {
        return Files.exists(calls) ? Files.readString(calls, StandardCharsets.UTF_8) : "";
    }

    @Test
    @DisplayName("🔴 up → down — 검증 작업 공간 · 확인을 묻는 apply · 두 번째 up 거절 · 쓴 시간 2.0")
    void upDownCountsHours() throws Exception {
        long up = JAN1 + 86_400 * 9;
        Run first = run("up", up, Map.of());
        assertThat(first.code()).as(first.out()).isZero();
        assertThat(calls()).contains("workspace select -or-create verify").contains("apply -var-file=" + vars)
                .as("apply 는 사람이 확인한다").doesNotContain("-auto-approve");
        assertThat(Files.readString(log)).isEqualTo(up + " up\n");

        Run again = run("up", up + 60, Map.of());
        assertThat(again.code()).isNotZero();
        assertThat(again.out()).contains("既に起動している");
        assertThat(calls().split("apply", -1)).as("두 번째 apply 없음").hasSize(2);

        Run down = run("down", up + 7_200, Map.of("NOW_DOWN_EPOCH", Long.toString(up + 7_200)));
        assertThat(down.code()).as(down.out()).isZero();
        assertThat(calls()).contains("destroy -var-file=" + vars);
        assertThat(run("status", up + 9_000, Map.of()).out()).contains("今月 2.0 / 100 時間").contains("停止している");
    }

    @Test
    @DisplayName("🔴 한도를 다 썼으면 · default 작업 공간이면 · 변수 파일이 없으면 apply 를 부르지 않는다")
    void refusesWithoutApply() throws Exception {
        long t = JAN1 + 86_400 * 20;
        Files.writeString(log, (t - 400_000) + " up\n" + (t - 400_000 + 100 * 3_600) + " down\n");
        Run over = run("up", t, Map.of());
        assertThat(over.code()).isNotZero();
        assertThat(over.out()).contains("上限 100 時間を使い切った");
        assertThat(run("up", t, Map.of("HOURS_LIMIT", "101")).code()).as("한도를 올리면 띄운다").isZero();

        Files.writeString(log, "");
        Files.deleteIfExists(calls);
        Run ws = run("up", t, Map.of("TF_VERIFY_WORKSPACE", "default"));
        assertThat(ws.code()).isNotZero();
        assertThat(ws.out()).contains("default は本番の状態");
        Files.delete(vars);
        Run noVars = run("up", t, Map.of());
        assertThat(noVars.code()).isNotZero();
        assertThat(noVars.out()).contains("がない");
        assertThat(calls()).doesNotContain("apply");
        assertThat(Files.readString(log)).as("거절한 up 은 기록하지 않는다").isEmpty();
    }

    @Test
    @DisplayName("지난달에 시작해 이달에 끝난 시간은 이달 첫날부터만 센다 · 떠 있는 동안은 지금까지 센다")
    void clipsToMonthStart() throws Exception {
        Files.writeString(log, (JAN1 - 3_600) + " up\n" + (JAN1 + 3_600) + " down\n" + (JAN1 + 86_400) + " up\n");
        assertThat(run("status", JAN1 + 86_400 + 1_800, Map.of()).out()).contains("今月 1.5 / 100 時間").contains("今起動中");
    }
}
