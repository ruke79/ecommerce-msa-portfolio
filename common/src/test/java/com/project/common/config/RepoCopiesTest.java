package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@link RepoCopies} — 사본 판정은 저장소 안 경로로만. [JA] コピーの判定はリポジトリ内のパスだけで行う。 */
class RepoCopiesTest {

    private static final Path ROOT = Path.of("/work/repo");

    @Test
    @DisplayName("build · bin · 숨은 디렉터리 아래는 사본이다")
    void copies() {
        assertThat(RepoCopies.isCopy(ROOT, ROOT.resolve("order-service/build/generated/A.java"))).isTrue();
        assertThat(RepoCopies.isCopy(ROOT, ROOT.resolve("order-service/bin/main/application.yml"))).isTrue();
        assertThat(RepoCopies.isCopy(ROOT, ROOT.resolve(".worktrees/x/order-service/src/main/java/A.java"))).isTrue();
    }

    @Test
    @DisplayName("원본 소스는 사본이 아니다 — 이름에 build · bin 이 든 파일도")
    void sources() {
        assertThat(RepoCopies.isCopy(ROOT, ROOT.resolve("order-service/src/main/java/A.java"))).isFalse();
        assertThat(RepoCopies.isCopy(ROOT, ROOT.resolve("order-service/build.gradle"))).isFalse();
        assertThat(RepoCopies.isCopy(ROOT, ROOT.resolve("ops/tools/bin-pack.sh"))).isFalse();
        assertThat(RepoCopies.isCopy(ROOT, ROOT.resolve(".github/workflows/build.yml"))).as("워크플로는 원본").isFalse();
        assertThat(RepoCopies.isCopy(ROOT, ROOT.resolve(".sops.yaml"))).as("숨은 파일은 원본").isFalse();
    }

    @Test
    @DisplayName("저장소 자체가 숨은 디렉터리 아래여도 원본은 사본이 아니다")
    void repoInsideWorktree() {
        Path worktree = Path.of("/work/repo/.worktrees/feature");
        assertThat(RepoCopies.isCopy(worktree, worktree.resolve("order-service/src/main/java/A.java"))).isFalse();
        assertThat(RepoCopies.isCopy(worktree, worktree.resolve("order-service/bin/main/A.class"))).isTrue();
    }
}
