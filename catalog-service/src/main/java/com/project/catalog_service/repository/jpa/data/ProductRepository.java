package com.project.catalog_service.repository.jpa.data;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.querydsl.QuerydslPredicateExecutor;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.project.catalog_service.model.Product;
import com.project.catalog_service.model.ProductDetails;

import jakarta.transaction.Transactional;
import jakarta.websocket.server.PathParam;

import java.util.List;

@Repository
public interface ProductRepository extends JpaRepository<Product, Long>, QuerydslPredicateExecutor<Product> {

        List<Product> findBySlug(String slug);

        public List<Product> findByName(String name);

        public Page<Product> findAllByCategory_CategoryId(Long cateogry, Pageable page);

        public Page<Product> findAllByCategory_CategoryName(String cateogry, Pageable page);

        // 홈 섹션 · 상품 목록이 부르는 셋은 List — Page 면 Spring Data 가 목록마다 카테고리 전체 COUNT 를 한 번 더 낸다(큰 카테고리에서
        //    수백 ms) — 부르는 쪽은 개수를 쓰지 않는다. 시험 ProductListingNoCountTest · ProductQueryCountTest(컨테이너 — 실제 Spring Data).
        // [JA] ホームのセクションと商品一覧が呼ぶ三つは List — Page だと一覧ごとにカテゴリ全体の COUNT が追加される。
        public List<Product> findAllByCategory_CategoryNameAndSubcategories_Subcategory_SubcategoryName(
                        String categoryName, String subcategoryName, Pageable pageable);

        public Page<Product> findAll(Pageable page);

        public List<Product> findAllByCategory_CategoryNameOrderByProductIdDesc(String categoryName, Pageable page);

        public List<Product> findAllByCategory_CategoryNameAndProductIdLessThanOrderByProductIdDesc(String categoryName,
                        Long id, Pageable page);

        /**
         * 카테고리 구분 없이 전체를 id 내림차순으로 — 관리자 목록의 커서 페이징용.
         *
         * <p>위의 커서 메서드는 둘 다 카테고리가 필수라 "전 상품"을 훑을 수 없다 — 관리자 화면이 카탈로그 전체를
         * 한 배열로 받지 않고 이것으로 커서 페이징한다.
         *
         * <p>정렬 기준이 id 내림차순인 이유: TSID 는 시간 순으로 증가하므로 최신 등록이
         * 먼저 온다. 관리자가 방금 올린 상품을 찾는 것이 가장 흔한 용도다.
         *
         * <p>List 다 — Page 면 COUNT 가 붙고, 엔티티의 {@code synthetic · status} 조건 때문에 인덱스만으로 세지 못해 상품 표
         * 전체를 읽는다. 상품 200만 개 운영에서 게이트웨이 10초를 넘겨 관리자 목록이 504 였다.
         * [JA] List — Page だと COUNT が付き、エンティティの条件のため商品表全体を読む(200 万件の本番で 504 になった)。
         */
        public List<Product> findAllByOrderByProductIdDesc(Pageable page);

        public List<Product> findAllByProductIdLessThanOrderByProductIdDesc(Long id, Pageable page);

        /**
         * 상품 표의 행 수 추정(PostgreSQL 통계) — 표를 읽지 않는다. 통계가 아직 없으면 -1. 삭제 · 시험 상품도 들어 있다.
         * [JA] 商品表の行数の推定(PostgreSQL の統計)— 表を読まない。統計がまだなければ -1。削除 · 試験用の商品も含む。
         */
        @Query(value = "select cast(reltuples as bigint) from pg_class where oid = cast('product.product' as regclass)", nativeQuery = true)
        long estimateRowCount();

        @Modifying
        @Query("Update Product p Set p.rating = :rating WHERE p.productId = :productId")
        int updateRating(@Param("productId") Long id, @Param("rating") float rating);

        /**
         * 이 slug 를 쓰는 행이 있는가 — <b>삭제(DELETED)된 상품까지.</b> 엔티티의 {@code @SQLRestriction} 을 거치지 않으려고 네이티브다.
         * {@code findBySlug} 로 보면 삭제한 상품의 slug 가 비어 보이는데 유니크 인덱스(V6 uq_product_slug)는 그 행에도 걸려,
         * 삭제한 상품과 같은 이름으로 다시 등록하면 500 이 된다.
         * <p>[JA] この slug を使う行があるか — 削除(DELETED)商品まで。エンティティの @SQLRestriction を通らないようネイティブ。findBySlug だと削除商品の slug は空いて見えるが
         * 一意インデックス(V6 uq_product_slug)はその行にもかかり、削除商品と同じ名前で再登録すると 500 になる。
         */
        @Query(value = "select exists(select 1 from product.product where slug = :slug)", nativeQuery = true)
        boolean slugTaken(@org.springframework.data.repository.query.Param("slug") String slug);

