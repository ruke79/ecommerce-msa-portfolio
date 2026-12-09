package com.project.catalog_service.repository.jpa.data;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.project.catalog_service.model.ProductSku;

import jakarta.persistence.LockModeType;

@Repository
public interface ProductSkuRepository extends JpaRepository<ProductSku, Long> {

        // ── SKU 자동 생성 (ProductService.generateSku) ───────────────────
        //
        // 번호는 DB 시퀀스에서 받는다(V7). 애플리케이션에서 max+1 을 세는 방식은
        // 레플리카 2개가 동시에 등록하면 같은 번호를 받는다 — 시퀀스는 그럴 수 없다.
        // 시퀀스는 롤백해도 번호를 되돌리지 않으므로 결번이 생기는데, 그것이 정상이다.
        // SKU 는 식별자이지 일련번호가 아니다 — 연속성을 약속하면 안 된다.
        // [JA] ── SKU 自動生成(ProductService.generateSku) ──
        //      番号は DB シーケンスから受け取る(V7)。アプリケーションで max+1 を数える方式は、レプリカ 2 つが同時に登録すると同じ番号を受け取る — シーケンスではそれは起きない。
        //      シーケンスはロールバックしても番号を戻さないので欠番が生じるが、それが正常だ。SKU は識別子であって連番ではない — 連続性を約束してはならない。
        @Query(value = "select nextval('product.product_sku_seq')", nativeQuery = true)
        Long nextSkuNumber();

        boolean existsBySku(String sku);

        // ── 재고·판매량 갱신용 SKU 조회 (ProductService.updateSoldValue) ──────────
        //
        // 예전에는 파생 쿼리 findByProductProductIdAndSizesSizeAndColorColorId 였다 — 컬렉션
        // sizes 를 **join** 하는 형태. 바꾼 이유는 이름 길이가 아니라 **잠금 범위**다.
        //
        // 원저자가 주석으로 남겨 둔 PESSIMISTIC_WRITE 를 켜야 한다. sold 는 읽고-더하고-쓰는
        // 값이라 같은 SKU 의 주문 둘이 겹치면 한쪽 증가분이 사라진다(BaseEntity 의 @Version
        // 이 잡아 주긴 하지만 그건 예외로 터뜨려 재전달을 유발하는 쪽이고, 카프카 소비
        // 경로에서는 행 하나를 잠가 직렬화하는 편이 맞다). 그런데 join 형태에 FOR UPDATE 를
        // 붙이면 PostgreSQL 은 FROM 에 있는 **두 테이블의 행을 모두** 잠근다 — 같은 사가의
        // 다음 단계인 updateProductSize_Qty(product_size 수량 차감)가 이 잠금에 막힌다.
        // 실측: join+FOR UPDATE 를 쥔 채 product_size UPDATE → lock timeout, exists → 통과.
        // exists 는 product_sku 한 테이블만 잠근다.
        //
        // 덤: product_size 에는 (skuproduct_id, size) 유니크 제약이 없어 같은 SKU 에 같은
        // 사이즈 행이 둘 있으면 join 은 DB 에서 두 행을 돌려준다. Hibernate 6 가 루트
        // 엔티티를 중복 제거해 주므로 예외까지 가지는 않지만(실측), exists 는 애초에 한 행이다.
        // (join 에 distinct 를 붙이는 길은 없다 — PostgreSQL 은 DISTINCT … FOR UPDATE 를
        // 거부한다.)
        //
        // 트랜잭션은 짧다(갱신 + 캐시 DTO 변환).
        // [JA] ── 在庫・販売数更新用の SKU 照会(ProductService.updateSoldValue) ──
        //      以前は派生クエリ findByProductProductIdAndSizesSizeAndColorColorId だった — コレクション sizes を join する形。変えた理由は名前の長さではなくロックの範囲だ。
        //      原作者がコメントで残した PESSIMISTIC_WRITE を有効にする必要がある。sold は読んで-足して-書く値なので、同じ SKU の注文二つが重なると片方の増分が消える
        //      (BaseEntity の @Version が捕まえてはくれるが、それは例外で落として再配信を誘発する方で、Kafka の消費経路では行一つをロックして直列化するほうが正しい)。
        //      ところが join の形に FOR UPDATE を付けると、PostgreSQL は FROM にある二つのテーブルの行をすべてロックする — 同じサーガの次の段階である
        //      updateProductSize_Qty(product_size の数量減算)がこのロックに阻まれる。
        //      実測: join+FOR UPDATE を保持したまま product_size を UPDATE → lock timeout、exists → 通過。exists は product_sku 一テーブルだけをロックする。
        //      おまけ: product_size には (skuproduct_id, size) のユニーク制約がなく、同じ SKU に同じサイズの行が二つあると join は DB から二行を返す。
        //      Hibernate 6 がルートエンティティを重複排除するので例外までは行かないが(実測)、exists はもともと一行だ。
        //      (join に distinct を付ける道はない — PostgreSQL は DISTINCT … FOR UPDATE を拒否する。)
        //      トランザクションは短い(更新 + キャッシュ DTO 変換)。
        @Lock(LockModeType.PESSIMISTIC_WRITE)
        @Query("""
               select sk from ProductSku sk
                where sk.product.productId = :productId
                  and sk.color.colorId = :colorId
                  and exists (select 1 from ProductSize s
                               where s.sku = sk and s.size = :size)
               """)
        Optional<ProductSku> findForStockUpdate(@Param("productId") Long productId,
                        @Param("size") String size,
                        @Param("colorId") Long colorId);

