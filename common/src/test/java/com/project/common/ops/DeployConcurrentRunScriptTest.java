package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/28 의 중복 실행 막기 · ops/tools/deploy-running.sh(docs/93 §0-5 ⑦) — 실제 ps 와 실제 프로세스로 돌린다.
 *
 * <p>2026-12-07 의 ops/28 이 이미지 확인 단계에서 Ctrl+Z 로 멈춘 채 5일 남았고, 잠금이 없어 두 번째 실행이 경고 없이 떴다.
 * 이제 ops/28 은 시작할 때 살아 있는 다른 실행(멈춘 것 포함)을 찾으면 클러스터에 닿기 전에 멈추고 정리 명령을 알려 준다.
 * 자기 자신 · 자기 $(…) 서브셸은 프로세스 그룹으로 뺀다. 다른 시험과 섞이지 않게 스크립트 사본에 무작위 이름을 붙인다.
 *
 * <p>[JA] ops/28 の重複実行防止 — 実際の ps と実際のプロセスで回す。止まった(Ctrl+Z)実行を含め、他の実行があればクラスターに
 *      触れる前に止まり、片付けのコマンドを示す。自分自身はプロセスグループで除く。他の試験と混ざらないようコピーに乱数の名前を付ける。
 */
@DisplayName("ops/28 — 다른 실행(멈춘 Ctrl+Z 포함)이 있으면 시작하지 않는다 · deploy-running.sh")
class DeployConcurrentRunScriptTest {

    @TempDir
    Path tmp;

    private String name;
    private Path script;
    private final List<Process> spawned = new ArrayList<>();

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean tools() {
        for (String t : new String[] { "bash", "setsid", "ps" }) {
            boolean found = false;
            for (String d : System.getenv().getOrDefault("PATH", "").split(":")) {
                if (!d.isEmpty() && Files.isExecutable(Path.of(d, t))) { found = true; break; }
            }
            if (!found) return false;
        }
        return true;
    }

