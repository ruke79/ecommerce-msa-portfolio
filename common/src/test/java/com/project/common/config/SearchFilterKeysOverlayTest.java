package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 필터 키 검색 스위치(CATALOG_SEARCH_FILTER_KEYS — catalog V31 · V32)는 <b>채운 환경에서만</b> 켠다: 운영(k8s-overlays/local)은 2026-12-05
 * 채우기 끝(빈 칸 0)이라 true, 베이스(k8s/10 — 실습 · 데모)는 false(실습은 1,000만 중 250만만 채움 — 켜면 빈 칸 상품이 색상 · 사이즈
 * 검색에서 빠진다). 베이스를 true 로 바꾸거나 운영 패치를 빼면 실패한다.
 * [JA] フィルターキー検索のスイッチは埋めた環境だけで有効にする — 本番 true、ベース(実習)false。
 */
@DisplayName("필터 키 검색 스위치 — 운영만 켬, 베이스(실습 · 데모)는 끔")
class SearchFilterKeysOverlayTest {

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @Test
    @DisplayName("🔴 운영 오버레이는 커밋된 패치로 true, 베이스 k8s/10 은 false")
    void onlyProductionTurnsKeysOn() throws Exception {
        Path local = root().resolve("k8s-overlays/local");
        String k = Files.readString(local.resolve("kustomization.yaml"));
        assertThat(k).containsPattern("(?m)^\\s*- path: search-filter-keys\\.yaml(\\s|$)");
        String patch = Files.readString(local.resolve("search-filter-keys.yaml"));
        assertThat(patch).contains("kind: ConfigMap").containsPattern("(?m)^  name: ecommerce-config$")
                .containsPattern("(?m)^  CATALOG_SEARCH_FILTER_KEYS: \"true\"$");
        assertThat("search-filter-keys.yaml").as("patch-*.yaml 은 .gitignore — 운영 노드에 파일이 없어진다").doesNotStartWith("patch-");

        String base = Files.readString(root().resolve("k8s/10-configmap.yaml"));
        assertThat(base).as("베이스는 실습 · 데모 — 채우지 않은 곳에서 켜면 빈 칸 상품이 빠진다")
                .containsPattern("(?m)^  CATALOG_SEARCH_FILTER_KEYS: \"false\"$");
        for (String overlay : new String[] { "demo", "oci", "external" }) {
            Path dir = root().resolve("k8s-overlays").resolve(overlay);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (var files = Files.list(dir)) {
                files.filter(f -> f.toString().endsWith(".yaml")).forEach(f -> {
                    try {
                        assertThat(Files.readString(f)).as(f + " — 실습 · 데모 · 다른 운영 판은 채운 뒤에만")
                                .doesNotContainPattern(Pattern.compile("CATALOG_SEARCH_FILTER_KEYS: \"true\""));
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
        }
    }

    @Test
    @DisplayName("🔴 이름 2글자 조각 스위치 — 운영 파일은 true · kustomization 에 (주석이든 아니든) 그 줄, 베이스 k8s/10 · 다른 오버레이는 켜지 않는다")
    void nameNgramsOnlyInProduction() throws Exception {
        // 2026-12-09 운영 채우기 끝(빈 칸 0) — 실습 · 데모는 채우지 않았다(켜면 빈 칸 상품이 이름 검색에서 빠진다)
        // [JA] 2026-12-09 本番の埋め込み完了(空き 0) — 実習 · デモは埋めていない(有効にすると空きの商品が名前検索から漏れる)
        Path local = root().resolve("k8s-overlays/local");
        String patch = Files.readString(local.resolve("search-name-ngrams.yaml"));
        assertThat(patch).contains("kind: ConfigMap").containsPattern("(?m)^  name: ecommerce-config$")
                .containsPattern("(?m)^  CATALOG_SEARCH_NAME_NGRAMS: \"true\"$");
        assertThat(Files.readString(local.resolve("kustomization.yaml"))).as("켜는 날 주석만 풀면 되게")
                .containsPattern("(?m)^\\s*(# )?- path: search-name-ngrams\\.yaml(\\s|$)");
        assertThat(Files.readString(root().resolve("k8s/10-configmap.yaml")))
                .containsPattern("(?m)^  CATALOG_SEARCH_NAME_NGRAMS: \"false\"$");
        for (String overlay : new String[] { "demo", "oci", "external" }) {
            Path dir = root().resolve("k8s-overlays").resolve(overlay);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (var files = Files.list(dir)) {
                for (Path f : files.filter(x -> x.toString().endsWith(".yaml")).toList()) {
                    assertThat(Files.readString(f)).as(f + " — 채우지 않은 곳").doesNotContain("CATALOG_SEARCH_NAME_NGRAMS: \"true\"");
                }
            }
        }
    }

    @Test
    @DisplayName("🔴 가격 범위 스위치(catalog V34) — 베이스 k8s/10 은 false, 어느 오버레이도 아직 켜지 않는다(운영 채우기 · pricerange-check 전)")
    void priceRangeOffUntilFilled() throws Exception {
        // 켜는 파일은 운영에 V34 가 배포되고 ops/69 pricerange 가 pricerange-check 를 통과한 뒤에 만든다(2글자 조각과 같은 순서) — 먼저 켜면
        // 빈 칸(NULL) 상품이 가격 필터에서 조용히 빠진다. 그 파일을 만들 때 이 시험도 nameNgramsOnlyInProduction 모양으로 바꾼다.
        // [JA] 有効にするファイルは本番に V34 を配備し ops/69 pricerange が pricerange-check を通った後に作る — 先に有効にすると空欄の商品が価格フィルターから漏れる。
        assertThat(Files.readString(root().resolve("k8s/10-configmap.yaml")))
                .containsPattern("(?m)^  CATALOG_SEARCH_PRICE_RANGE: \"false\"$");
        try (var files = Files.walk(root().resolve("k8s-overlays"))) {
            for (Path f : files.filter(x -> x.toString().endsWith(".yaml")).toList()) {
                assertThat(Files.readString(f)).as(f + " — 채우기 전").doesNotContain("CATALOG_SEARCH_PRICE_RANGE: \"true\"");
            }
        }
    }
}