        /**
         * 여러 카테고리의 상품을 <b>한 번에</b>. 기획전 할인 합성이 쓴다.
         *
         * <p>카테고리마다 위의 단건 쿼리를 부르면 진행 중인 기획전의 카테고리 수만큼
         * 왕복이 되고, 그게 1분마다 반복된다.
         *
         * <p>{@code (categoryId, productId)} 를 함께 돌려주는 이유: 카테고리별로 할인율이
         * 다르므로 어느 카테고리에서 온 상품인지 알아야 한다.
         * <p>[JA] 複数カテゴリの商品を一度に。企画展の割引合成が使う。
         * カテゴリごとに上の単件クエリを呼ぶと進行中の企画展のカテゴリ数だけ往復になり、それが 1 分ごとに繰り返される。
         * (categoryId, productId) を一緒に返す理由: カテゴリごとに割引率が違うので、どのカテゴリから来た商品か分かる必要がある。
         */
        @Query("select p.category.categoryId, p.productId from Product p where p.category.categoryId in :categoryIds")
        public List<Object[]> findProductIdsByCategoryIds(@Param("categoryIds") java.util.Collection<Long> categoryIds);

        /**
         * 필터 메뉴의 브랜드 — 카테고리 안에서 <b>중복 없이</b>.
         *
         * <p>DISTINCT 가 없으면 상품마다 한 줄이라 큰 카테고리에서 브랜드 문자열 수십만 개를 읽게 된다(docs/83 §5). 메뉴는 id 를
         * 앱으로 가져오지 않고 DB 안에서 조인 + DISTINCT 로 만든다(SearchFilterFacets) — {@code IN (:ids)} 는 바인드 변수 65,535 를 넘는
         * 카테고리에서 실패한다.
         * [JA] フィルターメニューのブランド — カテゴリ内で重複なしに。DISTINCT がないと商品ごとに一行になる。
         */
        @Query(value = "select distinct b.brand from product.product b where b.category_id = :categoryId", nativeQuery = true)
        public List<String> findDistinctBrandsByCategoryId(@Param("categoryId") Long categoryId);

        /** 하위 카테고리의 브랜드 — 메뉴가 그 하위에 없는 브랜드를 보이지 않고, 검색이 그런 브랜드를 DB 에 묻지 않게(없는 브랜드는 끝까지 훑어 시간 상한에 걸린다). */
        // [JA] サブカテゴリのブランド — メニューにその下にないブランドを見せず、検索がそういうブランドを DB に問わないように(ないブランドは最後まで走査して時間上限にかかる)。
        @Query(value = "select distinct p.brand from product.product_subcategory ps " +
                        "inner join product.product p on p.product_id = ps.product_id " +
                        "where ps.subcategory_id = :subcategoryId", nativeQuery = true)
        public List<String> findDistinctBrandsBySubcategoryId(@Param("subcategoryId") Long subcategoryId);

        /**
         * 카테고리 없이 받은 검색의 브랜드(전체), 중복 없이.
         * 카테고리 <b>이름</b>을 {@code ILIKE} 패턴으로 받지 않는다 — 익명 요청이 패턴을 고르게 된다({@code category=%} 가 전체
         * 카테고리의 DISTINCT, 글자를 바꿀 때마다 캐시 밖). 이름은 {@code SearchFilterFacets} 가 카테고리 번호로 바꾼다
         * (검색과 같은 대소문자 무시 정확 비교).
         * [JA] カテゴリなしの検索のブランド(全体)。カテゴリ名を ILIKE のパターンとして受けない(匿名リクエストがパターンを選べてしまう)。
         */
        @Query(value = "select distinct b.brand from product.category a inner join product.product b on a.category_id = b.category_id", nativeQuery = true)
        public List<String> findAllDistinctBrands();

        /**
         * 이 가운데 합성 상품(docs/133 §5-4)의 id — 엔티티의 필터가 질의에서 합성 상품을 빼므로 네이티브로 고른다.
         * 합성 손님의 장바구니 조회만 쓴다({@code ProductService.productsFor}).
         * [JA] この中の合成商品の id — エンティティのフィルターがクエリから外すのでネイティブで選ぶ。
         */
        @Query(value = "select p.product_id from product.product p where p.product_id in (:ids) and p.synthetic "
                        + "and p.status <> 'DELETED'", nativeQuery = true)
        List<Long> findSyntheticIds(@Param("ids") java.util.Collection<Long> ids);

        /**
         * 합성 상품의 모든 사이즈 수량을 {@code quantity} 로 맞춘다 — 매일 합성 여정이 사 간 만큼을 되채운다. 진짜 상품은 건드리지 않는다.
         * [JA] 合成商品の全サイズの数量を quantity に揃える — 本物の商品には触れない。
         */
        @Modifying
        @Query(value = "update product.product_size s set quantity = :quantity from product.product_sku k "
                        + "join product.product p on p.product_id = k.product_id "
                        + "where k.skuproduct_id = s.skuproduct_id and p.synthetic and p.status <> 'DELETED' "
                        + "and s.quantity <> :quantity", nativeQuery = true)
        int restockSynthetic(@Param("quantity") int quantity);
}
