package com.project.catalog_service.service;

import com.project.catalog_service.dto.SearchResultDto;

import com.project.catalog_service.mapper.CategoryMapper;
import com.project.catalog_service.mapper.ProductMapper;
import com.project.catalog_service.mapper.SubcategoryMapper;
import com.project.catalog_service.model.Product;
import com.project.catalog_service.model.QProduct;
import com.project.catalog_service.model.QProductColor;
import com.project.catalog_service.model.QProductDetails;
import com.project.catalog_service.model.QProductSize;
import com.project.catalog_service.model.QProductSku;
import com.project.catalog_service.model.QProductSubcategory;
import com.project.catalog_service.repository.jpa.data.CategoryRepository;
import com.project.catalog_service.repository.jpa.data.ProductRepository;
import com.project.catalog_service.repository.jpa.data.ProductSkuRepository;
import com.project.catalog_service.repository.jpa.data.SubcategoryRepository;
import com.project.common.dto.CategoryDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.SubCategoryDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;
import com.querydsl.core.BooleanBuilder;
import com.querydsl.jpa.JPAExpressions;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SearchService {

    private final CategoryRepository categoryRepository;
    private final SubcategoryRepository subCategoryRepository;
    private final ProductRepository productRepository;
    private final ProductSkuRepository productSkuRepository;
    private final JPAQueryFactory queryFactory;

    /**
     * 검색 결과에도 기획전 할인을 얹는다.
     *
     * <p>여기를 빠뜨리면 같은 상품이 <b>검색 결과에서는 정가, 상세 화면에서는 할인가</b>로
     * 보인다. 사용자는 목록에서 보고 들어왔는데 가격이 달라진 것을 본다.
     * <p>[JA] 検索結果にも企画展割引を載せる。
     * <p>ここを漏らすと同じ商品が<b>検索結果では定価、詳細画面では割引価格</b>で見える。ユーザーは一覧で見て入ってきたのに価格が変わっているのを見ることになる。
     */
    private final EventPricing eventPricing;

    /** 검색의 DB 작업 격벽 — 자리를 얻은 뒤에 시간 상한 트랜잭션을 연다(캐시가 맞으면 오지 않는다). */
    // [JA] 検索の DB 作業のバルクヘッド — 枠を得た後で時間上限付きトランザクションを開く(キャッシュがヒットすれば来ない)。
    private final SearchBulkhead searchBulkhead;

    /**
     * 하위 카테고리의 사이즈 · 색상 목록(필터 메뉴 캐시) — 고른 값이 그 하위에 하나도 없으면 DB 에 묻지 않고 0건
     * ({@link #filterValuesOutsideScope}). 선택 주입: 없으면(단위 시험) 판정하지 않는다.
     * [JA] サブカテゴリのサイズ · 色の一覧(フィルタメニューキャッシュ) — 選んだ値がそのサブカテゴリに一つもなければ DB に問わず 0 件
     *      ({@link #filterValuesOutsideScope})。任意注入: なければ(単体試験)判定しない。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private KnownSubcategoryValues facets;

    /** 맞는 상품이 많은 이름 검색의 계획 고르기({@link #withPlanner}) — 필드 주입이라 단위 시험(직접 생성)에서는 null · 그대로. */
    // [JA] ヒット商品が多い名前検索の計画選び({@link #withPlanner}) — フィールド注入なので単体試験(直接生成)では null · そのまま。
    @jakarta.persistence.PersistenceContext(unitName = "dataPersistenceUnit")
    private EntityManager entityManager;

    // 첫 쪽의 필터 메뉴(브랜드 · 색상 · 사이즈 · 상세)는 여기서 만들지 않는다 — 결과 캐시 밖에서 SearchFilterFacets.attach 가 붙인다
    // (SearchController) — 캐시된 계산 안에서 돌면 큰 카테고리에서 질의 하나가 커넥션을 오래 쥔다.
    // [JA] 最初のページのフィルタメニュー(ブランド・色・サイズ・詳細)はここで作らない — 結果キャッシュの外で SearchFilterFacets.attach が付ける(SearchController) —
    //     キャッシュされた計算の中で走ると大きいカテゴリで一照会がコネクションを長く握る。

    private Pageable createPageRequest(int page, int size) {
        return PageRequest.of(page, size);
    }

    /**
     * 가격·사이즈·색상 조건 — 그 조건에 맞는 SKU(사이즈 줄)가 하나라도 있는 상품. 조건이 없으면 null(조건 없음).
     *
     * <p>가격은 <b>화면에 보이는 가격</b>으로 본다 — 사이즈 정가에 상시 할인과 기획전 할인 중 큰 쪽을 적용한 값
     * (상품 화면·목록 카드·장바구니와 같은 {@link ProductService#discounted} 의 식: {@code 정가 × (100 − 율) / 100}, 소수 2자리 반올림).
     * 정가로 거르면 카드에 보이는 가격과 필터 결과가 어긋난다(docs/40 §22).
     *
     * <p>상관 서브쿼리({@code EXISTS})로 DB 안에서 판정한다 — 바깥 질의의 카테고리 조건과 함께 돌고, 앱으로 오는 것은
     * 그 쪽의 상품 10개와 개수뿐이다. 후보를 앱으로 모두 읽어 {@code IN (…)} 으로 다시 보내면 큰 카탈로그에서 힙이 모자란다
     * (docs/83 §5). 맞는 것이 없으면 0건이다("없음"이 "전부"로 뒤집히지 않는다).
     *
     * <p>기획전 할인은 SQL 이 모르는 메모리의 맵이라, 펼치기 전의 규칙({@link EventPricing#rules()} — 상품 지정 · 카테고리 지정)을
     * 그 상품의 율을 고르는 CASE 로 싣는다. 높은 율부터 보므로 겹치면 높은 쪽 — {@code EventPricing.refresh} 와 같은 규칙이다.
     * 사이즈 · 색상은 값마다 앞부분 일치(대소문자 무시, 글자 그대로 — {@link #likeLiteral}).
     * <p>[JA] 価格 · サイズ · 色の条件 — その条件に合う SKU(サイズ行)が一つでもある商品。条件がなければ null(条件なし)。
     * <p>[JA] 価格は<b>画面に見える価格</b>で見る — サイズ定価に常時割引と企画展割引の大きい方を適用した値(商品画面 · 一覧カード · カートと
     * 同じ {@link ProductService#discounted} の式: {@code 定価 × (100 − 率) / 100}、小数 2 桁で四捨五入)。🐛 以前は定価で絞り込み、カードに
     * $70 と見える商品が「$80 以下」から抜けて「$90 以上」に出た(docs/40 §22)。
     * <p>[JA] 🐛 2026-10-19 データ規模測定(商品 100 万、docs/83 §5): 以前は条件に合う候補を<b>カテゴリに関係なく全部</b>アプリに読んでいた —
     * 価格帯は下限以上のサイズ行全部(数百万行)を読んで割引価格をアプリで判定し、合う商品 id を {@code IN (…)} で送り直していた。
     * フィルター検索を毎秒 3 回混ぜると catalog 3 個が 20 秒で {@code OutOfMemoryError: Java heap space} で倒れた(失敗 93.76%、ヒープ 512MB)。
     * 今は相関サブクエリ({@code EXISTS})で DB の中で判定する — 外側クエリのカテゴリ条件と一緒に動き、アプリに来るのはそのページの
     * 商品 10 個と件数だけだ。合うものがなければ 0 件である(「なし」が「全部」に反転しない)。
     * <p>[JA] 企画展割引は SQL が知らないメモリ上のマップなので、展開前のルール({@link EventPricing#rules()} — 商品指定 · カテゴリ指定)を
     * その商品の率を選ぶ CASE として載せる。高い率から見るので重なれば高い方 — {@code EventPricing.refresh} と同じルールだ。
     * サイズ · 色は値ごとに前方一致(大文字小文字無視、文字どおり — {@link #likeLiteral})。
     * <p>[JA] 価格 · サイズ · 色の条件 — 合う SKU が一つでもある商品。以前は候補をカテゴリに関係なく全部アプリに読み、合う id を IN で
     *      送り直していた(100 万商品で catalog がヒープ不足で倒れた)。今は相関サブクエリ(EXISTS)で DB の中で判定する。
     *
     * <p>[JA] 価格 · サイズ · 色の条件 — 合う SKU が一つでもある商品。相関サブクエリ(EXISTS)で DB の中で判定する
     *      (候補を全部アプリに読んで IN で送り直すとヒープが足りない)。
     */
    com.querydsl.core.types.Predicate skuFilter(SearchParamsRequest params) {
        if (!hasSkuFilter(params)) {
            return null;
        }
        java.math.BigDecimal low = params.getLowPrice();
        java.math.BigDecimal high = params.getHighPrice();
        List<String> sizes = filterValues(params.getSize());
        List<String> colors = colorValues(params);
        boolean priced = low != null || high != null;

        QProduct product = QProduct.product;
        QProductSku sku = new QProductSku("filterSku");
        QProductSize size = new QProductSize("filterSize");
        QProductColor color = new QProductColor("filterColor");
        com.querydsl.jpa.JPQLQuery<Integer> sub = JPAExpressions.selectOne().from(sku);
        BooleanBuilder where = new BooleanBuilder(sku.product.productId.eq(product.productId));
        if (priced || !sizes.isEmpty()) {
            sub.join(sku.sizes, size);
            where.and(startsWithAny(size.size, sizes));
        }
        if (!colors.isEmpty()) {
            sub.join(sku.color, color);
            // 펼친 계열은 정확한 값 수십 ~ 백여 개 — LIKE 를 그만큼 늘어놓지 않고 IN 하나로.
            // [JA] 広げた系統は正確な値が数十〜百余り — LIKE を並べず IN 一つで。
            BooleanBuilder anyColor = new BooleanBuilder(startsWithAny(color.color, filterValues(params.getColor())));
            List<String> family = familyColors(params);
            if (!family.isEmpty()) {
                anyColor.or(color.color.lower().in(family));
            }
            where.and(anyColor);
        }
        if (priced) {
            com.querydsl.core.types.dsl.NumberExpression<java.math.BigDecimal> shown =
                    shownPrice(size.price, sku.discount, eventRate(product));
            if (low != null) {
                // 할인가는 정가를 넘지 않는다 — 정가 조건은 늘 참이고, 할인가를 셈하기 전에 줄을 거른다
                // [JA] 割引価格は定価を超えない — 定価の条件は常に真で、割引価格を計算する前に行を絞る
                where.and(size.price.goe(low)).and(shown.goe(low));
            }
            if (high != null) {
                where.and(shown.loe(high));
            }
        }
        return sub.where(where).exists();
    }

    /** 화면의 할인가 — {@code round(정가 × (100 − least(greatest(상시, 기획전), 100)) / 100, 2)}(common Discount.apply 와 같은 값). */
    // [JA] 画面の割引価格 — {@code round(定価 × (100 − least(greatest(常時, 企画展), 100)) / 100, 2)}(common Discount.apply と同じ値)。
    private static com.querydsl.core.types.dsl.NumberExpression<java.math.BigDecimal> shownPrice(
            com.querydsl.core.types.dsl.NumberPath<java.math.BigDecimal> price,
            com.querydsl.core.types.dsl.NumberPath<Integer> skuDiscount,
            com.querydsl.core.types.dsl.NumberExpression<Integer> eventRate) {
        return com.querydsl.core.types.dsl.Expressions.numberTemplate(java.math.BigDecimal.class,
                "round({0} * (100 - least(greatest(coalesce({1}, 0), {2}), 100)) / 100, 2)", price, skuDiscount, eventRate);
    }

    /**
     * 그 상품의 기획전 할인율 — 상품 지정 · 카테고리 지정 중 높은 쪽, 없으면 0. 규칙이 없으면(대부분의 때) 상수 0.
     * 상품 지정은 많아야 수천 건이고 카테고리 지정은 카테고리 수만큼이라 바인드 변수 한도(65,535) 안이다 — 펼친 맵을 싣지 않는 이유.
     * <p>[JA] その商品の企画展割引率 — 商品指定・カテゴリ指定のうち高い方、なければ 0。ルールがなければ(ほとんどの時)定数 0。
     * 商品指定は多くても数千件、カテゴリ指定はカテゴリ数だけなのでバインド変数の上限(65,535)内である — 展開したマップを載せない理由。
     */
    private com.querydsl.core.types.dsl.NumberExpression<Integer> eventRate(QProduct product) {
        EventPricing.Rules rules = eventPricing.rules();
        if (rules == null || rules.isEmpty()) {
            return com.querydsl.core.types.dsl.Expressions.numberTemplate(Integer.class, "0");
        }
        java.util.TreeMap<Integer, List<Long>> productsByRate = new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
        java.util.TreeMap<Integer, List<Long>> categoriesByRate = new java.util.TreeMap<>(java.util.Comparator.reverseOrder());
        rules.products().forEach((id, rate) -> productsByRate.computeIfAbsent(rate, r -> new ArrayList<>()).add(id));
        rules.categories().forEach((id, rate) -> categoriesByRate.computeIfAbsent(rate, r -> new ArrayList<>()).add(id));
        java.util.TreeSet<Integer> rates = new java.util.TreeSet<>(java.util.Comparator.reverseOrder());
        rates.addAll(productsByRate.keySet());
        rates.addAll(categoriesByRate.keySet());

        com.querydsl.core.types.dsl.CaseBuilder.Cases<Integer, com.querydsl.core.types.dsl.NumberExpression<Integer>> cases = null;
        for (Integer rate : rates) {
            BooleanBuilder applies = new BooleanBuilder();
            List<Long> ids = productsByRate.get(rate);
            if (ids != null) {
                applies.or(product.productId.in(ids));
            }
            List<Long> categoryIds = categoriesByRate.get(rate);
            if (categoryIds != null) {
                applies.or(product.category.categoryId.in(categoryIds));
            }
            cases = cases == null ? new com.querydsl.core.types.dsl.CaseBuilder().when(applies).then(rate) : cases.when(applies).then(rate);
        }
        return cases.otherwise(0);
    }

    /** 값 중 하나로 시작하면 참(대소문자 무시, 글자 그대로). 값이 없으면 null(조건 없음). */
    // [JA] 値のどれかで始まれば真(大文字小文字無視、文字どおり)。値がなければ null(条件なし)。
    private static com.querydsl.core.types.Predicate startsWithAny(com.querydsl.core.types.dsl.StringPath path, List<String> values) {
        if (values.isEmpty()) {
            return null;
        }
        BooleanBuilder any = new BooleanBuilder();
        for (String v : prefixLikes(values)) {
            any.or(path.likeIgnoreCase(v, '!'));
        }
        return any;
    }

    /** 앞부분 일치 LIKE 패턴 — {@code 값%}, 값 안의 {@code %} · {@code _} · {@code !} 는 글자({@link #likeLiteral}, 이스케이프 {@code !}). */
    // [JA] 前方一致の LIKE パターン — {@code 値%}、値の中の {@code %}・{@code _}・{@code !} は文字として扱う({@link #likeLiteral}、エスケープは {@code !})。
    static List<String> prefixLikes(List<String> values) {
        return values.stream().map(v -> likeLiteral(v) + "%").toList();
    }

    /**
     * 가격·사이즈·색상 중 하나라도 걸었는가.
     *
     * <p>걸지 않았으면 SKU 조건을 <b>만들지 않는다.</b> 조건 없는 SKU 질의는 상품 전량을
     * 훑는데, 그 결과는 "모든 상품" 이라 필터로서 아무 의미가 없다.
     * <p>[JA] 価格・サイズ・色のどれか一つでも指定したか。
     * <p>指定していなければ SKU 条件を<b>作らない。</b>条件のない SKU クエリは商品全量を走査するが、その結果は「すべての商品」でフィルタとして何の意味もない。
     */
    /**
     * 하위 카테고리가 고른 카테고리에 속하지 않는다(없는 하위 포함) — 두 조건을 AND 로 묶으면 0건이 확실하다.
     * 카테고리가 이름이거나 둘 중 하나가 없으면 묻지 않는다.
     * <p>[JA] サブカテゴリが選んだカテゴリに属さない(存在しないサブを含む) — 二つの条件を AND で結べば 0 件が確実である。
     * カテゴリが名前か、二つのどちらかがなければ問い合わせない。
     */
    boolean subcategoryOutsideCategory(Long categoryId, SearchParamsRequest params) {
        Long subCategoryId = parseCategoryId(params.getSubCategory());
        if (categoryId == null || subCategoryId == null) {
            return false;
        }
        return subCategoryRepository.findParentCategoryId(subCategoryId)
                .map(parent -> !parent.equals(categoryId))
                .orElse(true);
    }

    /**
     * 고른 사이즈 · 색상 · 브랜드 · 상세 값이 그 범위에 하나도 없다 — 0건이 확실하다. 하위 카테고리를 골랐으면 그 하위의 값 목록으로,
     * 아니면 카테고리의 값 목록으로 판정한다. 값 목록이 이미 계산돼 있을 때만 판정한다(없으면 계산을 맡기고 DB 에 묻는다 — 요청이
     * 기다리지 않는다). 0건 조합을 DB 로 보내면 플래너가 카테고리의 상품을 끝까지 훑어 검색 상한(5초)에 걸리고, 그동안 필터 검색
     * 격벽 자리를 쥔다. 메뉴에 없는 값은 화면에서 고를 수 없지만 북마크 · 옛 URL · 다른 카테고리에서 옮겨 온 필터는 온다.
     * [JA] サブカテゴリを選んでいればその値の一覧で、なければカテゴリの値の一覧で 0 件確定を判定する(値の一覧が計算済みのときだけ)。
     *      0 件の組み合わせを DB に送るとカテゴリの商品を最後まで走査して 503 になる。
     */
    boolean filterValuesOutsideScope(SearchParamsRequest params, Long categoryId) {
        Long subCategoryId = parseCategoryId(params.getSubCategory());
        if (facets == null || (subCategoryId == null && categoryId == null)) {
            return false;
        }
        boolean sub = subCategoryId != null;
        long id = sub ? subCategoryId : categoryId;
        List<String> sizes = filterValues(params.getSize());
        // 대소문자 없이 — 검색도 대소문자를 무시한다(필터 키는 소문자 · SKU EXISTS 는 lower LIKE). 구분하면 메뉴 값 'XS' 에
        // '^xs' 가 '없음' 으로 판정돼 맞는 상품이 있는데 0건이 된다.
        // [JA] 大文字小文字なしで — 検索も無視する。区別するとメニュー値 'XS' に '^xs' が「ない」と判定され、合う商品があるのに 0 件になる。
        // 필터 키를 켰으면 사이즈 · 색상은 키('s:값' · 'c:값')와 <b>정확히 같은</b> 값만 맞는다(filterKeysOf) — 판정도 정확히 같음으로.
        // 앞부분으로 보면 메뉴의 다른 값이 '있음' 으로 만들어 0건 조합이 DB 로 간다 — 예: 메뉴의 'Medium' 이 '^M' 의 앞부분으로 맞아
        // 판정을 지나고, 검색은 's:m' 을 찾아 끝까지 훑는다.
        // 키를 끈 동안은 SKU EXISTS 의 앞부분 일치(LIKE '값%')라 앞부분 판정 그대로.
        // [JA] フィルターキー有効ならサイズ · 色はキーと完全一致だけ — 判定も完全一致で。前方で見るとメニューの 'Medium' が '^M' を「ある」にした。
        if (!sizes.isEmpty() && noneMatchIgnoreCase(sub ? facets.knownSubcategorySizes(id) : facets.knownCategorySizes(id), sizes, filterKeys)) {
            return true;
        }
        List<String> colors = colorValues(params);
        if (!colors.isEmpty() && noneMatchIgnoreCase(sub ? facets.knownSubcategoryColors(id) : facets.knownCategoryColors(id), colors, filterKeys)) {
            return true;
        }
        // 브랜드는 대소문자 없는 앞부분 일치(brandStartsWithAny), 상세는 부분 일치로 넓게 본다(검색은 같음 — detailsFilter; 포함이
        // 아니면 같을 수도 없으니 0건 판정은 그대로 안전하다). 상세 셋(스타일 · 소재 · 성별)은 OR 라 고른 값 전부가 그 하위의 어느 상세 값에도 들지 않을 때만 0건이다.
        // [JA] ブランドは大文字小文字なしの前方一致(brandStartsWithAny)、詳細は部分一致で広く見る(検索は等価 — detailsFilter; 含まれなければ
        //      等しくもあり得ないので 0 件判定はそのまま安全)。詳細 3 つ(スタイル · 素材 · 性別)は OR なので、選んだ値すべてがそのサブカテゴリのどの詳細値にも含まれないときだけ 0 件。
        List<String> brands = filterValues(params.getBrand());
        if (!brands.isEmpty() && noneStartsWithIgnoreCase(sub ? facets.knownSubcategoryBrands(id) : facets.knownCategoryBrands(id), brands)) {
            return true;
        }
        List<String> detailValues = new java.util.ArrayList<>();
        for (String raw : new String[] { params.getStyle(), params.getMaterial(), params.getGender() }) {
            detailValues.addAll(filterValues(raw));
        }
        return !detailValues.isEmpty()
                && noneContainsIgnoreCase(sub ? facets.knownSubcategoryDetailValues(id) : facets.knownCategoryDetailValues(id), detailValues);
    }

    /** exact 면 (대소문자 없이) 같은 값이 하나도 없다, 아니면 앞부분 — 필터 키 경로는 정확히 같음 · EXISTS 경로는 앞부분(검색과 같은 뜻). 목록을 모르면 false. */
    // [JA] exact なら(大文字小文字なしで)同じ値が一つもない、そうでなければ前方 — フィルタキー経路は完全一致 · EXISTS 経路は前方(検索と同じ意味)。一覧を知らなければ false。
    static boolean noneMatchIgnoreCase(List<String> known, List<String> values, boolean exact) {
        if (!exact) {
            return noneStartsWithIgnoreCase(known, values);
        }
        if (known == null) {
            return false;
        }
        java.util.Set<String> lower = new java.util.HashSet<>();
        for (String v : known) {
            if (v != null) {
                lower.add(v.toLowerCase(java.util.Locale.ROOT));
            }
        }
        for (String v : values) {
            if (lower.contains(v.toLowerCase(java.util.Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    /** 알려진 값 목록이 있고, 그 어느 것도 고른 앞부분 중 하나로 (대소문자 없이) 시작하지 않는다. 목록을 모르면 false. */
    // [JA] 既知の値一覧があり、そのどれも選んだ前方部分のどれかで(大文字小文字なしで)始まらない。一覧を知らなければ false。
    static boolean noneStartsWithIgnoreCase(List<String> known, List<String> prefixes) {
        if (known == null) {
            return false;
        }
        for (String v : known) {
            if (v == null) {
                continue;
            }
            String lv = v.toLowerCase(java.util.Locale.ROOT);
            for (String p : prefixes) {
                if (lv.startsWith(p.toLowerCase(java.util.Locale.ROOT))) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 알려진 값 목록이 있고, 그 어느 것도 고른 값 중 하나를 (대소문자 없이) 품지 않는다. 목록을 모르면 false. */
    // [JA] 既知の値一覧があり、そのどれも選んだ値のどれかを(大文字小文字なしで)含まない。一覧を知らなければ false。
    static boolean noneContainsIgnoreCase(List<String> known, List<String> needles) {
        if (known == null) {
            return false;
        }
        for (String v : known) {
            if (v == null) {
                continue;
            }
            String lv = v.toLowerCase(java.util.Locale.ROOT);
            for (String n : needles) {
                if (lv.contains(n.toLowerCase(java.util.Locale.ROOT))) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 어떤 값도 들 수 없는 가격 범위 — 하한 > 상한, 또는 상한 < 0. */
    // [JA] どんな値も入りえない価格範囲 — 下限 > 上限、または上限 < 0。
    static boolean emptyPriceRange(SearchParamsRequest params) {
        java.math.BigDecimal low = params.getLowPrice();
        java.math.BigDecimal high = params.getHighPrice();
        return high != null && (high.signum() < 0 || (low != null && low.compareTo(high) > 0));
    }

    /** 아무 상품의 색도 아닌 값 — 계열을 골랐는데 그 계열의 색이 하나도 없을 때. 빈 목록이면 '조건 없음' 으로 뒤집혀 모든 상품이 나온다. [JA] どの商品の色でもない値 — 系統を選んだのにその系統の色が一つもないとき。空のリストだと「条件なし」に裏返り全商品が出る。 */
    private static final List<String> NO_SUCH_COLOR = List.of("(none)");

    /** 고른 색 — 직접 고른 값 + 펼친 계열({@link ColorFamilies}). 둘 다 없으면 빈 목록. [JA] 選んだ色 — 直接の値 + 広げた系統。 */
    public static List<String> colorValues(SearchParamsRequest params) {
        List<String> chosen = filterValues(params.getColor());
        List<String> family = familyColors(params);
        if (family.isEmpty()) {
            return chosen;
        }
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>(chosen);
        all.addAll(family);
        return List.copyOf(all);
    }

    private static List<String> familyColors(SearchParamsRequest params) {
        if (filterValues(params.getColorFamily()).isEmpty()) {
            return List.of();
        }
        if (params.familyColors() == null) {
            throw new IllegalStateException("colorFamily 를 펼치지 않고 검색했다(ColorFamilies.expand)");
        }
        return params.familyColors().isEmpty() ? NO_SUCH_COLOR : params.familyColors();
    }

    /** 색 계열 펼치기 — 단위 시험은 package-private 로 넣는다. [JA] 色の系統を広げる。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    ColorFamilies colorFamilies;

    private void expandColorFamily(SearchParamsRequest params) {
        if (colorFamilies != null) {
            colorFamilies.expand(params);
        }
    }

    private static boolean hasSkuFilter(SearchParamsRequest params) {
        return params.getLowPrice() != null
                || params.getHighPrice() != null
                || !filterValues(params.getSize()).isEmpty()
                || !colorValues(params).isEmpty();
    }

    /** 다중 선택 필터 하나에 받는 값의 상한 · 값 하나의 길이 상한. */
    // [JA] 複数選択フィルタ一つで受け取る値の上限・値一つの長さの上限。
    static final int MAX_FILTER_VALUES = 20;
    static final int MAX_FILTER_VALUE_LENGTH = 100;

    /**
     * 화면이 보내는 다중 선택 값({@code ^Red|^Blue} — browse.jsx 의 createRegex)을 <b>글자 그대로의 값 목록</b>으로 푼다.
     * 앞의 {@code ^} 를 떼고 {@code |} 로 나눈다. 정규식으로 읽지 않는다.
     *
     * <p>이 문자열을 그대로 쓰지 않는 까닭:
     * <ul>
     *   <li>SQL {@code ~*} 의 <b>정규식</b>으로 쓰면 익명 요청이 정규식을 고른다 — {@code size=(} 는
     *       "invalid regular expression" 500, 역참조 · 중첩 반복은 그 SKU 표 전체에 대한 비싼 매칭이다</li>
     *   <li>LIKE {@code '%^Nike|^Adidas%'} 로 쓰면 {@code ^} · {@code |} 를 글자로 찾아 화면에서 고른 필터가 언제나 0건이다</li>
     * </ul>
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue} — browse.jsx の createRegex)を<b>文字どおりの値リスト</b>にする。
     * 先頭の {@code ^} を外して {@code |} で分ける。正規表現としては読まない。
     * <p>[JA] 🐛 以前はこの文字列をそのまま使っていた:
     * <ul>
     *   <li>サイズ · 色は SQL {@code ~*} の<b>正規表現</b>になった — 匿名リクエストが正規表現を選べる。{@code size=(} は
     *       "invalid regular expression" の 500、後方参照 · 入れ子の繰り返しはその SKU 表全体に対する高コストなマッチングだった</li>
     *   <li>ブランド · スタイル · 素材 · 性別は LIKE {@code '%^Nike|^Adidas%'} になった — {@code ^} · {@code |} を文字として探すので
     *       <b>画面で選んだフィルターが一度も合わなかった</b>(常に 0 件)</li>
     * </ul>
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
     *
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。そのまま SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)にしない。
     */
    public static List<String> filterValues(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        java.util.LinkedHashSet<String> values = new java.util.LinkedHashSet<>();
        for (String part : raw.split("\\|")) {
            String v = part.strip();
            while (v.startsWith("^")) {
                v = v.substring(1).strip();
            }
            if (!v.isEmpty() && v.length() <= MAX_FILTER_VALUE_LENGTH) {
                values.add(v);
            }
            if (values.size() >= MAX_FILTER_VALUES) {
                break;
            }
        }
        return List.copyOf(values);
    }

    /** LIKE 의 {@code %} · {@code _} · 이스케이프 문자를 글자로 — 값 안의 {@code _} 가 "아무 한 글자" 가 되지 않게. [JA] LIKE の {@code %} · {@code _} · エスケープ文字を文字として — 値の中の {@code _} が「任意の一文字」にならないように。 */
    public static String likeLiteral(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    /**
     * 상품 이름에 검색어가 들어 있는가 — 양쪽을 DB 함수 {@code product.search_key}(NFKC + 소문자, catalog V23)로 맞춰 비교한다.
     * 그 식 인덱스(idx_product_name_search_key_trgm)를 쓴다. 검색어의 {@code %} · {@code _} 는 글자로({@code %} 하나가 전부를 맞히지 않게).
     * [JA] 商品名に検索語が含まれるか — 両側を product.search_key(NFKC + 小文字)で揃えて比較する(式インデックスを使う)。
     */
    static com.querydsl.core.types.Predicate nameMatches(com.querydsl.core.types.dsl.StringPath name, String search) {
        return com.querydsl.core.types.dsl.Expressions.booleanTemplate(
                "search_key({0}) like concat('%', search_key({1}), '%') escape '!'",
                name, likeLiteral(search));
    }

    /**
     * 이름 · 한국어 별칭 · 일본어 별칭 중 하나에 검색어가 들어 있는가(catalog V27, docs/105 §16) — 셋 모두 같은 search_key 비교라
     * 각자의 식 인덱스(별칭 둘은 부분 인덱스)를 BitmapOr 로 함께 쓴다. 별칭이 없는(NULL) 상품은 이름으로만 맞는다.
     * 부분 인덱스의 조건(name_ko IS NOT NULL)은 플래너가 STRICT 인 LIKE · search_key 에서 스스로 증명한다(SearchNameI18nTest 의 계획).
     * [JA] 名前 · 韓国語の別名 · 日本語の別名のどれかに検索語が含まれるか — それぞれの式インデックスを BitmapOr で使う。
     */
    static com.querydsl.core.types.Predicate nameMatchesAnyLocale(QProduct product, String search) {
        return com.querydsl.core.types.dsl.Expressions.anyOf(
                (com.querydsl.core.types.dsl.BooleanExpression) nameMatches(product.name, search),
                (com.querydsl.core.types.dsl.BooleanExpression) nameMatches(product.nameKo, search),
                (com.querydsl.core.types.dsl.BooleanExpression) nameMatches(product.nameJa, search));
    }

    /**
     * 이름 · 별칭의 2글자 조각 배열(catalog V29 {@code name_ngrams})이 검색어의 조각을 모두 가졌는가 — {@code idx_product_name_ngrams}(GIN).
     * [JA] 名前 · 別名の 2 文字断片配列が検索語の断片をすべて持つか。
     */
    /**
     * 필터 키 검색(V31)을 켰는가 — {@code catalog.search.filter-keys}(CATALOG_SEARCH_FILTER_KEYS, 기본 false). 있는 상품을 ops/69 filterkeys
     * 로 다 채운 뒤 켠다 — 먼저 켜면 빈 칸(NULL) 상품이 색상 · 사이즈 필터 검색에서 빠진다.
     * [JA] フィルターキー検索を有効にしたか。既存商品を ops/69 filterkeys で埋めてから有効にする。
     */
    @org.springframework.beans.factory.annotation.Value("${catalog.search.filter-keys:false}")
    boolean filterKeys;

    /**
     * 가격 범위 칸 검색(V34)을 켰는가 — {@code catalog.search.price-range}(CATALOG_SEARCH_PRICE_RANGE, 기본 false). 있는 상품을
     * ops/69 pricerange 로 다 채운 뒤 켠다 — 먼저 켜면 빈 칸(NULL) 상품이 가격 필터 검색에서 빠진다.
     * [JA] 価格範囲の列による検索を有効にしたか。既存商品を ops/69 pricerange で埋めてから有効にする。
     */
    @org.springframework.beans.factory.annotation.Value("${catalog.search.price-range:false}")
    boolean priceRange;

    /**
     * 가격 조건을 두 칸(V34 {@code min_price} · {@code max_price} — 기획전 없는 화면 가격의 최저 · 최고)으로 먼저 좁히는 조건. 끄거나 가격이
     * 없으면 null. 좁히기만 한다 — 맞는 상품을 빼지 않는다(정확한 판정은 {@link #skuFilter} 의 EXISTS).
     * <ul>
     *   <li>하한: {@code max_price ≥ 하한} — 기획전은 값을 내리기만 하므로 기획전이 걸린 상품에도 참인 위 경계다.</li>
     *   <li>상한: {@code min_price ≤ 상한} — 기획전이 걸린 상품은 칸보다 싸게 보일 수 있어 그 상품(상품 지정 id · 카테고리 지정)은 이 조건에서
     *       뺀다. 고른 카테고리 전체에 기획전이 걸렸으면 상한 좁히기를 하지 않는다.</li>
     * </ul>
     * [JA] 価格条件を 2 列で先に絞る。下限は max_price ≥ 下限(企画展は値を下げるだけ)、上限は min_price ≤ 上限 — 企画展の商品はこの条件から外す。
     */
    com.querydsl.core.types.Predicate priceRangeFilter(QProduct product, SearchParamsRequest params, Long categoryId) {
        java.math.BigDecimal low = params.getLowPrice();
        java.math.BigDecimal high = params.getHighPrice();
        if (!priceRange || (low == null && high == null)) {
            return null;
        }
        BooleanBuilder range = new BooleanBuilder();
        if (low != null) {
            range.and(product.maxPrice.goe(low));
        }
        if (high != null) {
            EventPricing.Rules rules = eventPricing.rules();
            if (rules == null || rules.isEmpty()) {
                range.and(product.minPrice.loe(high));
            } else if (categoryId == null || !rules.categories().containsKey(categoryId)) {
                BooleanBuilder below = new BooleanBuilder(product.minPrice.loe(high));
                if (!rules.products().isEmpty()) {
                    below.or(product.productId.in(rules.products().keySet()));
                }
                if (categoryId == null && !rules.categories().isEmpty()) {
                    below.or(product.category.categoryId.in(rules.categories().keySet()));
                }
                range.and(below);
            }
        }
        return range.getValue();
    }

    /** 필터 키 구분자 — chr(31)(SearchKeyFunctionContributor 의 filter_keys_any). */
    // [JA] フィルタキーの区切り — chr(31)(SearchKeyFunctionContributor の filter_keys_any)。
    static final String FILTER_KEY_SEPARATOR = "\u001F";

    /**
     * 고른 색상 · 사이즈의 필터 키(V31) — 둘 다면 같은 SKU 의 짝('cs:색상|사이즈' — 고른 것의 모든 짝), 하나면 그 키. 없으면 null.
     * 값은 소문자(키도 소문자) · 메뉴 값과 같음.
     * [JA] 選んだ色 · サイズのフィルターキー — 両方なら同じ SKU の組(すべての組)、片方ならそのキー。
     */
    static List<String> filterKeysOf(SearchParamsRequest params) {
        List<String> colors = colorValues(params).stream().map(v -> v.toLowerCase(java.util.Locale.ROOT)).toList();
        List<String> sizes = filterValues(params.getSize()).stream().map(v -> v.toLowerCase(java.util.Locale.ROOT)).toList();
        if (!colors.isEmpty() && !sizes.isEmpty()) {
            List<String> pairs = new java.util.ArrayList<>();
            for (String c : colors) {
                for (String z : sizes) {
                    pairs.add("cs:" + c + "|" + z);
                }
            }
            return pairs;
        }
        if (!colors.isEmpty()) {
            return colors.stream().map(c -> "c:" + c).toList();
        }
        if (!sizes.isEmpty()) {
            return sizes.stream().map(z -> "s:" + z).toList();
        }
        return null;
    }

    /** 고른 상세(스타일 · 소재 · 성별)의 필터 키(V32) — 'd:항목=값' 소문자, 항목끼리 OR 라 한 목록. 없으면 null. */
    // [JA] 選んだ詳細(スタイル · 素材 · 性別)のフィルタキー(V32) — 'd:項目=値' 小文字、項目同士は OR なので一つの一覧。なければ null。
    static List<String> detailFilterKeysOf(SearchParamsRequest params) {
        List<String> keys = new java.util.ArrayList<>();
        for (String[] group : detailGroups(params)) {
            for (String v : filterValues(group[1])) {
                keys.add("d:" + group[0].toLowerCase(java.util.Locale.ROOT) + "=" + v.toLowerCase(java.util.Locale.ROOT));
            }
        }
        return keys.isEmpty() ? null : keys;
    }

    static com.querydsl.core.types.Predicate filterKeysMatch(QProduct product, List<String> keys) {
        return com.querydsl.core.types.dsl.Expressions.booleanTemplate("filter_keys_any({0}, {1})", product.filterKeys,
                String.join(FILTER_KEY_SEPARATOR, keys));
    }

    static com.querydsl.core.types.Predicate nameNgramsMatch(QProduct product, String search) {
        return com.querydsl.core.types.dsl.Expressions.booleanTemplate("name_ngrams_match({0}, {1})", product.nameNgrams, search);
    }

    /**
     * 2글자 조각 검색(V29)을 켰는가 — {@code catalog.search.name-ngrams}(CATALOG_SEARCH_NAME_NGRAMS, 기본 false). 있는 상품을
     * ops/69 ngrams 로 다 채운 뒤에만 켠다(빈 칸 상품은 빠진다). 테스트 주입을 위해 package-private.
     * [JA] 2 文字断片検索を有効にしたか — 既存商品を ops/69 ngrams で埋めた後だけ有効にする(NULL の商品は漏れる)。
     */
    @org.springframework.beans.factory.annotation.Value("${catalog.search.name-ngrams:false}")
    boolean nameNgrams;

    /** 정규화 뒤 글자 · 숫자가 둘 이상 이어진 곳이 있는가 — 2글자 조각이 검색어를 거를 수 있다(한 글자뿐이면 조각이 공백 섞인 것뿐). */
    // [JA] 正規化後に文字 · 数字が 2 つ以上続く箇所があるか — 2 文字断片で検索語を絞れる(1 文字だけなら断片は空白混じりのものだけ)。
    static boolean hasBigram(String term) {
        return longestLetterRun(term) >= 2;
    }

    private static int longestLetterRun(String term) {
        if (term == null) {
            return 0;
        }
        String key = java.text.Normalizer.normalize(term, java.text.Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT).trim();
        int run = 0;
        int best = 0;
        for (int i = 0; i < key.length(); ) {
            int cp = key.codePointAt(i);
            run = Character.isLetterOrDigit(cp) ? run + 1 : 0;
            best = Math.max(best, run);
            i += Character.charCount(cp);
        }
        return best;
    }

    /** 브랜드 — 대소문자 없는 앞부분 일치 중 하나(lower(brand) LIKE '값%' ESCAPE '!' — V28 인덱스가 범위로 읽는다). 값이 없으면 null. */
    // [JA] ブランド — 大文字小文字なしの前方一致のどれか(lower(brand) LIKE '値%' ESCAPE '!' — V28 索引が範囲で読む)。値がなければ null。
    static com.querydsl.core.types.Predicate brandStartsWithAny(com.querydsl.core.types.dsl.StringPath path, List<String> values) {
        if (values.isEmpty()) {
            return null;
        }
        BooleanBuilder any = new BooleanBuilder();
        for (String v : values) {
            any.or(path.lower().like(likeLiteral(v.toLowerCase(java.util.Locale.ROOT)) + "%", '!'));
        }
        return any;
    }

    /** 스타일 · 소재 · 성별 중 하나라도 값이 있는가 — {@link #buildSearchPredicate} 의 5번 조건이 생기는가와 같다. */
    // [JA] スタイル・素材・性別のどれか一つでも値があるか — {@link #buildSearchPredicate} の 5 番の条件ができるかと同じ。
    /** 상세 메뉴 셋 — 요청 파라미터 → product_details.name(ProductDetailsRepository.MENU_NAMES 와 같은 이름). */
    // [JA] 詳細メニュー 3 つ — リクエストパラメータ → product_details.name(ProductDetailsRepository.MENU_NAMES と同じ名前)。
    private static String[][] detailGroups(SearchParamsRequest params) {
        return new String[][] { { "Style", params.getStyle() }, { "Material", params.getMaterial() }, { "Gender", params.getGender() } };
    }

    /**
     * 상세(스타일 · 소재 · 성별) 필터 — 그 <b>항목</b>의 값이 고른 값 중 하나와 (대소문자 없이) <b>같은</b> 상세 줄이 있는 상품(EXISTS).
     * 항목끼리는 OR. 값이 없으면 null.
     *
     * <p>항목 이름을 보고 같음으로 비교한다 — 부분 일치({@code ILIKE '%값%'})면 성별 {@code Men} 이 {@code Women} 과 스펙의 다른 줄
     * ('… for men')에도 맞는다. JOIN 이 아니라 EXISTS 라 상품이 상세 줄 수만큼 불지 않아 DISTINCT 가 필요 없다.
     * 메뉴의 값은 정확한 값(GenderFilter 의 Men · Women · Unisex, 스타일 · 소재는 details_cache)이다.
     * [JA] 詳細フィルター — その項目の値が選んだ値のどれかと(大小文字なしで)等しい行がある商品。部分一致にすると
     *      Men が Women にも一致する。
     */
    static com.querydsl.core.types.Predicate detailsFilter(QProduct product, SearchParamsRequest params) {
        BooleanBuilder any = new BooleanBuilder();
        for (String[] group : detailGroups(params)) {
            List<String> values = filterValues(group[1]).stream().map(v -> v.toLowerCase(java.util.Locale.ROOT)).toList();
            if (values.isEmpty()) {
                continue;
            }
            QProductDetails d = new QProductDetails("filterDetail");
            any.or(JPAExpressions.selectOne().from(d)
                    .where(d.product.productId.eq(product.productId)
                            .and(d.name.eq(group[0]))
                            .and(d.value.lower().in(values)))
                    .exists());
        }
        return any.hasValue() ? any : null;
    }

    static boolean hasDetailsFilter(SearchParamsRequest params) {
        return !filterValues(params.getStyle()).isEmpty()
                || !filterValues(params.getMaterial()).isEmpty()
                || !filterValues(params.getGender()).isEmpty();
    }

    /** category 파라미터가 숫자 id면 Long으로, 이름이거나 비어있으면 null을 반환한다(이름 검색은 별도 경로). */
    // [JA] category パラメータが数値 id なら Long で、名前か空なら null を返す(名前検索は別経路)。
    public static Long parseCategoryId(String category) {
        if (category == null || category.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(category.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    
    // 페이지 크기 상한: 무제한 pageSize로 인한 대량 조회/deep pagination(DoS) 방지.
    // [JA] ページサイズの上限: 無制限の pageSize による大量照会/deep pagination(DoS)を防ぐ。
    private static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_PAGE_SIZE = 20;

    /**
     * ES 검색 경로(docs/112) — 상품 번호 한 쪽을 ES 에서({@link com.project.catalog_service.search.EsCatalogSearch}), 카드는 그 번호로
     * PostgreSQL 기본 키 한 쪽(쪽 크기 + 1). <b>캐시하지 않는다</b>(색인 지연이 목표 안이면 60분 캐시가 신선도를 더 해친다 — 앞단 30초는 그대로).
     * 격벽 · 시간 상한 트랜잭션 밖(DB 를 쥐는 것은 기본 키 읽기 하나뿐).
     *
     * @return 결과, 또는 이 검색을 ES 가 맡지 못했으면 null — 부르는 쪽이 PostgreSQL 경로({@link #searchProducts})로 한다(폴백: ES 없음 ·
     *         색인 없음 · 시간 초과 · 서킷 열림 · 결과 창 10,000 넘는 깊은 쪽). 폴백 수는 {@value #ES_FALLBACK_METRIC}{reason}.
     *         [JA] ES 検索経路 — 商品番号の一ページを ES で、カードはその番号で PostgreSQL の主キー読み。キャッシュしない。ES が担えなければ
     *         null(呼び出し側が PostgreSQL 経路へ)。
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public SearchResultDto searchViaEs(SearchParamsRequest params) {
        if (esCatalogSearch == null) {
            return null;
        }
        expandColorFamily(params);
        int safePage = Math.max(1, params.getPage()) - 1;
        int safeSize = params.getPageSize() <= 0 ? DEFAULT_PAGE_SIZE : Math.min(params.getPageSize(), MAX_PAGE_SIZE);
        Pageable pageRequest = createPageRequest(safePage, safeSize);
        com.project.catalog_service.search.EsCatalogSearch.PageIds ids;
        try {
            ids = esCatalogSearch.page(params, (int) Math.min(pageRequest.getOffset(), Integer.MAX_VALUE), safeSize);
        } catch (com.project.catalog_service.search.EsCatalogSearch.TooDeep e) {
            esFallback("deep");
            return null;
        } catch (io.github.resilience4j.circuitbreaker.CallNotPermittedException e) {
            esFallback("circuit_open");
            return null;
        } catch (RuntimeException e) {
            esFallback("error");
            log.warn("ES 검색 실패 — 이 요청은 PostgreSQL 경로로 ({})", rootName(e));
            return null;
        }
        return hydrateTx.execute(status -> {
            List<Product> products = productsInOrder(ids.ids());
            long total = pageRequest.getOffset() + products.size() + (ids.more() ? 1 : 0);
            List<ProductDto> content = eventPricing.apply(products.stream().map(ProductMapper::toDto).collect(Collectors.toList()));
            SearchResultDto.SearchResultDtoBuilder result = SearchResultDto.builder()
                    .product(new PageImpl<>(content, pageRequest, total))
                    .totalProducts((int) Math.min(total, Integer.MAX_VALUE));
            return menuShell(result, params.isIncludeFilters()).build();
        });
    }

    /** ES 경로를 맡지 못해 PostgreSQL 로 간 요청 — 경보 CatalogSearchEsFallback. */
    // [JA] ES 経路を引き受けられず PostgreSQL へ行ったリクエスト — 警報 CatalogSearchEsFallback。
    public static final String ES_FALLBACK_METRIC = "catalog.search.es.fallback";

    /** 기동 때 0 으로 — 첫 폴백에 생기면 increase() 가 0 으로 본다(B-101). */
    // [JA] 起動時に 0 で — 最初のフォールバックで生まれると increase() が 0 と見る(B-101)。
    @jakarta.annotation.PostConstruct
    void registerAlertCounters() {
        for (String reason : new String[] { "error", "circuit_open", "deep" }) {
            io.micrometer.core.instrument.Metrics.counter(ES_FALLBACK_METRIC, "reason", reason);
        }
        for (String reason : new String[] { TIMED_OUT_SHORT_TERM, TIMED_OUT_TOO_SLOW }) {
            io.micrometer.core.instrument.Metrics.counter(TIMED_OUT_METRIC, "reason", reason);
        }
    }

    private void esFallback(String reason) {
        io.micrometer.core.instrument.Metrics.counter(ES_FALLBACK_METRIC, "reason", reason).increment();
    }

    private static String rootName(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getClass().getSimpleName();
    }

    /** 번호 순서대로 상품(삭제 · 없는 것은 빠진다 — 색인이 몇 초 늦은 사이). */
    // [JA] 番号順の商品(削除 · 存在しないものは抜ける — 索引が数秒遅れる間)。
    private List<Product> productsInOrder(List<Long> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        QProduct product = QProduct.product;
        java.util.Map<Long, Product> byId = queryFactory.selectFrom(product).where(product.productId.in(ids)).fetch().stream()
                .collect(Collectors.toMap(Product::getProductId, java.util.function.Function.identity(), (a, b) -> a));
        return ids.stream().map(byId::get).filter(java.util.Objects::nonNull).collect(Collectors.toList());
    }

    /** search.engine=es 일 때만 있는 ES 검색(docs/112). 시험 주입을 위해 package-private. */
    // [JA] search.engine=es のときだけある ES 検索(docs/112)。試験の注入のため package-private。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.project.catalog_service.search.EsCatalogSearch esCatalogSearch;

    /** ES 경로의 카드 읽기 — 읽기 전용 · 짧은 상한(기본 키 한 쪽). 관리자가 없으면(단위 시험) 트랜잭션 없이. */
    // [JA] ES 経路のカード読み — 読み取り専用 · 短い上限(主キー 1 ページ)。マネージャーがなければ(単体試験)トランザクションなし。
    private org.springframework.transaction.support.TransactionOperations hydrateTx =
            org.springframework.transaction.support.TransactionOperations.withoutTransaction();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        org.springframework.transaction.support.TransactionTemplate t =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        t.setReadOnly(true);
        t.setTimeout(5);
        t.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.hydrateTx = t;
    }

    /**
     * PostgreSQL 검색 경로.
     *
     * @param engine 캐시 키의 일부(docs/74). ES 경로({@link #searchViaEs})는 캐시하지 않으므로 여기 오는 것은 PostgreSQL 결과다 —
     *               ES 로 골랐다가 폴백한 요청도 이 경로 · 같은 캐시를 쓴다(부르는 쪽이 {@code POSTGRES} 를 넘긴다).
     *               [JA] キャッシュキーの一部。ES 経路はキャッシュしないので、ここに来るのは PostgreSQL の結果。
     *
     * <p>{@code sync = true} — 만료 순간 같은 검색을 파드마다 한 번만 계산한다({@code SingleFlightCache}) — 한꺼번에 채워진
     * 키가 같은 초에 만료돼도 키마다 들어온 요청이 모두 DB 에서 다시 계산하지 않는다(docs/83 §5).
     *
     * <p>트랜잭션(= 커넥션)은 여기서 열지 않는다({@code NOT_SUPPORTED}) — 캐시를 본 뒤 {@link SearchBulkhead} 가 자리를 얻고 나서 연다
     * (읽기 전용 · 시간 상한 {@code catalog.search.query-timeout-seconds}) — 필터 검색이 커넥션을 쥔 채 자리를 기다리면 풀이 차서
     * home · 상품까지 5xx 가 된다. [JA] トランザクション(接続)はここでは開かない — 隔壁が席を得てから開く。
     */
    @Cacheable(value = "search_cache", cacheManager = "redisCacheManager", sync = true)
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public SearchResultDto searchProducts(SearchParamsRequest params, SearchEngine engine) {
        return postgresPath(params);
    }

    /**
     * PostgreSQL 검색 경로 그대로, 결과 캐시만 거치지 않는다 — 기동 때 데우기({@link SearchWarmup})가 쓴다. 캐시가 답하면 DB · JIT · 커넥션이
     * 데워지지 않고, 데우기의 결과가 손님 캐시에 들어가지도 않게. 격벽 · 시간 상한 · 짧은 검색어 규칙은 같다.
     * [JA] PostgreSQL 経路そのまま、結果キャッシュだけ通さない — 起動時のウォームアップが使う。
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public SearchResultDto searchUncached(SearchParamsRequest params) {
        return postgresPath(params);
    }

    /** 두 진입점(캐시 · 캐시 없음)의 같은 몸통 — 트랜잭션 주석 없는 private(자기 호출로 프록시를 지나지 않는다, B-108). */
    // [JA] 2 つの入口(キャッシュ · キャッシュなし)の同じ本体 — トランザクション注釈のない private(自己呼び出しでプロキシを通らない、B-108)。
    private SearchResultDto postgresPath(SearchParamsRequest params) {
        expandColorFamily(params);
        // 2글자 조각(V29)을 켜면 두 글자 말은 인덱스로 찾는다 — 짧은 상한은 한 글자짜리만.
        // [JA] 2 文字断片を有効にすると 2 文字の語は索引で引ける — 短い上限は 1 文字の語だけ。
        boolean shortTerm = hasSearchTerm(params) && shortNameTerm(params.getSearch())
                && !(nameNgrams && hasBigram(params.getSearch()));
        if (shortTerm) {
            // 짧은 검색어의 LIKE 는 trigram 인덱스를 못 써 상품을 끝까지 훑는다 — 짧은 시간 상한, 넘으면 503 대신 '더 길게'(컨트롤러).
            // 예외는 캐시되지 않는다(@Cacheable sync) — 빈 결과가 60분 남지 않는다.
            // [JA] 短い検索語は trigram 索引が使えず全件を走査する — 短い時間上限、超えたら 503 ではなく「もっと長く」(コントローラー)。
            try {
                return searchBulkhead.runShortTerm(hasSkuFilter(params), () -> search(params));
            } catch (RuntimeException e) {
                if (com.project.catalog_service.controller.SearchController.isQueryTimeout(e)) {
                    throw new ShortTermTimeout(e);
                }
                throw e;
            }
        }
        return searchBulkhead.run(hasSkuFilter(params), () -> search(params));
    }

    /** 짧은 이름 검색어가 짧은 시간 상한을 넘었다 — SearchController 가 200 · 빈 결과 · {@code searchTimedOut} 으로 답한다. [JA] 短い名前検索語が短い時間上限を超えた — SearchController が 200 · 空の結果 · {@code searchTimedOut} で答える。 */
    public static class ShortTermTimeout extends RuntimeException {
        public ShortTermTimeout(Throwable cause) {
            super("short name search timed out", cause, false, false);
        }
    }

    /**
     * 이름 검색어가 trigram 인덱스를 쓰지 못하는가 — 비교와 같은 정규화(NFKC + 소문자, {@code product.search_key}) 뒤 글자 · 숫자가
     * 세 개 이상 이어진 곳이 하나도 없으면 그렇다. pg_trgm 은 LIKE 의 {@code %…%} 에서 세 글자 묶음만 꺼내므로 {@code 財布} · {@code ab} ·
     * {@code a b c} 는 인덱스가 아무것도 거르지 못한다(큰 카탈로그에서 표 전체를 훑는다).
     * [JA] 名前検索語が trigram 索引を使えないか — 正規化(NFKC + 小文字)の後、文字 · 数字が三つ以上続く所が一つもなければそう。
     */
    public static boolean shortNameTerm(String term) {
        if (term == null) {
            return false;
        }
        String key = java.text.Normalizer.normalize(term, java.text.Normalizer.Form.NFKC).toLowerCase(java.util.Locale.ROOT).trim();
        if (key.isEmpty()) {
            return false;
        }
        int run = 0;
        for (int i = 0; i < key.length(); ) {
            int cp = key.codePointAt(i);
            run = Character.isLetterOrDigit(cp) ? run + 1 : 0;
            if (run >= 3) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    /**
     * 짧은 이름 검색어가 시간 상한을 넘었을 때의 답 — 상품 없음 · {@code searchTimedOut=true}, 첫 쪽이면 옆 메뉴의 카테고리는 그대로(화면이
     * 첫 쪽의 것으로 그린다). 캐시하지 않는다. [JA] 短い名前検索語が上限を超えたときの答え — 商品なし · searchTimedOut、キャッシュしない。
     */
    @Transactional(readOnly = true)
    public SearchResultDto shortTermTimedOut(SearchParamsRequest params) {
        return timedOutResult(params, TIMED_OUT_SHORT_TERM);
    }

    /**
     * 검색 질의가 시간 상한(기본 5초)을 넘었을 때의 답 — 503 오류 화면 대신 200 · 상품 없음 · {@code searchTimedOut} · {@code timeoutReason=too_slow}
     * (화면은 '조건이 드물거나 넓어 시간 안에 찾지 못했다 — 가격 범위 · 조건을 바꿔 보세요'). 캐시하지 않는다(예외 길 — @Cacheable 밖).
     * 드문 조건(좁은 가격 띠 · 0건 이름)은 상한에 걸릴 수 있다(docs/111 §3). 실패는 숨기지 않는다: 계수기 {@code catalog_search_timed_out_total{reason}} · 경보 CatalogSearchTimedOut, 매일 시험 · limit-run 은 실패로 센다.
     * [JA] 検索照会が時間上限を超えたときの答え — 503 のエラー画面ではなく 200 · 商品なし · too_slow。キャッシュしない。失敗は計数器 · 警報で見る。
     */
    @Transactional(readOnly = true)
    public SearchResultDto timedOut(SearchParamsRequest params) {
        return timedOutResult(params, TIMED_OUT_TOO_SLOW);
    }

    /** 시간 초과로 찾지 못한 검색 — 경보 CatalogSearchTimedOut(503 이 200 이 되어 SLO 의 5xx 에서 빠진 몫을 여기서 본다). */
    // [JA] 時間超過で見つけられなかった検索 — 警報 CatalogSearchTimedOut(503 が 200 になり SLO の 5xx から抜けた分をここで見る)。
    public static final String TIMED_OUT_METRIC = "catalog.search.timed_out";
    public static final String TIMED_OUT_SHORT_TERM = "short_term";
    public static final String TIMED_OUT_TOO_SLOW = "too_slow";

    private SearchResultDto timedOutResult(SearchParamsRequest params, String reason) {
        io.micrometer.core.instrument.Metrics.counter(TIMED_OUT_METRIC, "reason", reason).increment();
        int safePage = Math.max(1, params.getPage()) - 1;
        int safeSize = params.getPageSize() <= 0 ? DEFAULT_PAGE_SIZE : Math.min(params.getPageSize(), MAX_PAGE_SIZE);
        boolean menus = params.isIncludeFilters();
        return SearchResultDto.builder()
                .product(new PageImpl<>(List.of(), createPageRequest(safePage, safeSize), 0))
                .totalProducts(0)
                .searchTimedOut(true)
                .timeoutReason(reason)
                .categories(menus ? categoryRepository.findAll().stream().map(CategoryMapper::toDto).collect(Collectors.toList()) : List.of())
                .subCategories(menus ? subCategoryRepository.findAll().stream().map(SubcategoryMapper::toDto).collect(Collectors.toList()) : List.of())
                .colors(List.of()).sizes(List.of()).details(List.of()).brandsDB(List.of())
                .build();
    }

    private static boolean hasSearchTerm(SearchParamsRequest params) {
        return params.getSearch() != null && !params.getSearch().isEmpty();
    }

    private SearchResultDto search(SearchParamsRequest params) {
        // category는 숫자 id 또는 이름(name)일 수 있다. 숫자가 아니면 id로 파싱하지 않고 null 처리
        // (Long.parseLong 을 그대로 부르면 이름 검색이 NumberFormatException → 500 이 된다).
        // [JA] category は数字 id か名前。数字でなければ id として解析せず null(Long.parseLong をそのまま呼ぶと名前検索が NumberFormatException → 500)。
        Long categoryId = parseCategoryId(params.getCategory());
        // 이름으로 받은 카테고리는 번호로 — 모르는 이름이면 DB 에 묻지 않고 0건(아래 emptyResult).
        //    0건인 이름 비교(예: category=%)를 DB 로 보내면 목록 질의가 상품을 최신순으로 끝까지 훑어(5초 상한) 검색 격벽 한 자리를 쥔다
        //    — 필터 메뉴(SearchFilterFacets.attach)도 같은 판정을 쓴다. 이름 표를 읽지 못했으면(판정 못 함) 이름 비교로 간다.
        // [JA] 名前で受けたカテゴリは番号に — 知らない名前なら DB に聞かず 0 件(0 件の名前比較は商品を最後まで走査して 503 になる)。
        boolean unknownCategoryName = false;
        String rawCategory = params.getCategory() == null ? "" : params.getCategory().trim();
        if (categoryId == null && !rawCategory.isEmpty() && facets != null) {
            categoryId = facets.knownCategoryId(rawCategory);
            unknownCategoryName = categoryId == null && facets.knownCategoryNamesLoaded();
        }

        // 1. SKU(가격·색상·사이즈) 필터를 **건 경우에만** 조건(EXISTS)을 만든다 — null 은 "이 필터를 걸지 않았다"는 뜻이다.
        //    후보 id 를 앱으로 읽어 `in (...)` 에 넣지 않는다 — 큰 카탈로그에서 힙이 모자란다(skuFilter 주석).
        // [JA] 1. SKU(価格・色・サイズ)フィルタを掛けた場合だけ条件(EXISTS)を作る — null は「このフィルタを掛けていない」。
        //     候補 id をアプリに読んで in (...) に入れない — 大きいカタログでヒープが足りない(skuFilter のコメント)。
        com.querydsl.core.types.Predicate skuFilter = skuFilter(params);

        // 2. Querydsl을 사용하여 모든 검색 조건(상품명, 브랜드, 상세 정보, 평점)을 조합하여 최종 상품 목록 조회
        // SKU 조건은 상관 서브쿼리(EXISTS)로 같은 WHERE 에 들어간다.
        // [JA] 2. Querydsl ですべての検索条件(商品名、ブランド、詳細情報、評価)を組み合わせて最終的な商品一覧を照会する。
        //      SKU 条件は相関サブクエリ(EXISTS)として同じ WHERE に入る。
        QProduct product = QProduct.product;
        BooleanBuilder builder = buildSearchPredicate(params, categoryId, skuFilter);

        // 상세(스타일 · 소재 · 성별) 필터는 EXISTS 다(detailsFilter) — 상세 표를 조인하지 않으므로 상품이 상세 줄 수만큼 불지 않고,
        // 어느 질의도 조인 · DISTINCT 가 없다.
        // [JA] 詳細フィルターは EXISTS — 詳細テーブルを結合しないので distinct で畳み直す必要がない。

        // page는 1-기반 입력. 0/음수 입력 시 PageRequest.of(-1,..)가 예외를 던지므로 안전하게 클램프.
        // [JA] page は 1 始まりの入力。0/負の入力だと PageRequest.of(-1,..) が例外を投げるので安全にクランプする。
        int safePage = Math.max(1, params.getPage()) - 1;
        int safeSize = params.getPageSize() <= 0
                ? DEFAULT_PAGE_SIZE
                : Math.min(params.getPageSize(), MAX_PAGE_SIZE);
        Pageable pageRequest = createPageRequest(safePage, safeSize);

        /*
         * 개수를 끝까지 세지 않는다 — 한 쪽보다 하나 더 가져와 "더 있는가" 만 본다. 더 있으면 totalProducts = 받은 수 + 1(하한),
         * 없으면 정확한 수. 화면은 이 수를 보여 주지 않고 무한 스크롤의 "더 있는가"(browse.jsx nextPageParam: 받은 수 < total)에만 쓴다.
         *
         * 개수 세기는 조건마다 계획이 달라(가격 필터는 카테고리의 상품마다 EXISTS, 하위 카테고리만 고른 검색은 상품 전체를 상품 번호 순으로
         * 훑어 연결과 맞춰 본다) 어느 조건이 검색 상한(5초) 안에 끝날지 미리 알 수 없다 — 모든 검색에서 세지 않는다.
         * 맞는 것이 아주 드문 조건은 목록도 끝까지 훑는다(상한 5초 → 503).
         * [JA] 件数を最後まで数えない — 1 件多く取って「まだあるか」だけを見る。件数は条件ごとに計画が違い、上限(5 秒)内に終わるか
         *      前もって決められないので、すべての検索で数えない。
         */
        long totalProducts = 0;
        /*
         * 가격 칸이 "4 ~ 0"(하한 > 상한 — 상한 칸의 스피너를 누르면 빈 칸이 0 이 된다)이면 맞는 SKU 가 하나도 없어 목록 질의가
         * 카테고리의 상품을 끝까지 훑는다(상한 5초 → 503). 그런 범위는 DB 에 묻지 않고 0건이다 — 화면은 "조건에 맞는 상품이 없습니다".
         * [JA] 価格の下限 > 上限(「4 ~ 0」)は合う SKU がなく、一覧がカテゴリを最後まで走査して 503 になる。DB に聞かず 0 件。
         */
        //
        // 카테고리를 고른 채 다른 카테고리의 하위를 고르면 두 조건이 AND 로 묶여 맞는 상품이 0 — 목록 질의가 그 카테고리를 끝까지
        // 훑어 5초 상한 503 이 된다(화면은 하위를 누르면 그 상위로 바꾸지만 옛 화면 · 북마크 URL 은 그대로 온다). 이것도 DB 에 묻지 않고 0건이다.
        // [JA] カテゴリを選んだまま別カテゴリのサブカテゴリを選ぶと AND で 0 件確定なのに一覧がカテゴリを最後まで走査して 503 になる。DB に聞かず 0 件。
        boolean emptyResult = unknownCategoryName || emptyPriceRange(params) || subcategoryOutsideCategory(categoryId, params)
                || filterValuesOutsideScope(params, categoryId);

        com.querydsl.jpa.impl.JPAQuery<Product> listQuery = queryFactory.selectFrom(product);
        // 먼저 읽기 — 이름 검색, 또는 (이름 없이) 브랜드 · 상세 필터 검색(probeFilterMatches 주석).
        // [JA] 先読み — 名前検索、または(名前なしで)ブランド · 詳細フィルタ検索(probeFilterMatches の注釈)。
        List<Long> probed = emptyResult ? null
                : hasSearchTerm(params) ? probeNameMatches(builder, indexableNameTerm(params.getSearch()))
                : probesFilterFirst(params) ? probeFilterMatches(builder, params, categoryId)
                : null;
        // 이름 검색인데 먼저 읽기가 상한을 넘었다(맞는 상품이 많다) — 최신순으로 거꾸로 읽다 한 쪽에서 멈추게 한다(withPlanner).
        // [JA] 名前検索なのに先読みが上限を超えた(ヒットが多い) — 新しい順に逆から読み 1 ページで止まるようにする(withPlanner)。
        boolean manyNameMatches = !emptyResult && probed == null && hasSearchTerm(params);
        List<Product> products = emptyResult ? List.of()
                : probed != null ? pageOfProbed(probed, pageRequest)
                : manyNameMatches ? withPlanner(BACKWARD_ONLY, () -> orderedPage(listQuery, builder, pageRequest))
                : orderedPage(listQuery, builder, pageRequest);
        boolean more = products.size() > pageRequest.getPageSize();
        if (more) {
            products = products.subList(0, pageRequest.getPageSize());
        }
        totalProducts = pageRequest.getOffset() + products.size() + (more ? 1 : 0);

        List<ProductDto> pageContent = eventPricing.apply(products.stream()
                .map(ProductMapper::toDto)
                .collect(Collectors.toList()));

        Page<ProductDto> productPage = new PageImpl<>(pageContent, pageRequest, totalProducts);

        /*
         * 3. 필터링 메뉴에 표시할 정보 조회
         *
         * 화면은 첫 페이지의 메뉴만 쓰고 나머지는 버린다(browse.jsx 가 `pages[0]` 에서만 읽는다) —
         * 무한 스크롤의 다음 쪽마다 카테고리 전체(`findAll()`)를 따라 보내지 않도록,
         * 필요 없다고 말한 요청에는 만들지 않는다. 기본값은 true 라 이 값을 모르는
         * 호출부의 동작은 그대로다.
         * <p>[JA] 3. フィルタメニューに表示する情報の照会
         * 🐛 以前は<b>条件なしに毎回</b>この六つをすべて読んでいた。うち二つは `findAll()` — カテゴリ全体とサブカテゴリ全体である。だが画面は最初のページのものだけ使い、残りは捨てる(browse.jsx は `pages[0]` からだけ読む)。
         * 無限スクロールを付けてからこれがより目立った — 2・3・4 ページを受け取るたびに使いもしないカテゴリ全体が付いてきた。商品 20 件を追加で受け取るために、カテゴリ・サブカテゴリ・色・サイズ・詳細・ブランドの六クエリを余分に回していたことになる。
         * 不要と言ったリクエストには作らない。既定値は true なので、この値を知らない呼び出し側の動作はそのままである。
         */
        SearchResultDto.SearchResultDtoBuilder result = SearchResultDto.builder()
                .product(productPage)
                .totalProducts((int) totalProducts);

        // 메뉴 넷(색상 · 사이즈 · 상세 · 브랜드)은 빈 목록으로 두고 SearchFilterFacets.attach 가 채운다 — 캐시된 이 결과에 넣으면
        // 60분 동안 그 메뉴가 그대로고, 계산이 늦으면 검색 전체가 그만큼 늦다.
        // [JA] メニュー四つ(色・サイズ・詳細・ブランド)は空リストにしておき SearchFilterFacets.attach が埋める — キャッシュされるこの結果に入れると
        //      60 分間そのメニューが変わらず、計算が遅れれば検索全体がその分遅れる。
        return menuShell(result, params.isIncludeFilters()).build();
    }

    /**
     * 옆 메뉴의 틀 — 첫 쪽이면 카테고리 · 하위 카테고리, 메뉴 넷(색상 · 사이즈 · 상세 · 브랜드)은 빈 목록으로 두고 {@code SearchFilterFacets.attach}
     * 가 채운다(결과 캐시에 넣으면 60분 동안 그 메뉴가 그대로). 다음 쪽이면 모두 빈 목록.
     * [JA] 横メニューの枠 — 最初のページならカテゴリ · サブカテゴリ、メニュー 4 つ(色 · サイズ · 詳細 · ブランド)は空の一覧にして {@code SearchFilterFacets.attach}
     *      が埋める(結果キャッシュに入れると 60 分間そのメニューのまま)。次のページならすべて空の一覧。
     */
    private SearchResultDto.SearchResultDtoBuilder menuShell(SearchResultDto.SearchResultDtoBuilder result, boolean includeFilters) {
        if (includeFilters) {
            List<CategoryDto> categoryDtos = categoryRepository.findAll().stream().map(CategoryMapper::toDto).collect(Collectors.toList());
            List<SubCategoryDto> subCategoryDtos = subCategoryRepository.findAll().stream().map(SubcategoryMapper::toDto).collect(Collectors.toList());

            result.categories(categoryDtos)
                  .subCategories(subCategoryDtos)
                  .colors(List.of())
                  .sizes(List.of())
                  .details(List.of())
                  .brandsDB(List.of());
        } else {
            // null 이 아니라 빈 목록을 준다. 받는 쪽이 길이를 재거나 순회할 때
            // null 검사를 빠뜨려도 터지지 않는다.
            // [JA] null ではなく空リストを渡す。受け取る側が長さを測ったり回したりするとき、null 検査を忘れても落ちない。
            result.categories(List.of())
                  .subCategories(List.of())
                  .colors(List.of())
                  .sizes(List.of())
                  .details(List.of())
                  .brandsDB(List.of());
        }
        return result;
    }

    /** 평소 목록 질의 — 최신 등록 순 한 쪽 + 다음 쪽 확인 1. */
    // [JA] 通常の一覧クエリ — 新しい登録順の 1 ページ + 次ページ確認 1。
    private List<Product> orderedPage(com.querydsl.jpa.impl.JPAQuery<Product> listQuery, BooleanBuilder builder, Pageable pageRequest) {
        QProduct product = QProduct.product;
        return listQuery
                .where(builder)
                // 순서를 고정한다 — ORDER BY 없이 OFFSET/LIMIT 이면 무한 스크롤의 2페이지가 1페이지와 겹치거나
                //    상품을 건너뛸 수 있다(PostgreSQL 은 순서 없는 결과의 순서를 보장하지 않는다 — 계획 · 갱신에 따라 바뀐다).
                //    최신 등록 순. [JA] 順序を固定する — ORDER BY なしの OFFSET/LIMIT ではページが重複 · 欠落し得る。
                .orderBy(product.productId.desc())
                .offset(pageRequest.getOffset())
                .limit(pageRequest.getPageSize() + 1)
                .fetch();
    }

    /**
     * 맞는 상품이 많은 이름 검색의 목록 — 비트맵 · 표 훑기를 꺼 최신순 거꾸로 읽기(상품 번호 인덱스)만 남긴다.
     * 조건이 둘(이름 trigram · name_ngrams @>)이면 플래너가 선택도를 곱해 맞는 상품을 실제보다 훨씬 적게 보고 거꾸로 읽기 대신
     * 병렬 표 훑기 + 정렬을 고른다(docs/111 §3). 여기는 먼저 읽기가 상한을 넘는다고 <b>확인한</b> 경우만 오므로 표 훑기를 열어 둘 까닭이 없다.
     * [JA] 一致が多い名前検索の一覧 — ビットマップと表走査を切って新しい順の逆順読みだけ。条件が二つだと推定が実際より小さくなり、
     *      並列表走査 + ソートを選ぶ。ここは先読みで上限超えを確かめた場合だけ来るので表走査は要らない。
     */
    private static final String[] BACKWARD_ONLY = { "enable_bitmapscan", "enable_seqscan" };
    /** 이름 검색의 먼저 읽기 — 표 훑기 · 일반 인덱스 훑기를 꺼 trigram 비트맵(이름 · 별칭 셋의 BitmapOr)만 남긴다. */
    // [JA] 名前検索の先読み — テーブル走査 · 通常索引走査を切って trigram ビットマップ(名前 · 別名 3 つの BitmapOr)だけ残す。
    private static final String[] BITMAP_ONLY = { "enable_seqscan", "enable_indexscan" };

    /**
     * 이 트랜잭션에서 {@code action} 동안만 플래너의 길 몇 개를 끈다 — 이름 검색 두 질의가 늘 같은 계획을 쓰게.
     *
     * <p>플래너의 추정이 빗나가는 두 경우:
     * <ul>
     *   <li>맞는 상품이 많은 목록({@code ORDER BY product_id DESC LIMIT}) — trigram 비트맵으로 맞는 상품을 <b>모두</b> 읽고 정렬하면 맞는 줄이
     *       표 전체에 흩어져 블록마다 무작위 읽기가 된다. 거꾸로 읽으면 한 쪽에서 멈춘다. 드문 말이면 거꾸로 읽기가 끝까지 훑지만
     *       그 경우는 먼저 읽기(상한 이하)가 맡아 여기 오지 않는다. → {@link #BACKWARD_ONLY}</li>
     *   <li>먼저 읽기(순서 없는 {@code LIMIT 1001}) — 세 글자 말({@code rpg} · {@code ssd} · {@code hat} …)에 표 훑기나 다른 인덱스 통째 훑기를
     *       고른다. 이름 · 별칭 셋의 비트맵이면 빠르다. 표 훑기만 끄면 다른 인덱스 통째 훑기로 간다 — 둘 다 끈다. → {@link #BITMAP_ONLY}</li>
     * </ul>
     * {@code set_config(…, true)} 는 트랜잭션 안에서만 — 끝에 되돌리고, 실패해도 트랜잭션이 끝나면 사라진다.
     * [JA] このトランザクションで action の間だけプランナーの経路をいくつか切る。一致が多い一覧はビットマップを切って逆順読み、
     *      先読みは表走査 · 通常インデックス走査を切って trigram ビットマップだけ。
     */
    private <T> T withPlanner(String[] off, java.util.function.Supplier<T> action) {
        if (entityManager == null) {
            return action.get();
        }
        for (String name : off) {
            entityManager.createNativeQuery("select set_config(:name, 'off', true)").setParameter("name", name).getSingleResult();
        }
        try {
            return action.get();
        } finally {
            for (String name : off) {
                entityManager.createNativeQuery("select set_config(:name, 'on', true)").setParameter("name", name).getSingleResult();
            }
        }
    }

    /** 이름 검색어가 인덱스로 찾힐 수 있는가 — 세 글자 묶음이 있거나(trigram), 2글자 조각 스위치가 켜졌고 두 글자 말이다(V29). */
    // [JA] 名前検索語が索引で引けるか — 3 文字の組があるか(trigram)、2 文字断片スイッチが有効で 2 文字の語か(V29)。
    private boolean indexableNameTerm(String term) {
        return !shortNameTerm(term) || (nameNgrams && hasBigram(term));
    }

    /** 이름 검색의 '먼저 세기' 상한 — 맞는 상품이 이만큼 이하면 모두 읽어 앱에서 최신순으로 자른다. */
    // [JA] 名前検索の「先に数える」上限 — ヒットがこれ以下なら全部読んでアプリで新しい順に切る。
    static final int NAME_PROBE_LIMIT = 1000;

    /**
     * 이름 검색의 맞는 상품 id 를 <b>순서 없이</b> 상한 + 1 개까지 읽는다 — 상한 이하면 그 목록(전부), 넘으면 null(평소 질의로).
     *
     * <p>목록 질의는 {@code ORDER BY product_id DESC LIMIT} 이라 플래너가 '최신 상품부터 거꾸로 읽다가 맞는 21개에서 멈춘다' 를 고른다.
     * 흔한 말은 빠르지만 맞는 것이 드물거나 없는 말은 표를 끝까지 읽는다 — 별칭(V27 name_ko · name_ja)까지 줄마다 비교가 셋이다.
     * 순서 없는 LIMIT 은 trigram 인덱스 셋(BitmapOr)으로 찾는다. 맞는 것이 많으면(상한 초과) 거꾸로 읽기가 금방 21개를 찾는다
     * — 평소 질의 그대로.
     * [JA] 名前検索の一致 id を順序なしで上限 + 1 件まで読む — 上限以下なら全件(アプリで最新順に切る)、超えたら null(通常の問い合わせ)。
     *      ORDER BY product_id DESC LIMIT は「新しい順に逆読みして 21 件で止まる」計画になり、まれな語・無い語は表を最後まで読む。
     */
    private List<Long> probeNameMatches(BooleanBuilder builder, boolean bitmapOnly) {
        QProduct product = QProduct.product;
        com.querydsl.jpa.impl.JPAQuery<Long> probe = queryFactory.select(product.productId).from(product);
        // 인덱스로 찾히는 말이면 trigram 비트맵만 남긴다(withPlanner — 세 글자 말이 표 훑기로 3 ~ 4초). 짧은 말은 그대로.
        // [JA] 索引で引ける語なら trigram ビットマップだけ残す(withPlanner — 3 文字の語がテーブル走査で 3 ~ 4 秒)。短い語はそのまま。
        List<Long> ids = bitmapOnly
                ? withPlanner(BITMAP_ONLY, () -> probe.where(builder).limit(NAME_PROBE_LIMIT + 1).fetch())
                : probe.where(builder).limit(NAME_PROBE_LIMIT + 1).fetch();
        return ids.size() > NAME_PROBE_LIMIT ? null : ids;
    }

    /**
     * 이름 없이 브랜드 · 상세(스타일 · 소재 · 성별) 필터가 걸린 검색 — 먼저 읽기로 간다.
     *
     * <p>목록 질의는 {@code ORDER BY product_id DESC LIMIT} 이라 플래너가 '최신부터 거꾸로 읽다 21개에서 멈춤' 을 고르는데, 드문 브랜드의
     * 수를 크게 추정해 금방 찬다고 보면 표 전체를 읽는다. 브랜드는 V30 인덱스, 상세는 EXISTS 로 그 상품만 읽는다. 색상 · 사이즈 · 가격만
     * 걸린 검색은 거꾸로 읽기가 빨라(맞는 상품이 많다) 먼저 읽기가 오히려 느리므로 그대로 둔다(필터 키를 켰으면 아래) — 카테고리 + 사이즈
     * + 색상이 드물게 겹치는 조합은 docs/106 §9.
     * [JA] 名前なしでブランド · 詳細フィルターがある検索は先読みへ。ORDER BY … LIMIT の逆順読みはまれなブランドで表全体を読む。
     */
    boolean probesFilterFirst(SearchParamsRequest params) {
        return !filterValues(params.getBrand()).isEmpty() || hasDetailsFilter(params)
                // 필터 키(V31)를 켰으면 색상 · 사이즈도 — 키의 GIN 과 카테고리 인덱스의 교집합으로 먼저 읽는다(드문 겹침도 빠르게)
                // [JA] フィルタキー(V31)を有効にしたら色・サイズも — キーの GIN とカテゴリ索引の交差で先に読む(まれな重なりも速く)
                || (filterKeys && filterKeysOf(params) != null);
    }

    /** 브랜드에서 출발하는 먼저 읽기의 상한 — 그 브랜드(+ 카테고리)의 상품이 이보다 많으면 흔한 브랜드라 플래너에 맡긴다. */
    // [JA] ブランドから出発する先読みの上限 — そのブランド(+ カテゴリ)の商品がこれより多ければありふれたブランドなのでプランナーに任せる。
    static final int BRAND_DRIVER_LIMIT = 5000;

    /**
     * 필터 검색의 먼저 읽기 — 이름 검색과 같은 상한 · 같은 쪽 자르기({@link #pageOfProbed}).
     *
     * <p>브랜드를 골랐으면 <b>앱이 출발점을 정한다</b>: ① 그 브랜드(+ 카테고리)의 상품 id 를 인덱스(V28 · V30)로 상한까지 ② 나머지 조건은
     * 그 id 안에서만. 플래너에 맡기면 브랜드 앞부분 일치는 이 DB 정렬에서 통계로 추정하지 못하고(고정 비율), 성별은 이름 · 값을 따로
     * 곱해 작게 추정해 큰 성별 쪽에서 출발한다(확장 통계도 고치지 못함). 브랜드가 흔하면(상한 초과) 플래너(비트맵만)에 맡긴다. 브랜드가 없으면(상세만) 그대로 — 상세 줄 수만큼(운영 성별 1만 3천)이라 수백 ms 안.
     * [JA] ブランドを選んだらアプリが起点を決める — ① そのブランドの商品 id をインデックスで ② 残りの条件はその中だけ。プランナーに
     *      任せると推定を誤り、大きい性別側から出発してしまう。
     */
    private List<Long> probeFilterMatches(BooleanBuilder builder, SearchParamsRequest params, Long categoryId) {
        QProduct product = QProduct.product;
        com.querydsl.core.types.Predicate brand = brandStartsWithAny(product.brand, filterValues(params.getBrand()));
        if (brand != null) {
            BooleanBuilder byBrand = new BooleanBuilder(brand);
            if (categoryId != null) {
                byBrand.and(product.category.categoryId.eq(categoryId));
            }
            List<Long> brandIds = withPlanner(BITMAP_ONLY,
                    () -> queryFactory.select(product.productId).from(product).where(byBrand).limit(BRAND_DRIVER_LIMIT + 1).fetch());
            if (brandIds.size() <= BRAND_DRIVER_LIMIT) {
                if (brandIds.isEmpty()) {
                    return List.of();
                }
                // 맞는 것은 많아야 brandIds 수(상한 이하)라 모두 읽어 앱에서 최신순으로 자른다(pageOfProbed)
                // [JA] ヒットは多くても brandIds の数(上限以下)なので全部読んでアプリで新しい順に切る(pageOfProbed)
                return queryFactory.select(product.productId).from(product)
                        .where(new BooleanBuilder(builder).and(product.productId.in(brandIds))).fetch();
            }
        }
        List<Long> ids = withPlanner(BITMAP_ONLY,
                () -> queryFactory.select(product.productId).from(product).where(builder).limit(NAME_PROBE_LIMIT + 1).fetch());
        return ids.size() > NAME_PROBE_LIMIT ? null : ids;
    }

    /** 먼저 센 id(전부)를 최신순으로 정렬해 한 쪽 + 다음 쪽 확인 1 만 읽는다 — 평소 질의와 같은 순서 · 같은 '더 있는가'. */
    // [JA] 先に数えた id(全部)を新しい順に並べ 1 ページ + 次ページ確認 1 だけ読む — 通常クエリと同じ順序 · 同じ「まだあるか」。
    private List<Product> pageOfProbed(List<Long> probed, Pageable pageRequest) {
        List<Long> ordered = probed.stream().distinct().sorted(java.util.Comparator.reverseOrder()).collect(Collectors.toList());
        int from = (int) Math.min(pageRequest.getOffset(), ordered.size());
        int to = Math.min(ordered.size(), from + pageRequest.getPageSize() + 1);
        List<Long> pageIds = ordered.subList(from, to);
        if (pageIds.isEmpty()) {
            return List.of();
        }
        QProduct product = QProduct.product;
        return queryFactory.selectFrom(product).where(product.productId.in(pageIds)).orderBy(product.productId.desc()).fetch();
    }

    private BooleanBuilder buildSearchPredicate(SearchParamsRequest params, Long categoryId, com.querydsl.core.types.Predicate skuFilter) {
        QProduct product = QProduct.product;
        BooleanBuilder builder = new BooleanBuilder();

        // 1. SKU 조건 (Price, Color, Size — skuFilter)
        //
        //    null(필터를 걸지 않음)과 '걸었는데 맞는 것 없음'을 반드시 가른다 — 섞으면 "맞는 게 없다" 가 "제한이 없다" 로
        //    뒤집혀, 맞는 게 하나도 없는 가격대를 고르는 순간 카탈로그 전체가 돌아온다.
        //    EXISTS 라 맞는 SKU 가 없으면 그 상품이 빠질 뿐이다 — 조건이 사라질 수 없다(skuFilter).
        // [JA] 1. SKU 条件(Price, Color, Size — skuFilter)。null(未指定)と「指定したが合うものなし」を必ず分ける — 混ぜると「合うものがない」が
        //     「制限がない」に裏返り、合う商品がない価格帯を選んだ瞬間カタログ全体が返る。EXISTS なので合う SKU がなければその商品が抜けるだけ — 条件は消えない。
        if (skuFilter != null) {
            // 필터 키(V31)를 켰으면 색상 · 사이즈는 키 조건만(메뉴 값과 같음 — 키는 소문자 정확 일치). 가격이 있으면 EXISTS 도
            // (가격은 키에 없다). 켜져 있을 때만(채우기 전에는 빈 칸 상품이 빠진다).
            // EXISTS 를 함께 두면 플래너가 EXISTS 쪽(상세 · SKU 표)에서 출발해 키 GIN 을 쓰지 않는다.
            // [JA] フィルターキーを有効にしたら色 · サイズはキー条件だけ(価格があれば EXISTS も)。EXISTS を残すとプランナーがそちらから出発する。
            List<String> keys = filterKeys ? filterKeysOf(params) : null;
            if (keys != null) {
                builder.and(filterKeysMatch(product, keys));
            }
            if (keys == null || params.getLowPrice() != null || params.getHighPrice() != null) {
                builder.and(skuFilter);
            }
            // 가격 범위 칸(V34)을 켰으면 가격은 두 칸으로 먼저 좁힌다 — EXISTS 는 그대로 정확히 판정(칸은 범위라 사이 값이 빈 상품도 걸린다).
            // [JA] 価格範囲の列を有効にしたら 2 列で先に絞る — EXISTS はそのまま正確に判定する。
            com.querydsl.core.types.Predicate range = priceRangeFilter(product, params, categoryId);
            if (range != null) {
                builder.and(range);
            }
        }

        // 2. categoryId 조건
        // [JA] 2. categoryId 条件
        if (categoryId != null) {
            builder.and(product.category.categoryId.eq(categoryId));
        } else if (params.getCategory() != null && !params.getCategory().isBlank()) {
            // 숫자가 아닌 category(예: category=shoes)는 이름으로 거른다 — 거르지 않으면 필터가 조용히 사라져
            //    "카테고리를 골랐는데 다 나온다" 가 된다.
            // [JA] 数字でない category(例: category=shoes)は名前で絞る — 絞らないとフィルタが黙って消え「カテゴリを選んだのに全部出る」になる。
            builder.and(product.category.categoryName.equalsIgnoreCase(params.getCategory().trim()));
        }

        // 2-1. subCategory 조건
        //
        // category 와 AND 로 묶인다 — 상위를 고른 뒤 그 안에서 좁히는 것이 화면의 모양이다.
        // [JA] 2-1. subCategory 条件
        //      🐛 サブカテゴリは**画面に描かれるだけだった。**押すこともできず(onClick なし)、押せたとしても送るパラメータもここの条件もなかった。
        //      category と AND で結ばれる — 上位を選んだ後でその中を絞るのが画面の形である。
        Long subCategoryId = parseCategoryId(params.getSubCategory());
        if (subCategoryId != null) {
            // exists 서브쿼리가 아니라 조인이면 상품이 하위 카테고리 수만큼 중복된다.
            // [JA] exists サブクエリではなく結合だと、商品がサブカテゴリの数だけ重複する。
            QProductSubcategory link = QProductSubcategory.productSubcategory;
            builder.and(JPAExpressions.selectOne()
                    .from(link)
                    .where(link.product.eq(product)
                            .and(link.subcategory.subcategoryId.eq(subCategoryId)))
                    .exists());
        }

        // 3. name 조건 — 선행 와일드카드 LIKE. 양쪽을 product.search_key(NFKC + 소문자, V23)로 비교한다 — 전각 · 반각으로 친 검색어가
        //    원문 그대로 저장된 이름을 찾는다(검색어는 SearchParamsRequest 가 이미 NFKC). ES 경로는 이 함수를 거치지 않는다(searchViaEs).
        // [JA] 両側を product.search_key(NFKC + 小文字)で比較 — 全角 · 半角の検索語が原文の名前を見つける。ES 経路はここを通らない。
        if (hasSearchTerm(params)) {
            builder.and(nameMatchesAnyLocale(product, params.getSearch()));
            // 세 글자 묶음이 있는 말(trigram 으로 찾힌다)에는 붙이지 않는다 — 붙이면 'goods' 같은 흔한 말에서도
            // 플래너의 추정을 흔든다(위 BACKWARD_ONLY). [JA] 3 文字の並びがある語(trigram で引ける)には付けない。
            if (nameNgrams && shortNameTerm(params.getSearch()) && hasBigram(params.getSearch())) {
                // 2글자 조각 배열(V29)로 먼저 거른다 — 한 GIN 으로 이름 · 별칭 셋, 2글자 말도. 위 LIKE 는 그대로 확인(조각이 다 있어도
                // 이어져 있지 않을 수 있다). [JA] 2 文字断片の配列で先に絞る — 上の LIKE はそのまま確認する。
                builder.and(nameNgramsMatch(product, params.getSearch()));
            }
        }

        // 4. brand 조건 — 대소문자 없는 앞부분 일치(lower(brand) LIKE '값%'), 인덱스 (category_id, lower(brand)) (catalog V28).
        //    ILIKE '%값%'(어디든 포함)는 인덱스를 못 써 드문 브랜드가 최신 상품부터 수만 줄을 훑는다. 메뉴의 값은 정확한 이름이고
        //    화면은 '^값'(앞부분)으로 보낸다 — 결과는 같다.
        // [JA] 4. brand 条件 — 大小文字無視の前方一致(lower(brand) LIKE '値%')、索引 (category_id, lower(brand))(catalog V28)。ILIKE '%値%' は索引を使えず
        //     まれなブランドが最新商品から数万行を走査する。メニューの値は正確な名前で画面は '^値'(前方)で送る — 結果は同じ。
        com.querydsl.core.types.Predicate brand = brandStartsWithAny(product.brand, filterValues(params.getBrand()));
        if (brand != null) {
            builder.and(brand);
        }

        // 5. style, material, gender 조건 (OR 로직) — 그 항목(이름)의 값이 고른 값 중 하나와 같은 상품(detailsFilter, EXISTS).
        // [JA] 5. style, material, gender 条件(OR ロジック) — その項目(名前)の値が選んだ値のどれかと等しい商品(detailsFilter, EXISTS)。
        com.querydsl.core.types.Predicate details = detailsFilter(product, params);
        if (details != null) {
            // 필터 키(V32 — 'd:항목=값')를 켰으면 키 조건만 — 항목끼리 OR 라 고른 값 전부 중 하나, detailsFilter 와 같은 뜻
            // (이름 같음 · 값 소문자 같음). EXISTS 를 함께 두면 플래너가 상세 표에서 출발한다(위 SKU 와 같은 까닭).
            // [JA] フィルタキー(V32 — 'd:項目=値')を有効にしたらキー条件だけ — 項目同士は OR なので選んだ値すべてのどれか、detailsFilter と同じ意味
            //      (名前が等しい · 値が小文字で等しい)。EXISTS も一緒に置くとプランナーが詳細表から出発する(上の SKU と同じ理由)。
            List<String> detailKeys = filterKeys ? detailFilterKeysOf(params) : null;
            builder.and(detailKeys != null ? filterKeysMatch(product, detailKeys) : details);
        }

        // 6. rating 조건
        // [JA] 6. rating 条件
        if (params.getRating() != 0.0f) {
            builder.and(product.rating.goe(params.getRating()));
        }

        // 7. shipping 조건
        //
        // 화면의 "무료배송" 체크박스(docs/40). 화면이 보내는 값은 0(무료)뿐이지만 조건은 "그 값 이하"로 둔다. 나중에
        //    "배송비 3,000원 이하" 같은 것을 붙일 때 서버를 다시 고치지 않아도 된다.
        //    배송비가 null 인 상품은 제외된다 — 모르는 값을 무료라고 말하지 않는다.
        // [JA] 7. shipping 条件
        //      🐛 `SearchParamsRequest.shipping` は**受け取るだけで一度も使われていなかった。**画面の「送料無料」チェックボックスは URL を変えリクエストにも載っていたが、検索条件に入ったことはない
        //      — 評価フィルタと同じ形の欠陥である(docs/40)。
        //      画面が送る値は 0(無料)だけだが、条件は「その値以下」にしておく。後で「送料 3,000 ウォン以下」のようなものを付けるときにサーバーを直さずに済む。
        //      送料が null の商品は除外される — 分からない値を無料とは言わない。
        if (params.getShipping() != null) {
            builder.and(product.shipping.loe(params.getShipping()));
        }

        return builder;
    }
}