    private record Run(int code, String out) {}

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(tools(), "bash · setsid · ps 가 없다");
        // 사본: <tmp>/ops/<무작위>-28-deploy.sh + ops/tools/deploy-running.sh — ops/28 은 ROOT=$(dirname $0)/.. 의 도구를 부른다
        // [JA] コピー: <tmp>/ops/<乱数>-28-deploy.sh + ops/tools/deploy-running.sh — ops/28 は ROOT=$(dirname $0)/.. の道具を呼ぶ
        name = "t" + UUID.randomUUID().toString().substring(0, 8) + "-28-deploy.sh";
        Files.createDirectories(tmp.resolve("ops/tools"));
        script = tmp.resolve("ops/" + name);
        Files.copy(repoRoot().resolve("ops/28-deploy.sh"), script);
        Files.copy(repoRoot().resolve("ops/tools/deploy-running.sh"), tmp.resolve("ops/tools/deploy-running.sh"));
        Files.createDirectories(tmp.resolve("bin"));
        // 가짜 kubectl — 닿으면 남긴다(중복이면 닿기 전에 멈춰야 한다)
        // [JA] 偽の kubectl — 触れたら残す(重複なら触れる前に止まらねばならない)
        Path k = tmp.resolve("bin/kubectl");
        Files.writeString(k, "echo \"kubectl $*\" >> \"$FAKE/kubectl.log\"; exit 1\n");
        Files.setPosixFilePermissions(k, PosixFilePermissions.fromString("rwx------"));
    }

    @AfterEach
    void tearDown() {
        spawned.forEach(Process::destroyForcibly);   // SIGKILL 은 멈춘 프로세스에도 닿는다 [JA] SIGKILL は止まったプロセスにも届く
    }

    /** 다른 '배포' 하나 — 명령줄이 {@code <argv0> 300} 인 sleep(exec -a — 뒤의 300 은 sleep 의 인자 · setsid 로 자기 프로세스 그룹). [JA] 他の「デプロイ」一つ — コマンドラインが <argv0> 300 の sleep(setsid で自分のプロセスグループ)。 @return PID */
    private long other(String argv0, boolean stopped) throws Exception {
        Process p = new ProcessBuilder("setsid", "bash", "-c", "exec -a \"$0\" sleep 300", argv0).start();
        spawned.add(p);
        long pid = p.pid();
        // exec 가 끝나 명령줄이 바뀔 때까지. 🐛 예전 조건은 '첫 낱말(bash)로 시작' · '이름이 들어 있음' 이라 exec 전의
        // `bash -c exec -a … <argv0>` 도 곧바로 통과했다 — 그때 STOP 하면 명령줄이 argv0 가 아니어서 ops/28 이 멈춘 실행을
        // 못 알아봤다(전체 실행에서 세 번에 한 번 실패). 이제 첫 인자가 argv0 통째인지 본다(exec -a 뒤: "<argv0>\0300\0").
        // [JA] exec 完了まで待つ。以前の条件は exec 前の `bash -c …` も通し、その状態で STOP すると ops/28 が止まった実行を見分けられなかった。
        Path cmdline = Path.of("/proc/" + pid + "/cmdline");
        for (int i = 0; i < 100; i++) {
            if (Files.exists(cmdline) && Files.readString(cmdline).startsWith(argv0 + "\0")) break;
            Thread.sleep(50);
        }
        if (stopped) {
            new ProcessBuilder("kill", "-STOP", Long.toString(pid)).start().waitFor(5, TimeUnit.SECONDS);
            for (int i = 0; i < 50 && !Files.readString(Path.of("/proc/" + pid + "/stat")).matches("^\\d+ \\(.*\\) T .*\\s*"); i++) {
                Thread.sleep(50);
            }
        }
        return pid;
    }

    private Run run(Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", script.toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(tmp.toFile()).redirectErrorStream(true);
        pb.environment().put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        pb.environment().put("HOME", tmp.toString());
        pb.environment().put("FAKE", tmp.toString());
        pb.environment().put("DEPLOY_SCRIPT_NAME", name);
        pb.environment().remove("ALLOW_PARALLEL_DEPLOY");
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private Run helper(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("bash", tmp.resolve("ops/tools/deploy-running.sh").toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("DEPLOY_SCRIPT_NAME", name);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    @Test
    @DisplayName("🔴 멈춘(Ctrl+Z) 실행이 있으면 클러스터에 닿기 전에 멈추고 PID · 정리 명령(kill -KILL -- -<PGID>)을 알린다")
    void stoppedRunBlocksStart() throws Exception {
        long pid = other("bash " + script + " local latest", true);
        Run r = run(Map.of(), "local", "latest");
        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("止まった(Ctrl+Z) ops/28 — PID " + pid)
                .contains("kill -KILL -- -" + pid)
                .contains("他の ops/28 の実行があります");
        assertThat(tmp.resolve("kubectl.log")).as("중복이면 클러스터에 닿지 않는다").doesNotExist();
    }

    @Test
    @DisplayName("🔴 도는 실행이 있어도 멈춘다 · ALLOW_PARALLEL_DEPLOY=1 이면 경고만 하고 다음 단계로")
    void runningRunBlocksUnlessAllowed() throws Exception {
        long pid = other("bash " + script + " local latest", false);
        Run r = run(Map.of(), "local", "latest");
        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("他の ops/28 が実行中 — PID " + pid).contains("他の ops/28 の実行があります");

        Run allowed = run(Map.of("ALLOW_PARALLEL_DEPLOY", "1"), "local", "latest");
        assertThat(allowed.out()).contains("ALLOW_PARALLEL_DEPLOY=1").doesNotContain("他の ops/28 の実行があります")
                .as("검사를 지나 다음 단계(오버레이 확인)까지 간다").contains("オーバーレイがありません");
    }

    @Test
    @DisplayName("🔴 다른 실행이 없으면 자기 자신 · 자기 $(…) 서브셸에 걸리지 않는다 · --dry-run · --report 는 보지 않는다")
    void selfAndReadOnlyModesPass() throws Exception {
        Run r = run(Map.of(), "local", "latest");
        assertThat(r.out()).doesNotContain("他の ops/28").contains("オーバーレイがありません");

        other("bash " + script + " local latest", true);
        Run dry = run(Map.of(), "--dry-run", "local", "latest");
        assertThat(dry.out()).doesNotContain("他の ops/28");
        Run report = run(Map.of(), "--report");
        assertThat(report.out()).doesNotContain("他の ops/28");
    }

    @Test
    @DisplayName("deploy-running.sh — 인터프리터가 실행하는 것만(less · vim 은 아니다) · bash -x 옵션 · 경로 · 상태 T 를 낸다")
    void helperMatchesOnlyRuns() throws Exception {
        other("less ops/" + name, false);
        other("vim " + script, false);
        assertThat(helper().out()).as("보기 · 편집은 배포가 아니다").isBlank();

        long a = other("/bin/bash -x ./ops/" + name + " local latest", false);
        long b = other("bash " + script + " local --config-only", true);
        String out = helper().out();
        assertThat(out.lines()).hasSize(2);
        assertThat(out).containsPattern("(?m)^" + a + " " + a + " S\\S* \\d+ /bin/bash -x \\./ops/" + name.replace(".", "\\.") + " local latest 300$")
                .containsPattern("(?m)^" + b + " " + b + " T\\S* \\d+ bash .*--config-only 300$");
        assertThat(helper("--exclude-pgid", Long.toString(b)).out()).as("부르는 쪽의 그룹은 뺀다").doesNotContain("--config-only").contains("-x");
    }
}
