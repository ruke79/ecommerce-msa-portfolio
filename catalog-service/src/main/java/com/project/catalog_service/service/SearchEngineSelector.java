package com.project.catalog_service.service;

import java.util.Locale;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.project.common.dto.catalog.request.SearchParamsRequest;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.ImmutableContext;

/**
 * 이 검색을 어느 엔진으로 할지 — 기능 플래그 {@value #FLAG}(docs/74 · docs/112 §7).
 *
 * <ul>
 *   <li>{@code search.engine=es} — <b>ES 가 이 배포에 있는가</b>(빈 · 색인 · 릴레이). 기동 설정 그대로</li>
 *   <li>플래그 {@value #FLAG} — <b>있다면 이 검색에 쓰는가</b>. 실행 중에 비율로 바꾼다(ConfigMap {@code feature-flags} — 재시작 없음)</li>
 * </ul>
 * ES 로 고른 검색도 ES 가 맡지 못하면(색인 없음 · 시간 초과 · 서킷 열림 · 깊은 쪽) 그 요청만 PostgreSQL 로 간다(SearchService.searchViaEs) —
 * 그래서 <b>언제든 비율을 올리고 내릴 수 있다</b>: 0% 면 지금과 같고, 색인이 아직 없어도 100% 는 PostgreSQL 결과다.
 *
 * <p><b>무엇을 기준으로 나누는가 — 검색 조건.</b> 검색은 로그인 없이 쓰는 경로라 게이트웨이가 {@code User-Id} 를 넣지 않는다. 요청마다
 * 무작위로 나누면 <b>같은 검색의 1쪽은 ES, 2쪽은 PostgreSQL</b> 로 갈려 무한 스크롤이 어긋난다(정렬이 다르다 — 검색어가 있으면 ES 는 관련도).
 * 쪽 번호를 뺀 조건(검색어 · 카테고리 · 필터)으로 나누면 같은 검색은 언제나 같은 엔진이다. 대가: "사용자의 10%" 가 아니라 "검색 조건의 10%" —
 * 실제 비율은 응답 머리 {@code X-Search-Engine} · 지표 {@code feature_flag.evaluations} 로 본다.
 *
 * <p>코드의 기본값(플래그 파일이 없거나 틀렸을 때)은 <b>플래그 이전의 동작</b>이다: ES 가 있으면 ES(docs/74 의 원칙 — 실습 {@code ops/53 search es}
 * 가 플래그 파일을 비워 100% 로 쓴다). 운영 · 데모는 늘 플래그 파일이 있고 베이스 비율은 0%(k8s/15) — ES 를 띄웠다는 것만으로 넘어가지 않는다.
 *
 * <p><b>조건 없는 목록은 PostgreSQL 로</b>({@code catalog.search.es.plain-listing-to-postgres}, 기본 true — 2026-12-26 실습 1,000만):
 * 검색어도 필터도 없는 목록(카테고리 · 서브카테고리만, 또는 전체)은 플래그를 평가하지 않고 PostgreSQL 이다. 이 목록은 PostgreSQL 이 인덱스 앞쪽
 * 몇 줄로 답하고 결과 캐시(60분)가 받는다 — ES 경로는 캐시하지 않아 같은 목록을 요청마다 다시 계산한다(browse 천장 916 → 92 요청/초,
 * ES 파드 CPU 4코어). ES 는 검색어 · 필터가 있는 검색(PostgreSQL 이 5초 상한에 걸리던 쪽)에만 쓴다.
 * [JA] 条件のない一覧(カテゴリーだけ、または全体)はフラグを評価せず PostgreSQL へ — PostgreSQL は索引の先頭数行で答え、結果キャッシュが受ける。
 * ES 経路はキャッシュしないので同じ一覧を毎回計算する。ES は検索語 · フィルターのある検索だけに使う。
 *
 * <p>[JA] この検索をどのエンジンで行うか — 機能フラグ。ES を選んだ検索も ES が担えなければその要求だけ PostgreSQL へ行くので、いつでも比率を
 *      上げ下げできる。分ける基準はページ番号を除いた検索条件 — 同じ検索は常に同じエンジン。コードの既定はフラグ導入前の動作(ES があれば ES)。
 */
@Component
public class SearchEngineSelector {

    public static final String FLAG = "catalog.search-engine";

