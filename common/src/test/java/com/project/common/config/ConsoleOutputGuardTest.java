package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 🔒 본 코드는 표준 출력 · 표준 오류에 직접 쓰지 않는다(보안 감사 D11).
 *
 * <p>민감정보 마스킹({@code %mask})은 logback 의 출력에만 걸린다. {@code printStackTrace()} · {@code System.out} 은 그것을 지나지 않고
 * 컨테이너 로그로 나가 그대로 Loki 에 쌓인다 — 추적 id 도 없다.
 *
 * <p>[JA] 本コードは標準出力 · 標準エラーに直接書かない。マスキングは logback の出力にだけ掛かるので、printStackTrace や System.out は
 * それを通らずにコンテナログへ出て、そのまま Loki に溜まる。
 */
@DisplayName("표준 출력에 직접 쓰지 않는다")
class ConsoleOutputGuardTest {

    private static final Pattern RAW = Pattern.compile("\\.printStackTrace\\(\\s*\\)|\\bSystem\\s*\\.\\s*(?:out|err)\\b");

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /** 주석을 뺀 코드에 있는가 — 설명에 적는 것은 막지 않는다. [JA] コメントを除いたコードにあるか — 説明に書くのは妨げない。 */
    private static boolean writesToConsole(String source) {
        return RAW.matcher(source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)^\\s*//.*$", "")).find();
    }

    @Test
    @DisplayName("🔴 printStackTrace() · System.out · System.err 가 본 코드에 없다")
    void nothingBypassesTheLogMask() throws IOException {
        assertThat(writesToConsole("catch (IOException e) { e.printStackTrace(); }")).isTrue();
        assertThat(writesToConsole("System.out.println(x);")).isTrue();
        assertThat(writesToConsole("System.err.println(x);")).isTrue();
        assertThat(writesToConsole("// System.out 은 쓰지 않는다\nlog.info(x);")).isFalse();
        assertThat(writesToConsole("e.printStackTrace(writer);")).as("글로 받아 로그에 넣는 것은 된다").isFalse();

        List<String> found = new ArrayList<>();
        int files = 0;
        try (Stream<Path> walk = Files.walk(repoRoot())) {
            for (Path f : walk.filter(p -> !RepoCopies.isCopy(repoRoot(), p))
                    .filter(p -> p.toString().replace('\\', '/').matches(".*/src/main/java/.*\\.java")).sorted().toList()) {
                files++;
                if (writesToConsole(Files.readString(f))) {
                    found.add(repoRoot().relativize(f).toString());
                }
            }
        }
        assertThat(files).as("본 코드를 읽었다").isGreaterThan(300);
        assertThat(found).as("로그 마스킹을 지나지 않는 출력 — log.* 로").isEmpty();
    }
}
