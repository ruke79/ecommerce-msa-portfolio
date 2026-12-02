package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 운영 catalog 만 DB 풀 5(docs/106 §9 ② — 매일 시험 B 회차): {@code k8s-overlays/local/catalog-db-pool.yaml}.
 *
 * <p>풀 크기는 external 의 ConfigMap {@code DB_POOL_SIZE "3"} 에서 오고 모든 서비스가 읽는다 — 그 값을 올리면 열 서비스가 함께 는다.
 * 그래서 catalog Deployment 에만 env 로 덮는다. 풀 3 에서는 검색 격벽이 1 자리로 줄어(SearchBulkhead.limitForPool — 풀 − 2) A 회차에
 * 이름 · 필터 검색 83 · 90% 가 503 이었다. 풀 − 2 가 격벽 설정(기본 3) 이상이어야 그 자리가 그대로 산다.
 *
 * <p>[JA] 本番 catalog だけ DB プール 5。ConfigMap を上げると全サービスが増えるので catalog の Deployment に env で上書きする。
 * プール − 2 が検索バルクヘッドの設定(既定 3)以上でないと席が削られる。
 */
@DisplayName("운영 catalog 만 DB 풀 5 — 검색 격벽 자리 3 이 산다(docs/106 §9 ②)")
class CatalogDbPoolOverlayTest {

    @TempDir
    Path tmp;

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static final Path LOCAL = Path.of("k8s-overlays", "local");
    private static final String PATCH = "catalog-db-pool.yaml";

    private static int intOf(Pattern p, String text, String what) {
        Matcher m = p.matcher(text);
        assertThat(m.find()).as(what).isTrue();
        return Integer.parseInt(m.group(1));
    }

    private static int patchPool() throws Exception {
        String patch = Files.readString(root().resolve(LOCAL).resolve(PATCH));
        assertThat(patch).contains("kind: Deployment").containsPattern("(?m)^  name: catalog-service$")
                .containsPattern("(?m)^  namespace: ecommerce$").containsPattern("(?m)^\\s+- name: catalog-service$");
        return intOf(Pattern.compile("name: DB_POOL_SIZE\\s*\\n\\s*value: \"(\\d+)\""), patch, "패치의 DB_POOL_SIZE");
    }

    @Test
    @DisplayName("🔴 운영 오버레이가 그 패치를 쓰고, 파일은 커밋된다(patch-*.yaml 은 .gitignore — 운영 노드의 비밀 패치)")
    void overlayUsesTrackedPatch() throws Exception {
        String k = Files.readString(root().resolve(LOCAL).resolve("kustomization.yaml"));
        assertThat(k).containsPattern("(?m)^\\s*- path: " + Pattern.quote(PATCH) + "(\\s|$)");
        assertThat(PATCH).as(".gitignore 의 k8s-overlays/local/patch-*.yaml 에 걸리면 운영 노드에 파일이 없어 배포가 깨진다").doesNotStartWith("patch-");
    }

    @Test
    @DisplayName("🔴 catalog 풀 − 2 ≥ 검색 격벽 설정(SearchBulkhead 기본) · 다른 서비스의 공통 값(external ConfigMap)보다 크다")
    void poolKeepsSearchSeats() throws Exception {
        int pool = patchPool();
        String bulkhead = Files.readString(root().resolve(
                "catalog-service/src/main/java/com/project/catalog_service/service/SearchBulkhead.java"));
        int seats = intOf(Pattern.compile("catalog\\.search\\.bulkhead\\.max-concurrent:(\\d+)"), bulkhead, "격벽 기본 자리");
        int reserved = intOf(Pattern.compile("RESERVED_CONNECTIONS = (\\d+);"), bulkhead, "남기는 연결");
        assertThat(pool - reserved).as("풀 %d − 남김 %d 가 격벽 %d 아래면 limitForPool 이 자리를 줄인다", pool, reserved, seats)
                .isGreaterThanOrEqualTo(seats);
        String external = Files.readString(root().resolve("k8s-overlays/external/patch-external-endpoints.yaml"));
        int common = intOf(Pattern.compile("DB_POOL_SIZE: \"(\\d+)\""), external, "external 의 DB_POOL_SIZE");
        assertThat(pool).as("catalog 만 올리는 패치다").isGreaterThan(common);
    }

    /** kubectl 이 있으면 실제로 렌더링해 본다 — 운영 노드에만 있는 비밀 패치 둘은 빈 ConfigMap 으로 대신한다. [JA] kubectl があれば実際にレンダリングしてみる — 本番ノードにだけある秘密のパッチ二つは空の ConfigMap で代える。 */
    @Test
    @DisplayName("렌더링하면 DB_POOL_SIZE env 는 catalog-service 에만 있고 공통 ConfigMap 은 그대로다")
    void renderedOnlyCatalogOverrides() throws Exception {
        assumeTrue(onPath("kubectl"), "kubectl 이 없다");
        for (String dir : List.of("k8s", "k8s-overlays")) {
            copyTree(root().resolve(dir), tmp.resolve(dir));
        }
        Path local = tmp.resolve(LOCAL);
        for (String stub : List.of("patch-local-endpoints.yaml", "patch-mail.yaml")) {
            Path f = local.resolve(stub);
            if (!Files.exists(f)) {
                Files.writeString(f, "apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: ecommerce-config\n  namespace: ecommerce\n");
            }
        }
        Process p = new ProcessBuilder("kubectl", "kustomize", ".").directory(local.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        List<String> withEnv = new ArrayList<>();
        String configMapPool = null;
        for (String doc : out.split("\n---\n")) {
            Matcher name = Pattern.compile("(?m)^  name: (\\S+)$").matcher(doc);
            if (doc.contains("kind: Deployment") && name.find()) {
                Matcher env = Pattern.compile("name: DB_POOL_SIZE\\s*\\n\\s*value: \"?(\\d+)").matcher(doc);
                if (env.find()) {
                    withEnv.add(name.group(1) + "=" + env.group(1));
                }
            }
            Matcher cm = Pattern.compile("DB_POOL_SIZE: \"?(\\d+)").matcher(doc);
            if (doc.contains("kind: ConfigMap") && cm.find()) {
                configMapPool = cm.group(1);
            }
        }
        assertThat(withEnv).containsExactly("catalog-service=" + patchPool());
        assertThat(configMapPool).isEqualTo("3");
    }

    private static boolean onPath(String cmd) {
        return Stream.of(System.getenv().getOrDefault("PATH", "").split(File.pathSeparator))
                .anyMatch(d -> Files.isExecutable(Path.of(d, cmd)));
    }

    private static void copyTree(Path from, Path to) throws Exception {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path src : walk.toList()) {
                Path dst = to.resolve(from.relativize(src).toString());
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dst);
                } else {
                    Files.copy(src, dst);
                }
            }
        }
    }
}
