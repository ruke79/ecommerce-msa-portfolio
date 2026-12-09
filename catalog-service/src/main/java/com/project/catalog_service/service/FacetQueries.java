package com.project.catalog_service.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.project.catalog_service.repository.jpa.data.CategoryRepository;
import com.project.catalog_service.repository.jpa.data.ProductDetailsRepository;
import com.project.catalog_service.repository.jpa.data.ProductRepository;
import com.project.catalog_service.repository.jpa.data.ProductSkuRepository;
import com.project.common.dto.ProductDetailsDto;

import lombok.RequiredArgsConstructor;

/**
 * 필터 메뉴(브랜드 · 색상 · 사이즈 · 상세)를 실제로 만드는 질의 — {@link SearchFilterFacets} 가 <b>요청 스레드 밖</b>(전용 실행기)에서만 부른다.
 *
 * <p>값은 DB 안의 조인 + DISTINCT 다. 상품 1,000만(가장 큰 카테고리 240만)에서는 한 번에 1분이 넘는다(2026-10-20 실습: 사이즈
 * DISTINCT 76초) — 그래서 요청이 기다리지 않게 떼어 냈고, 대신 이 질의의 시간 상한은 길다({@code catalog.facets.query-timeout-seconds},
 * 기본 600초). 상한이 없으면 멈춘 질의가 커넥션을 영영 쥔다.
 *
 * <p>[JA] フィルターメニューを実際に作る照会 — SearchFilterFacets がリクエストスレッドの外でだけ呼ぶ。1,000 万商品では 1 分を超えるので
 * リクエストから切り離し、この照会の時間上限は長くしてある(既定 600 秒)。
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, timeoutString = "${catalog.facets.query-timeout-seconds:600}")
public class FacetQueries {

    private final ProductRepository productRepository;
    private final ProductSkuRepository productSkuRepository;
    private final ProductDetailsRepository productDetailsRepository;
    private final CategoryRepository categoryRepository;

    public List<String> brands(Long categoryId) {
        return productRepository.findDistinctBrandsByCategoryId(categoryId);
    }

    /** 카테고리 없는 검색의 브랜드(전체). */
    // [JA] カテゴリなし検索のブランド(全体)。
    public List<String> allBrands() {
        return productRepository.findAllDistinctBrands();
    }

    /**
     * 카테고리 이름(소문자) → 번호. 검색은 이름을 대소문자 무시 정확 비교로 거르므로(SearchService · EsProductQuery) 같은 뜻이다.
     * 소문자가 같은 이름이 둘이면 번호가 작은 쪽. 카테고리는 수십 개라 요청 스레드에서 불러도 된다(SearchFilterFacets 가 몇 분 동안 쥔다).
     * [JA] カテゴリ名(小文字)→ 番号。検索は名前を大文字小文字を無視した完全一致で絞るので同じ意味。
     */
    @Transactional(readOnly = true, timeout = 2)
    public java.util.Map<String, Long> categoryIdsByName() {
        java.util.Map<String, Long> out = new java.util.HashMap<>();
        for (Object[] row : categoryRepository.findAllNamesAndIds()) {
            if (row[0] instanceof String name && row[1] instanceof Number id) {
                out.merge(name.trim().toLowerCase(java.util.Locale.ROOT), id.longValue(), Math::min);
            }
        }
        return java.util.Map.copyOf(out);
    }

    public List<String> colors(Long categoryId) {
        return categoryId == null ? productSkuRepository.findAllColors() : productSkuRepository.findColorsByCategoryId(categoryId);
    }

    public List<String> sizes(Long categoryId) {
        return categoryId == null ? productSkuRepository.findAllSizes() : productSkuRepository.findSizesByCategoryId(categoryId);
    }

    public List<String> colorsBySubcategory(long subcategoryId) {
        return productSkuRepository.findColorsBySubcategoryId(subcategoryId);
    }

    public List<String> sizesBySubcategory(long subcategoryId) {
        return productSkuRepository.findSizesBySubcategoryId(subcategoryId);
    }

    public List<String> brandsBySubcategory(long subcategoryId) {
        return productRepository.findDistinctBrandsBySubcategoryId(subcategoryId);
    }

    public List<ProductDetailsDto> detailsBySubcategory(long subcategoryId) {
        return toDetails(productDetailsRepository.findDistinctNameValuesBySubcategoryId(subcategoryId));
    }

    public List<ProductDetailsDto> details(Long categoryId) {
        return toDetails(categoryId == null ? productDetailsRepository.findDistinctNameValues()
                : productDetailsRepository.findDistinctNameValuesByCategoryId(categoryId));
    }

    private static List<ProductDetailsDto> toDetails(List<Object[]> rows) {
        List<ProductDetailsDto> out = new ArrayList<>(rows.size());
        for (Object[] row : rows) {
            out.add(ProductDetailsDto.builder().name((String) row[0]).value((String) row[1]).build());
        }
        return out;
    }
}
