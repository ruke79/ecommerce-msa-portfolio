package com.project.common.ops;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ops/28 — 이미지(버전)와 매니페스트(체크아웃)가 같은 판인가. 2026-12-27 운영에서 옛 체크아웃으로 새 버전을 배포해 새 이미지에 옛 설정이 붙었다.
 *
 * <p>[JA] ops/28 — イメージ(バージョン)とマニフェスト(チェックアウト)が同じ版か。関数だけ切り出し、偽の kubectl と一時 git リポジトリで回す。
 */
@DisplayName("ops/28 — 체크아웃의 매니페스트가 배포할 버전과 같은가")
class DeployCheckoutMatchScriptTest {

    @TempDir
    Path tmp;
    private Path repo;
    private String first;
    private String docsOnly;
    private String manifestChanged;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private record Run(int code, String out) {}

    private Run sh(String env, String body) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", env + body).directory(repo.toFile()).redirectErrorStream(true);
        pb.environment().put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        pb.environment().put("GIT_CONFIG_GLOBAL", tmp.resolve("gitconfig").toString());
        pb.environment().remove("ALLOW_CHECKOUT_MISMATCH");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    private String commit(String file, String text) throws Exception {
        Files.createDirectories(repo.resolve(file).getParent());
        Files.writeString(repo.resolve(file), text);
        Run r = sh("", "git add -A && git commit -qm c && git rev-parse --short=12 HEAD");
        assertThat(r.code()).as(r.out()).isZero();
        return r.out().strip();
    }

    @BeforeEach
    void repository() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")) || Files.isExecutable(Path.of("/usr/bin/bash")), "no bash");
        repo = Files.createDirectories(tmp.resolve("repo"));
        Files.writeString(tmp.resolve("gitconfig"), "[user]\n\tname = t\n\temail = t@example.com\n[init]\n\tdefaultBranch = main\n");
        cluster("https://www.ysyproject.com");
        assertThat(sh("", "git init -q").code()).isZero();
        first = commit("k8s/10-configmap.yaml", "a: 1\n");
        docsOnly = commit("docs/x.md", "x\n");
        manifestChanged = commit("k8s/10-configmap.yaml", "a: 2\n");
        assertThat(sh("", "git checkout -q " + first).code()).isZero();
    }

    /** 가짜 kubectl — 공개 주소만 답한다. [JA] 公開アドレスだけ答える偽の kubectl。 */
    private void cluster(String url) throws Exception {
        Path f = tmp.resolve("bin/kubectl");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "#!/usr/bin/env bash\nprintf '%s' '" + url + "'\n");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwx------"));
    }

    private Run check(String env, String version) throws Exception {
        String script = repoRoot() + "/ops/28-deploy.sh";
        return sh("", "set -uo pipefail; NS=ecommerce; ENVIRONMENT=local; ROOT='" + repo + "'; VERSION=" + version + "; " + env
                + " eval \"$(sed -n '/^warn() {/p; /^info() {/p; /^die()  {/p; /^check_checkout_matches() {/,/^}/p;"
                + " /^is_prod_cluster() {/,/^}/p' '" + script + "')\"; check_checkout_matches; echo \" rc=$?\"");
    }

    @Test
    @DisplayName("🔴 운영 — 매니페스트가 다른 판이면 멈추고 switch 명령을 알려 준다")
    void stopsInProduction() throws Exception {
        Run r = check("", manifestChanged);
        assertThat(r.code()).as(r.out()).isEqualTo(1);
        assertThat(r.out()).contains("git switch --detach " + manifestChanged).doesNotContain(" rc=");
    }

    @Test
    @DisplayName("같은 커밋 · 문서만 다른 커밋은 지난다")
    void passesWhenManifestsAreTheSame() throws Exception {
        assertThat(check("", first).out()).contains(" rc=0");
        assertThat(check("", docsOnly).out()).contains(" rc=0").doesNotContain("ALLOW_CHECKOUT_MISMATCH");
    }

    @Test
    @DisplayName("운영이 아니거나 · 일부러 섞거나 · 되돌리기 · 설정만이면 막지 않는다")
    void doesNotBlockElsewhere() throws Exception {
        for (String env : new String[] {"ALLOW_CHECKOUT_MISMATCH=1;", "DO_ROLLBACK=1;", "CONFIG_ONLY=1;"}) {
            assertThat(check(env, manifestChanged).out()).as(env).contains(" rc=0");
        }
        cluster("https://shop.example.com");
        assertThat(check("", manifestChanged).out()).contains(" rc=0");
    }

    @Test
    @DisplayName("스모크의 카탈로그 호출은 모두 probe 쿼리로 앞단 캐시를 지나친다")
    void smokeBypassesEdgeCache() throws Exception {
        assertThat(Files.readAllLines(repoRoot().resolve("ops/06-smoke-test.sh")).stream()
                .filter(l -> l.contains("$GATEWAY/catalog-service/api/category/categories")).toList())
                .hasSize(2).allMatch(l -> l.contains("categories?probe=smoke-"));
    }
}
