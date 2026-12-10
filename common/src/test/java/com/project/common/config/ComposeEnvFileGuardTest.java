package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 루트 {@code .env} 는 커밋하지 않는다(2026-12-11). docker compose 가 저절로 읽는 파일이라 비밀을 넣기 쉽고, 공개 저장소(포트폴리오)에
 * 있으면 '비밀을 커밋했나' 로 읽힌다. 예전에 추적하던 것은 이미지 이름 · 버전 18줄뿐이라 compose 파일의 기본값({@code ${VAR:-값}})으로
 * 옮겼다 — {@code .env} 없이도 compose 가 같은 이미지를 고른다.
 * [JA] ルートの .env はコミットしない。compose が自動で読むので秘密を入れやすく、公開リポジトリでは「秘密をコミットした」と読まれる。
 *      追跡していたのはイメージ名 · バージョンだけなので compose ファイルの既定値に移した。
 */
@DisplayName("루트 .env — 커밋하지 않고, compose 이미지 변수는 기본값을 가진다")
class ComposeEnvFileGuardTest {

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static final Pattern IMAGE_LINE = Pattern.compile("(?m)^\\s*image:\\s*(\\S+)\\s*$");
    private static final Pattern VAR = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(:?-[^}]*)?\\}");

    @Test
    @DisplayName("🔴 루트 compose 파일의 image: 변수는 모두 기본값(${VAR:-값}) — .env 가 없어도 이미지가 정해진다")
    void composeImageVariablesHaveDefaults() throws Exception {
        List<String> missing = new ArrayList<>();
        int images = 0;
        try (Stream<Path> files = Files.list(root())) {
            for (Path f : files.filter(p -> p.getFileName().toString().matches("docker-compose[^/]*\\.ya?ml")).sorted().toList()) {
                Matcher line = IMAGE_LINE.matcher(Files.readString(f));
                while (line.find()) {
                    Matcher v = VAR.matcher(line.group(1));
                    while (v.find()) {
                        images++;
                        if (v.group(2) == null || !v.group(2).startsWith(":-")) {
                            missing.add(f.getFileName() + ": " + line.group(1));
                        }
                    }
                }
            }
        }
        assertThat(images).as("이미지 이름 · 버전 변수 — 서비스 아홉 × 둘").isGreaterThanOrEqualTo(18);
        assertThat(missing).as("기본값 없는 image 변수 — .env 를 다시 요구한다").isEmpty();
    }

    @Test
    @DisplayName("🔴 루트 .env 는 .gitignore 에 있고 git 이 추적하지 않는다")
    void rootEnvIsIgnoredAndUntracked() throws Exception {
        assertThat(Files.readAllLines(root().resolve(".gitignore"))).as(".gitignore 의 /.env").contains("/.env");
        Process p;
        try {
            p = new ProcessBuilder("git", "ls-files", "--", ".env").directory(root().toFile()).redirectErrorStream(true).start();
        } catch (java.io.IOException e) {
            Assumptions.abort("git 이 없다 — 추적 여부는 건너뛴다");
            return;
        }
        String out = new String(p.getInputStream().readAllBytes()).trim();
        Assumptions.assumeTrue(p.waitFor() == 0, "git 저장소가 아니다 — 추적 여부는 건너뛴다");
        assertThat(out).as("git ls-files .env — 추적 중이면 git rm --cached .env").isEmpty();
    }
}
