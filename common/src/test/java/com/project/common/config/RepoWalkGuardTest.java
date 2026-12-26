package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 저장소 루트부터 훑는 가드는 사본을 뺀다 — Gradle {@code build/} · Eclipse {@code bin/} · 숨은 디렉터리(작업 트리 사본).
 *
 * <p>왜: 2026-11-20 개발 PC 에서 가드 여섯이 한꺼번에 실패했는데 실제 결함은 0 이었다 — 작업 트리 사본과 {@code bin/main} 의 옛 사본을
 * 읽은 것. CI 에는 그 디렉터리가 없어 초록이라 개발 PC 에서만 터지고, 새 가드를 쓸 때마다 같은 실수가 돌아온다.
 * 이 시험은 그 실수를 쓰는 순간 잡는다. 하위 디렉터리({@code repoRoot().resolve("k8s")} · 모듈의 {@code src/main/java})부터
 * 훑는 것은 사본을 만날 수 없어 보지 않는다.
 *
 * <p>[JA] リポジトリのルートから走査するガードはコピー(build · bin · 隠しディレクトリ)を除く — 2026-11-20 に開発 PC だけで六つのガードが
 * 一斉に失敗した(欠陥は 0)。新しいガードを書くたびに同じ誤りが戻るので、書いた時点で捕まえる。
 */
class RepoWalkGuardTest {

    private static final Pattern WALK = Pattern.compile("Files\\.walk\\(\\s*(repoRoot\\(\\)|root\\(\\)|root)\\s*(?:,\\s*\\d+\\s*)?\\)");
    /** 걷기 문장에서 거르개가 붙는 범위 — 가장 긴 것이 여덟 줄이다. [JA] 走査の文でフィルタが付く範囲 */
    private static final int WINDOW = 10;

    @Test
    @DisplayName("저장소 루트부터 걷는 Files.walk 는 build · bin · 숨은 디렉터리의 사본을 거른다")
    void rootWalksSkipCopies() throws IOException {
        Path tests = repoRoot().resolve("common/src/test/java");
        List<String> offenders = new ArrayList<>();
        int rootWalks = 0;
        try (Stream<Path> files = Files.walk(tests)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                if (file.getFileName().toString().equals("RepoWalkGuardTest.java")) {
                    continue;
                }
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (line.strip().startsWith("//") || line.strip().startsWith("*")) {
                        continue;
                    }
                    Matcher m = WALK.matcher(line);
                    if (!m.find()) {
                        continue;
                    }
                    if (m.group(1).equals("root") && !rootIsRepoRoot(lines, i)) {
                        continue; // 하위 디렉터리를 가리키는 지역 변수 [JA] 下位ディレクトリを指すローカル変数
                    }
                    rootWalks++;
                    String window = String.join("\n", lines.subList(i, Math.min(lines.size(), i + WINDOW)));
                    if (!skipsCopies(window)) {
                        offenders.add(tests.relativize(file) + ":" + (i + 1));
                    }
                }
            }
        }
        assertThat(rootWalks).as("저장소 루트부터 걷는 가드를 하나도 찾지 못했다 — 이 시험의 패턴이 낡았다").isGreaterThan(10);
        assertThat(offenders)
                .as("저장소 루트부터 걷는데 사본을 거르지 않는다 — .filter(p -> !RepoCopies.isCopy(repoRoot(), p)) 를 붙인다")
                .isEmpty();
    }

    @Test
    @DisplayName("거르개 판정 — 손으로 쓴 build · bin 거르개는 통과가 아니다")
    void handWrittenFilterIsNotEnough() {
        assertThat(skipsCopies("Files.walk(repoRoot())\n.filter(p -> !p.toString().contains(\"/build/\"))")).isFalse();
        assertThat(skipsCopies("Files.walk(repoRoot())\n.filter(p -> !p.toString().contains(\"/build/\") && !p.toString().contains(\"/bin/\"))"))
                .as("숨은 디렉터리(작업 트리 사본)를 빠뜨린다").isFalse();
        assertThat(skipsCopies("Files.walk(repoRoot())\n.filter(p -> p.toString().endsWith(\".java\"))")).isFalse();
        assertThat(skipsCopies("Files.walk(repoRoot())\n.filter(p -> !RepoCopies.isCopy(repoRoot(), p))")).isTrue();
        assertThat(skipsCopies("Files.walk(root)\n.filter(p -> notCopy(root.relativize(p)))")).isTrue();
    }

    /** 가장 가까운 앞의 {@code root = …} 대입이 하위 디렉터리({@code .resolve(})가 아니면 저장소 루트다. [JA] 直前の代入が下位ディレクトリでなければルート */
    private static boolean rootIsRepoRoot(List<String> lines, int walkLine) {
        Pattern assign = Pattern.compile("\\broot\\s*=[^=]");
        for (int i = walkLine; i >= 0 && i > walkLine - 60; i--) {
            if (assign.matcher(lines.get(i)).find()) {
                return !lines.get(i).contains(".resolve(");
            }
        }
        return false;
    }

    private static boolean skipsCopies(String window) {
        return window.contains("RepoCopies.isCopy(") || window.contains("notCopy(");
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }
}
