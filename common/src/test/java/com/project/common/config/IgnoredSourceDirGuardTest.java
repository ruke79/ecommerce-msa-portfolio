package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 소스 트리(모듈의 {@code src/} 아래)에 {@code build} · {@code bin} 이라는 디렉터리를 두지 않는다 — {@code .gitignore} 가 그 이름을
 * 어디서나 지워(Gradle · Eclipse 출력) <b>커밋에서 조용히 빠진다</b>.
 *
 * <p>🐛 2026-11-29: autocomplete-service 의 패키지 {@code …autocomplete_service.build}(사전 빌더)가 커밋에 없었다 — 이 PC 에서는
 * 컴파일 · 시험이 모두 초록이었고, 실습 빌드 VM 의 깨끗한 체크아웃에서 {@code package … does not exist} 로 처음 드러났다.
 * 패키지를 {@code dictionary} 로 바꿨다.
 *
 * <p>[JA] ソースツリーに build · bin という名前のディレクトリを置かない — .gitignore がその名前をどこでも消し、コミットから黙って落ちる。
 */
@DisplayName("소스 트리에 build · bin 디렉터리 없음 — .gitignore 가 커밋에서 지운다")
class IgnoredSourceDirGuardTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @Test
    @DisplayName("🔴 */src/** 아래에 build · bin 이름의 디렉터리가 없다")
    void noIgnoredDirectoryNamesUnderSrc() throws IOException {
        Path root = repoRoot();
        List<String> offenders;
        try (Stream<Path> modules = Files.list(root)) {
            offenders = modules.filter(Files::isDirectory)
                    .filter(m -> !m.getFileName().toString().startsWith(".") && !m.getFileName().toString().equals("frontend"))
                    .map(m -> m.resolve("src"))
                    .filter(Files::isDirectory)
                    .flatMap(src -> {
                        try {
                            return Files.walk(src).filter(Files::isDirectory)
                                    .filter(d -> List.of("build", "bin").contains(d.getFileName().toString()));
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    })
                    .map(d -> root.relativize(d).toString())
                    .toList();
        }
        assertThat(offenders).as("이 디렉터리 안의 파일은 커밋되지 않는다 — 이름을 바꾼다").isEmpty();
    }
}