        // 가격 · 사이즈 · 색상 필터는 SearchService.skuFilter 의 상관 서브쿼리(EXISTS)다 — 🐛 2026-10-19 까지는 여기의 두 질의
        // (findProductIDBySizeAndPriceAndColor · findPriceCandidates)가 후보를 카테고리와 상관없이 전부 앱으로 읽었다(100만 상품에서
        // 힙 부족, docs/83 §5). 두 경계를 따로 보는 규칙(한쪽만 준 가격 범위 — docs/40)은 skuFilter 가 그대로 지킨다.
        // [JA] 価格・サイズ・色のフィルタは SearchService.skuFilter の相関サブクエリ(EXISTS)だ — 🐛 2026-10-19 まではここの二つのクエリ
        //      (findProductIDBySizeAndPriceAndColor · findPriceCandidates)が候補をカテゴリと無関係に全部アプリに読み込んでいた(100 万商品でヒープ不足、docs/83 §5)。
        //      二つの境界を別々に見る規則(片方だけ与えた価格範囲 — docs/40)は skuFilter がそのまま守る。

        @Query(value = "select product_id from product.product_sku a " +
                        "left join product.product_size b on a.skuproduct_id = b.skuproduct_id " +
                        "left join product.product_color c on a.color_id = c.color_id " +
                        "where ((:low_price is null or :high_price is null ) or b.price between :low_price and :high_price) and (:size is null or b.size ~* :size)"
                        +
                        "and (:color is null or c.color ~* :color) " +
                        "order by a.sold desc", nativeQuery = true)
        List<Long> findProductIDBySizeAndPriceAndColorOrderBySoldDesc(@Param("low_price") Integer lowPrice,
                        @Param("high_price") Integer highPrice,
                        @Param("size") String size, @Param("color") String color);

