package com.project.catalog_service.repository.jpa.data;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import com.project.catalog_service.model.ProductDetails;

@Repository
public interface ProductDetailsRepository extends JpaRepository<ProductDetails, Long> {

    /**
     * 필터 메뉴에 쓰는 상세 이름 — 화면은 Style · Material 만 읽고(browse.jsx filterArray) 검색 파라미터는 style · material · gender 셋.
     * 🐛 2026-12-03: 예전 메뉴 질의는 (이름, 값) 쌍을 모두 돌려줬다 — 스펙을 ESCI 글머리(Feature N · 자유 문장)로 채우면(ops/69 details,
     * 표본 × 약 10줄) 카테고리마다 메뉴가 수십만 쌍이 되어 계산 · 캐시 · 응답이 부풀었다. 메뉴는 이 셋만.
     * [JA] フィルターメニューに使う詳細名だけ — 画面は Style · Material だけを読む。スペックを ESCI の箇条書きで埋めるとメニューが数十万組に膨らんだ。
     */
    String MENU_NAMES = "('Style', 'Material', 'Gender')";


    /**
     * 필터 메뉴의 상세(스타일 · 소재 …) — 한 카테고리의 (이름, 값) 쌍, 중복 없이. 행은 {@code [name, value]}.
     *
     * <p>🐛 2026-10-19 데이터 규모 측정(docs/83 §5): 예전에는 카테고리의 상품 id 를 전부 읽어
     * {@code findDistinctAllByProductProductIdIn(ids)} 로 상세 <b>엔티티</b>를 상품마다 읽었다 — 화면은 이름 · 값만 쓰고
     * 중복을 지운다(browse.jsx {@code removeDublicates}). 상품이 65,535 개를 넘는 카테고리에서는 바인드 변수 한도로 실패했다.
     * [JA] フィルターメニューの詳細(スタイル · 素材 …)— 一つのカテゴリの (名前, 値) の組を重複なしに。行は {@code [name, value]}。
     * 🐛 2026-10-19 データ規模計測(docs/83 §5): 以前はカテゴリの商品 id を全部読み、{@code findDistinctAllByProductProductIdIn(ids)} で
     * 詳細<b>エンティティ</b>を商品ごとに読んでいた — 画面は名前 · 値だけを使い、重複を消す(browse.jsx {@code removeDublicates})。
     * 商品が 65,535 個を超えるカテゴリではバインド変数の上限で失敗した。
     * [JA] フィルターメニューの詳細 — カテゴリ内の (名前, 値) の組を重複なしに。以前は商品ごとにエンティティを読み、65,535 を超えると失敗した。
     */
    @Query(value = "select distinct d.name, d.value from product.product_details d " +
            "inner join product.product p on p.product_id = d.product_id " +
            "where p.category_id = :categoryId and d.name in " + MENU_NAMES, nativeQuery = true)
    List<Object[]> findDistinctNameValuesByCategoryId(@Param("categoryId") Long categoryId);

    /** 하위 카테고리의 상세(이름 · 값) — 브랜드와 같은 까닭(SearchFilterFacets · SearchService.filterValuesOutsideSubcategory). */
    // [JA] サブカテゴリの詳細(名前 · 値) — ブランドと同じ理由(SearchFilterFacets · SearchService.filterValuesOutsideSubcategory)。
    @Query(value = "select distinct d.name, d.value from product.product_subcategory ps " +
            "inner join product.product_details d on d.product_id = ps.product_id " +
            "where ps.subcategory_id = :subcategoryId and d.name in " + MENU_NAMES, nativeQuery = true)
    List<Object[]> findDistinctNameValuesBySubcategoryId(@Param("subcategoryId") Long subcategoryId);

    /** 카테고리 없는 검색의 상세 메뉴 — 전체의 (이름, 값) 쌍, 중복 없이(예전 {@code select distinct d} 는 엔티티라 행마다였다). */
    // [JA] カテゴリなし検索の詳細メニュー — 全体の(名前, 値)の組を重複なしに(以前の {@code select distinct d} はエンティティなので行ごとだった)。
    @Query(value = "select distinct d.name, d.value from product.product_details d where d.name in " + MENU_NAMES, nativeQuery = true)
    List<Object[]> findDistinctNameValues();
}
