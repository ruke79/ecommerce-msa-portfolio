package com.project.catalog_service.understanding;

import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.catalog_service.service.SearchEngineSelector;
import com.project.catalog_service.service.SearchService;
import com.project.common.dto.catalog.request.SearchParamsRequest;
import com.project.common.search.SearchTerms;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.ImmutableContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * ES 검색이 0건일 때만 검색어를 해석해 다시 찾는다(docs/103 단계 1) — 결과가 있던 검색은 한 번도 여기를 지나지 않아 늦어지지 않는다.
 *
 * <p>기능 플래그 {@value #FLAG}(on · off) 로 비율을 정한다 — 엔진 고르기와 같은 열쇠(쪽 번호를 뺀 검색 조건)라 같은 검색은 늘 같은 쪽이다.
 * 코드의 기본값은 off. 키가 없는 배포(실습 · 데모)는 플래그도 평가하지 않는다.
 *
 * <p>손님이 직접 고른 조건은 바꾸지 않는다 — 해석은 비어 있는 칸만 채운다. 다시 찾아도 0건이면 원래 답 그대로.
 * 2쪽부터는 모델을 부르지 않는다: 첫 쪽에서 해석해 둔 검색만 캐시의 해석으로 잇는다.
 *
 * <p>[JA] ES 検索が 0 件のときだけ検索語を解釈して探し直す。結果のあった検索は通らないので遅くならない。客が選んだ条件は変えず、空の欄だけ埋める。
 *      2 ページ目以降はモデルを呼ばず、1 ページ目の解釈をキャッシュから使う。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ZeroHitRescue {

    public static final String FLAG = "catalog.query-understanding";

    private final Client flags;
    private final QueryUnderstandingService understanding;
    private final SearchService searchService;

    /**
     * [JA] 探し直した結果({@code understood} が付く)、なければ {@code empty} のまま。
     *
     * @return 다시 찾은 결과({@code understood} 가 붙는다), 없으면 {@code empty} 그대로.
     */
    public SearchResultDto rescue(SearchResultDto empty, SearchParamsRequest params) {
        if (empty == null || params == null || params.isExact() || empty.getProduct() == null || !empty.getProduct().getContent().isEmpty()
                || SearchTerms.normalize(params.getSearch()) == null || !understanding.available()) {
            return empty;
        }
        try {
            if (!"on".equals(flags.getStringValue(FLAG, "off", new ImmutableContext(SearchEngineSelector.targetingKey(params))))) {
                return empty;
            }
            Optional<QueryUnderstanding> understood = understanding.understand(params.getSearch(), params.getPage() <= 1);
            if (understood.isEmpty() || understood.get().productTypes().isEmpty()) {
                return empty;
            }
            SearchResultDto found = searchService.searchViaEs(apply(params, understood.get()));
            if (found == null || found.getProduct().getContent().isEmpty()) {
                return empty;
            }
            return found.toBuilder().understood(used(params, understood.get())).build();
        } catch (RuntimeException e) {
            log.warn("0건 검색을 다시 찾지 못했다 — 원래 결과로 답한다 ({})", e.getClass().getSimpleName());
            return empty;
        }
    }

    /**
     * 해석 가운데 실제로 쓰는 것 — 손님이 고른 칸의 해석은 뺀다(화면이 쓰지 않은 조건을 보여 주지 않게). 가격은 한쪽이라도 골랐으면 쓰지
     * 않는다(섞으면 뒤집힌 범위가 된다). [JA] 解釈のうち実際に使うもの — 客が選んだ欄の解釈は除く(画面に使っていない条件を出さない)。
     */
    static QueryUnderstanding used(SearchParamsRequest p, QueryUnderstanding u) {
        boolean ownPrice = p.getLowPrice() != null || p.getHighPrice() != null;
        boolean ownColor = !blank(p.getColor()) || !blank(p.getColorFamily());
        return new QueryUnderstanding(u.productTypes(), ownColor ? null : u.colorFamilies(), blank(p.getSize()) ? u.sizes() : null,
                ownPrice ? null : u.priceMin(), ownPrice ? null : u.priceMax());
    }

    /** 손님이 고른 칸은 그대로, 빈 칸만 해석으로. [JA] 客が選んだ欄はそのまま、空の欄だけ解釈で。 */
    static SearchParamsRequest apply(SearchParamsRequest p, QueryUnderstanding understood) {
        QueryUnderstanding u = used(p, understood);
        return p.understoodAs(u.productTypes(),
                u.colorFamilies().isEmpty() ? p.getColorFamily() : join(u.colorFamilies()),
                u.sizes().isEmpty() ? p.getSize() : join(u.sizes()),
                u.priceMin() == null ? p.getLowPrice() : u.priceMin(),
                u.priceMax() == null ? p.getHighPrice() : u.priceMax());
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    private static String join(List<String> values) {
        return values.isEmpty() ? null : String.join("|", values);
    }
}
