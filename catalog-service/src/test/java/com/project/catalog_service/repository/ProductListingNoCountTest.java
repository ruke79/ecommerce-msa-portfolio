package com.project.catalog_service.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;

import com.project.catalog_service.repository.jpa.data.ProductRepository;

/**
 * 홈 섹션 · 카테고리 상품 목록의 저장소 메서드는 {@code Page} 를 돌려주지 않는다 — 전체 개수 COUNT 를 내지 않게.
 *
 * <p>🐛 2026-11-27 실습(상품 1,000만): 캐시가 빈 홈 하나가 2.3초 — 그중 약 2초가 섹션마다의
 * {@code select count(p1_0.product_id) from product.product …} 8개(142 ~ 389ms)였다. Spring Data 는 반환형이
 * {@code Page} 면 목록 쿼리 뒤에 COUNT 를 한 번 더 낸다. 부르는 쪽({@code ProductService.getProductsByCategory} ·
 * {@code getProductsByCategoryAndSubcategory})은 개수를 쓰지 않는다 — 다음 쪽 여부는 {@code pageSize + 1} 로 안다.
 * 쉬다가 처음 온 홈이 게이트웨이 10초 상한(504)에 걸린 원인으로 본다.
 *
 * <p>[JA] ホームのセクションとカテゴリ商品一覧のリポジトリメソッドは Page を返さない — Page だと一覧ごとに全体 COUNT が追加される。
 */
@DisplayName("홈 · 카테고리 목록 저장소 — Page 금지(COUNT 없음)")
class ProductListingNoCountTest {

    static final List<String> LISTING_METHODS = List.of(
            "findAllByCategory_CategoryNameOrderByProductIdDesc",
            "findAllByCategory_CategoryNameAndProductIdLessThanOrderByProductIdDesc",
            "findAllByCategory_CategoryNameAndSubcategories_Subcategory_SubcategoryName",
            "findAllByOrderByProductIdDesc",
            "findAllByProductIdLessThanOrderByProductIdDesc");

    @Test
    @DisplayName("🔴 목록 메서드는 List 를 돌려준다 — Page 로 되돌리면 홈 섹션 · 관리자 목록마다 전체 COUNT")
    void listingMethodsReturnListNotPage() {
        for (String name : LISTING_METHODS) {
            List<Method> found = Arrays.stream(ProductRepository.class.getMethods())
                    .filter(m -> m.getName().equals(name)).toList();
            assertThat(found).as("ProductRepository.%s 가 없어졌다 — 이 시험의 목록을 고친다", name).isNotEmpty();
            for (Method m : found) {
                assertThat(Page.class.isAssignableFrom(m.getReturnType()))
                        .as("ProductRepository.%s 의 반환형 %s — Page 는 COUNT 를 한 번 더 낸다", name, m.getReturnType().getSimpleName())
                        .isFalse();
                assertThat(m.getReturnType()).isEqualTo(List.class);
            }
        }
    }
}