        /**
         * 필터 메뉴의 색상 — 한 카테고리 상품들의 SKU 색상, 중복 없이. 상품 id 를 앱으로 가져오지 않고 DB 안에서 조인한다.
         *
         * <p>🐛 2026-10-19 데이터 규모 측정(docs/83 §5): 예전에는 카테고리의 상품 id 를 <b>전부</b> 읽어 {@code in (:productIds)} 로
         * 다시 보냈다 — Hibernate 가 목록을 바인드 변수로 펼쳐, 100만 상품에서 상품이 65,535 개를 넘는 카테고리(fashion · books …)는
         * {@code PSQLException: PreparedStatement can have at most 65,535 parameters} 로 그 검색이 매번 실패했다.
         * (그 전의 {@code unnest(CAST(:ids AS BIGINT[]))} 는 상품이 하나라도 있으면 실패했다 — "cannot cast type record to bigint[]".)
         * "전체" 는 {@link #findAllColors()}.
         * [JA] フィルターメニューの色 — 一つのカテゴリの商品の SKU の色を重複なしに。商品 id をアプリに持ち込まず DB 内で結合する。
         * 🐛 2026-10-19 データ規模計測(docs/83 §5): 以前はカテゴリの商品 id を<b>全部</b>読み、{@code in (:productIds)} で送り返していた —
         * Hibernate がリストをバインド変数に展開し、100 万商品で商品が 65,535 個を超えるカテゴリ(fashion · books …)では
         * {@code PSQLException: PreparedStatement can have at most 65,535 parameters} でその検索が毎回失敗した。
         * (その前の {@code unnest(CAST(:ids AS BIGINT[]))} は商品が一つでもあれば失敗した — "cannot cast type record to bigint[]"。)
         * 「全体」は {@link #findAllColors()}。
         * [JA] フィルターメニューの色 — 商品 id をアプリに持ち込まず DB 内で結合する。以前は id 全部を IN に展開し、65,535 を超えると失敗した。
         * [JA] フィルターメニューの色 — 商品 id をアプリに持ち込まず DB 内で結合する。以前は id 全部を IN に展開し、65,535 を超えると失敗した。
         */
        @Query(value = "select distinct b.color from product.product_sku a " +
                        "inner join product.product_color b on a.color_id = b.color_id " +
                        "inner join product.product p on p.product_id = a.product_id " +
                        "where p.category_id = :categoryId " +
                        "and btrim(b.color) <> ''", nativeQuery = true)
        List<String> findColorsByCategoryId(@Param("categoryId") Long categoryId);

        @Query(value = "select distinct b.color from product.product_sku a " +
                        "inner join product.product_color b on a.color_id = b.color_id " +
                        "where btrim(b.color) <> ''", nativeQuery = true)
        List<String> findAllColors();

        /**
         * 필터 메뉴의 사이즈 — {@link #findColorsByCategoryId} 와 같은 이유로 DB 안에서 조인한다.
         *
         * <p>🐛 2026-11-26 운영: 사이즈가 하나뿐인 상품의 사이즈(NULL · {@code ''})가 메뉴에 <b>이름 없는 칸</b>으로 나왔고, 그것을
         * 누르면 {@code ?size=null} 검색이 돼 0건 · 메뉴가 모두 비었다. 빈 값은 메뉴에 싣지 않는다 — {@code btrim(x) <> ''} 는
         * NULL 도 거른다(NULL 비교는 참이 아니다). 색상도 같은 조건.
         * [JA] サイズが一つだけの商品のサイズ(NULL · '')が名前のない欄として出て、押すと ?size=null の検索で 0 件だった。空の値はメニューに載せない。
         */
        @Query(value = "SELECT DISTINCT b.size FROM product.product_sku a " +
                        "INNER JOIN product.product_size b ON a.skuproduct_id = b.skuproduct_id " +
                        "INNER JOIN product.product p ON p.product_id = a.product_id " +
                        "WHERE p.category_id = :categoryId " +
                        "AND btrim(b.size) <> ''", nativeQuery = true)
        List<String> findSizesByCategoryId(@Param("categoryId") Long categoryId);

        /**
         * 하위 카테고리의 사이즈 — 메뉴가 그 하위에 없는 사이즈를 보여 주지 않고, 검색이 그런 사이즈를 DB 에 묻지 않게 한다
         * (2026-12-02 운영: 신발에서 M 을 누르면 0건인데 끝까지 훑어 5초 503). 인덱스 product_subcategory(subcategory_id, product_id).
         */
        @Query(value = "SELECT DISTINCT b.size FROM product.product_subcategory ps " +
                        "INNER JOIN product.product_sku a ON a.product_id = ps.product_id " +
                        "INNER JOIN product.product_size b ON a.skuproduct_id = b.skuproduct_id " +
                        "WHERE ps.subcategory_id = :subcategoryId " +
                        "AND btrim(b.size) <> ''", nativeQuery = true)
        List<String> findSizesBySubcategoryId(@Param("subcategoryId") Long subcategoryId);

