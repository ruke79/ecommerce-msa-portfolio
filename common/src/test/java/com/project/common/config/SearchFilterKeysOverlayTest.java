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
    @DisplayName("🔴 가격 범위 스위치(catalog V34) — 운영 파일은 true · kustomization 에 (주석이든 아니든) 그 줄, 베이스 k8s/10 · 다른 오버레이는 켜지 않는다")
    void priceRangeOnlyInProduction() throws Exception {
        // 2026-12-11 운영 채우기 끝(pricerange-check 빈 칸 0 · 셈과 다름 0) — 실습 · 데모는 채우지 않았다(켜면 빈 칸(NULL) 상품이 가격 필터에서
        // 조용히 빠진다). 켜는 날(v2c 의 창)은 kustomization 의 주석만 푼다.
        // [JA] 2026-12-11 本番の埋めが終わった(空欄 0 · 計算と違う 0)— 実習 · デモは埋めていない(有効にすると空欄の商品が価格フィルターから静かに落ちる)。
        //      有効にする日(v2c の時間帯)は kustomization のコメントを外すだけ。
        Path local = root().resolve("k8s-overlays/local");
        String patch = Files.readString(local.resolve("search-price-range.yaml"));
        assertThat(patch).contains("kind: ConfigMap").containsPattern("(?m)^  name: ecommerce-config$")
                .containsPattern("(?m)^  CATALOG_SEARCH_PRICE_RANGE: \"true\"$");
        assertThat(Files.readString(local.resolve("kustomization.yaml"))).as("켜는 날 주석만 풀면 되게")
                .containsPattern("(?m)^\\s*(# )?- path: search-price-range\\.yaml(\\s|$)");
        assertThat(Files.readString(root().resolve("k8s/10-configmap.yaml")))
                .containsPattern("(?m)^  CATALOG_SEARCH_PRICE_RANGE: \"false\"$");
        try (var files = Files.walk(root().resolve("k8s-overlays"))) {
            for (Path f : files.filter(x -> x.toString().endsWith(".yaml") && !x.equals(local.resolve("search-price-range.yaml"))).toList()) {
                assertThat(Files.readString(f)).as(f + " — 채우지 않은 곳").doesNotContain("CATALOG_SEARCH_PRICE_RANGE: \"true\"");
            }
        }
    }

    @Test
    @DisplayName("🔴 검색 엔진 스위치 — 운영 오버레이만 es, 베이스 k8s/10 은 postgres(ES 가 없는 배포의 기본)")
    void searchEngineOnlyWhereElasticsearchExists() throws Exception {
        Path local = root().resolve("k8s-overlays/local");
        assertThat(Files.readString(local.resolve("search-engine.yaml"))).contains("kind: ConfigMap")
                .containsPattern("(?m)^  name: ecommerce-config$").containsPattern("(?m)^  SEARCH_ENGINE: \"es\"$");
        assertThat(Files.readString(local.resolve("kustomization.yaml")))
                .containsPattern("(?m)^\\s*- path: search-engine\\.yaml(\\s|$)");
        assertThat(Files.readString(root().resolve("k8s/10-configmap.yaml")))
                .containsPattern("(?m)^  SEARCH_ENGINE: \"postgres\"$");
    }
}
