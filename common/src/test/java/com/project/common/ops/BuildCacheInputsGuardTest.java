package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Gradle 빌드 캐시(2026-11-25 — CI 시간 줄이기)를 켜도 시험이 캐시 결과로 조용히 '통과' 하지 않는다.
 *
 * <p>캐시는 태스크 입력이 같으면 시험을 돌리지 않는다. 시험이 {@code Files.readString} 으로 읽는 매니페스트 · 스크립트 · 화면 소스는
 * Gradle 이 모르는 입력이라, 선언하지 않으면 그 파일만 바뀐 커밋에서 시험이 지난 결과로 끝난다 — 가드가 꺼진 줄도 모른다. 그래서
 * <ul>
 *   <li>common(가드 — 저장소 전체를 훑는다) · e2e-tests(발행된 이미지)는 캐시하지 않는다</li>
 *   <li>나머지 모듈의 시험 소스에 적힌 저장소 경로(다른 모듈 · 최상위 디렉터리)는 모두 {@code repoPathsReadByTests} 안이다 — 새
 *       경로를 읽는 시험이 생기면 여기서 드러난다</li>
 * </ul>
 *
 * <p>[JA] ビルドキャッシュを有効にしてもテストがキャッシュ結果で黙って「通過」しない — テストが読むリポジトリのパスは全て入力として宣言されている。
 */
@DisplayName("빌드 캐시 — 시험이 읽는 저장소 파일은 입력으로 선언돼 있다")
class BuildCacheInputsGuardTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String buildGradle() throws IOException {
        return Files.readString(repoRoot().resolve("build.gradle"), StandardCharsets.UTF_8);
    }

    /** build.gradle 의 {@code def repoPathsReadByTests = [...]}. [JA] build.gradle の {@code def repoPathsReadByTests = [...]}。 */
    private static List<String> declared() throws IOException {
        // 줄 주석을 먼저 지운다 — 목록 안 주석의 '[JA]' 의 닫는 대괄호에서 목록이 끊겨 그 뒤 경로(docs/api …)가 빠졌었다(2026-12-22)
        // [JA] 行コメントを先に消す — リスト内コメントの「[JA]」の閉じ括弧でリストが切れ、その後ろのパスが抜けていた
        Matcher m = Pattern.compile("def repoPathsReadByTests = \\[([^\\]]*)\\]").matcher(buildGradle().replaceAll("//[^\n]*", ""));
        assertThat(m.find()).as("build.gradle 의 repoPathsReadByTests").isTrue();
        List<String> paths = new ArrayList<>();
        Matcher q = Pattern.compile("'([^']+)'").matcher(m.group(1));
        while (q.find()) {
            paths.add(q.group(1));
        }
        return paths;
    }

    @Test
    @DisplayName("gradle.properties — 병렬 · 빌드 캐시가 켜져 있다")
    void parallelAndCachingOn() throws IOException {
        Properties p = new Properties();
        try (var in = Files.newInputStream(repoRoot().resolve("gradle.properties"))) {
            p.load(in);
        }
        assertThat(p.getProperty("org.gradle.parallel")).isEqualTo("true");
        assertThat(p.getProperty("org.gradle.caching")).isEqualTo("true");
    }

    @Test
    @DisplayName("🔴 common · e2e-tests 의 시험은 캐시하지 않는다 · 나머지는 그 경로 목록과 자기 src/main 을 입력으로")
    void guardModulesAreNotCached() throws IOException {
        String gradle = buildGradle();
        // 🐛 첫 판은 이 블록을 subprojects { } 안에서 subprojects { } 로 또 감싸 아무 모듈에도 걸리지 않았다(k8s 를 바꿔도 FROM-CACHE) —
        //    지금 모듈에 바로 거는 모양이어야 한다. [JA] 初版は入れ子の subprojects で、どのモジュールにも効いていなかった。
        assertThat(gradle).contains("def sub = project\ntasks.withType(Test).configureEach { t ->")
                .doesNotContain("subprojects { sub ->")
                .contains("if (sub.name in ['common', 'e2e-tests']) {")
                .contains("t.outputs.cacheIf(")
                .contains(".withPropertyName('repoFilesReadByTests')")
                .contains("sub.fileTree('src/main')");
    }

    @Test
    @DisplayName("🔴 시험 소스에 적힌 저장소 경로(다른 모듈 · 최상위 디렉터리)는 모두 repoPathsReadByTests 안이다")
    void everyRepoPathReadByTestsIsDeclared() throws IOException {
        Path root = repoRoot();
        Set<String> tops = new TreeSet<>();
        try (Stream<Path> s = Files.list(root)) {
            s.filter(Files::isDirectory).map(p -> p.getFileName().toString())
                    .filter(n -> !n.startsWith(".") && !n.equals("build") && !n.equals("gradle")).forEach(tops::add);
        }
        tops.add(".github");
        Pattern literal = Pattern.compile("\"(?:\\.\\./)?((?:" + String.join("|", tops.stream().map(Pattern::quote).toList())
                + ")/[^\"\\s]*)\"");
        List<String> declared = declared();

        Set<String> missing = new TreeSet<>();
        int seen = 0;
        for (String module : tops) {
            Path test = root.resolve(module).resolve("src/test");
            if (module.equals("common") || module.equals("e2e-tests") || !Files.isDirectory(test)) {
                continue;   // 캐시하지 않는 모듈 [JA] キャッシュしないモジュール
            }
            try (Stream<Path> files = Files.walk(test)) {
                for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    Matcher m = literal.matcher(Files.readString(f, StandardCharsets.UTF_8));
                    while (m.find()) {
                        String path = m.group(1);
                        seen++;
                        boolean own = path.startsWith(module + "/src/main/");   // 자기 src/main 은 따로 입력이다 [JA] 自分の src/main は別の入力
                        boolean covered = declared.stream().anyMatch(d -> path.equals(d) || path.startsWith(d + "/"));
                        if (!own && !covered) {
                            missing.add(root.relativize(f) + " → " + path);
                        }
                    }
                }
            }
        }
        assertThat(seen).as("시험 소스의 저장소 경로를 하나도 못 찾았다 — 정규식이 깨졌다").isPositive();
        assertThat(missing).as("build.gradle 의 repoPathsReadByTests 에 없는 경로 — 그 파일만 바뀌면 시험이 캐시 결과로 끝난다").isEmpty();
    }
}