        /** 하위 카테고리의 색상 — {@link #findSizesBySubcategoryId} 와 같은 까닭. */
        @Query(value = "SELECT DISTINCT b.color FROM product.product_subcategory ps " +
                        "INNER JOIN product.product_sku a ON a.product_id = ps.product_id " +
                        "INNER JOIN product.product_color b ON a.color_id = b.color_id " +
                        "WHERE ps.subcategory_id = :subcategoryId " +
                        "AND btrim(b.color) <> ''", nativeQuery = true)
        List<String> findColorsBySubcategoryId(@Param("subcategoryId") Long subcategoryId);

        @Query(value = "SELECT DISTINCT b.size FROM product.product_sku a " +
                        "INNER JOIN product.product_size b ON a.skuproduct_id = b.skuproduct_id " +
                        "WHERE btrim(b.size) <> ''", nativeQuery = true)
        List<String> findAllSizes();

        // Mysql
        // @Query(value = "select distinct product_id from product_sku a " +
        // "left join product_size b on a.skuproduct_id = b.skuproduct_id " +
        // "left join product_color c on a.color_id = c.color_id " +
        // "where ((:low_price is null or :high_price is null ) or b.price between
        // :low_price and :high_price) and (:size is null or b.size REGEXP :size)" +
        // "and (:color is null or c.color REGEXP :color)", nativeQuery = true)
        // List<Long> findProductIDBySizeAndPriceAndColor(@Param("low_price") BigDecimal
        // lowPrice, @Param("high_price") BigDecimal highPrice,
        // @Param("size") String size, @Param("color") String color);

        // List<ProductSku>
        // findBySizesPriceBetweenAndSizesSizeAndColorColor(@Param("low_price") Integer
        // lowPrice, @Param("high_price") Integer highPrice,
        // @Param("size") String size, @Param("color") String color);

        // @Query(value = "select product_id from product_sku a " +
        // "left join product_size b on a.skuproduct_id = b.skuproduct_id " +
        // "left join product_color c on a.color_id = c.color_id " +
        // "where ((:low_price is null or :high_price is null ) or b.price between
        // :low_price and :high_price) and (:size is null or b.size REGEXP :size)" +
        // "and (:color is null or c.color REGEXP :color) " +
        // "order by a.sold desc", nativeQuery = true)
        // List<Long>
        // findProductIDBySizeAndPriceAndColorOrderBySoldDesc(@Param("low_price")
        // Integer lowPrice, @Param("high_price") Integer highPrice,
        // @Param("size") String size, @Param("color") String color);

        // @Query(value = "select distinct b.color from product_sku a " +
        // "inner join product_color b " +
        // "where a.product_id in :productIds", nativeQuery = true)
        // List<String> findColorsByProductId(@Param("productIds") List<Long>
        // productIds);

        // @Query(value = "select distinct b.size from product_sku a " +
        // "inner join product_size b " +
        // "where a.product_id in :productIds and b.size <> '' and b.size is not null",
        // nativeQuery = true)
        // List<String> findSizesByProductId(@Param("productIds") List<Long>
        // productIds);

    /**
     * 이 트랜잭션 동안만 잠금 대기 상한을 둔다(SET LOCAL lock_timeout). 예약이 SKU 잠금을 호출자의 기한보다 오래 기다리지 않게 —
     * 기다림이 길어지면 PostgreSQL 이 55P03 으로 끊는다(StockReservationService.reserve).
     *
     * <p>[JA] このトランザクションの間だけロック待ちの上限を設ける(SET LOCAL lock_timeout)。予約が SKU ロックを呼び出し元の期限より長く待たないように —
     * 待ちが長くなると PostgreSQL が 55P03 で切る(StockReservationService.reserve)。
     */
    @org.springframework.data.jpa.repository.Query(value = "select set_config('lock_timeout', :value, true)", nativeQuery = true)
    String setLocalLockTimeout(@org.springframework.data.repository.query.Param("value") String value);
}