    private final Client flags;
    private final boolean esDeployed;
    private final boolean plainListingToPostgres;

    @Autowired
    public SearchEngineSelector(Client flags, ObjectProvider<com.project.catalog_service.search.EsCatalogSearch> es,
            @Value("${catalog.search.es.plain-listing-to-postgres:true}") boolean plainListingToPostgres) {
        this(flags, es.getIfAvailable() != null, plainListingToPostgres);
    }

    SearchEngineSelector(Client flags, boolean esDeployed) {
        this(flags, esDeployed, true);
    }

    SearchEngineSelector(Client flags, boolean esDeployed, boolean plainListingToPostgres) {
        this.flags = flags;
        this.esDeployed = esDeployed;
        this.plainListingToPostgres = plainListingToPostgres;
    }

    public SearchEngine select(SearchParamsRequest params) {
        if (!esDeployed || params == null) {
            // ES 가 없는 배포(OCI). 플래그가 뭐라 하든 갈 곳이 없다 — 평가해서 "es" 로 기록되면 추적이 거짓말을 한다.
            // [JA] ES のない配備(OCI)。フラグが何と言おうと行き先がない — 評価して "es" と記録されるとトレースが嘘をつく。
            return SearchEngine.POSTGRES;
        }
        if (plainListingToPostgres && isPlainListing(params)) {
            // 플래그를 평가하지 않는다 — "es" 로 기록되면 비율 지표가 거짓말을 한다. [JA] フラグは評価しない。
            return SearchEngine.POSTGRES;
        }
        String variant = flags.getStringValue(FLAG, "es", new ImmutableContext(targetingKey(params)));
        return "es".equals(variant) ? SearchEngine.ES : SearchEngine.POSTGRES;
    }

    /**
     * 검색어도 필터도 없는 목록인가 — 카테고리 · 서브카테고리만(또는 아무것도 없음). 쪽 번호 · 쪽 크기 · 메뉴 여부는 보지 않는다.
     * [JA] 検索語もフィルターもない一覧か — カテゴリー · サブカテゴリーだけ(または何もなし)。
     */
    static boolean isPlainListing(SearchParamsRequest p) {
        return normalize(p.getSearch()) == null
                && blank(p.getBrand()) && blank(p.getColor()) && blank(p.getColorFamily()) && blank(p.getSize()) && blank(p.getStyle())
                && blank(p.getMaterial()) && blank(p.getGender())
                && p.getLowPrice() == null && p.getHighPrice() == null && p.getShipping() == null && p.getRating() == 0.0f;
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    /**
     * 나누는 열쇠 — 쪽 번호 · 쪽 크기 · 메뉴 여부를 뺀 검색 조건. 검색어는 대소문자 · 공백을 맞춘다("Nike" 와 " nike " 는 같은 검색).
     * [JA] 分ける鍵 — ページ番号 · サイズ · メニュー有無を除いた検索条件。
     */
    public static String targetingKey(SearchParamsRequest p) {
        StringBuilder k = new StringBuilder();
        String term = normalize(p.getSearch());
        k.append("q=").append(term == null ? "" : term);
        append(k, "c", p.getCategory());
        append(k, "sc", p.getSubCategory());
        append(k, "b", p.getBrand());
        append(k, "co", p.getColor());
        append(k, "cf", p.getColorFamily());
        append(k, "sz", p.getSize());
        append(k, "st", p.getStyle());
        append(k, "m", p.getMaterial());
        append(k, "g", p.getGender());
        append(k, "lp", p.getLowPrice());
        append(k, "hp", p.getHighPrice());
        append(k, "r", p.getRating() == 0.0f ? null : p.getRating());
        append(k, "sh", p.getShipping());
        return k.toString();
    }

    private static void append(StringBuilder k, String name, Object value) {
        if (value != null && !(value instanceof String s && s.isBlank())) {
            k.append('&').append(name).append('=').append(String.valueOf(value).trim().toLowerCase(Locale.ROOT));
        }
    }

    /** 대소문자 · 앞뒤 공백 · 연속 공백만 맞춘다. "Nike" 와 " nike " 는 같은 검색이다. */
    // [JA] 大文字小文字・前後の空白・連続空白だけを揃える。"Nike" と " nike " は同じ検索である。
    static String normalize(String search) {
        if (search == null) {
            return null;
        }
        String t = search.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        return t.isEmpty() ? null : t;
    }
}
