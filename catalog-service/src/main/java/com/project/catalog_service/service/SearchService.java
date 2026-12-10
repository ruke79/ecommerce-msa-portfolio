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
    // (SearchController). 🐛 2026-10-20 전에는 이 캐시된 계산 안에서 돌아 1,000만 상품에서 질의 하나가 1분 넘게 커넥션을 쥐었다.
    // [JA] 最初のページのフィルタメニュー(ブランド・色・サイズ・詳細)はここでは作らない — 結果キャッシュの外で SearchFilterFacets.attach が付ける(SearchController)。
    //      🐛 2026-10-20 より前はこのキャッシュされる計算の中で回っており、1,000 万商品でクエリ一つが 1 分以上コネクションを握っていた。

    // @RequiredArgsConstructor가 있으므로 별도의 @Autowired 생성자는 필요 없습니다.
    // private final 필드들에 대한 생성자를 자동으로 생성합니다.
    // [JA] @RequiredArgsConstructor があるので別途 @Autowired コンストラクタは不要である。private final フィールドのコンストラクタを自動生成する。

    private Pageable createPageRequest(int page, int size) {
        return PageRequest.of(page, size);
    }

    /**
     * 가격·사이즈·색상 조건 — 그 조건에 맞는 SKU(사이즈 줄)가 하나라도 있는 상품. 조건이 없으면 null(조건 없음).
     *
     * <p>가격은 <b>화면에 보이는 가격</b>으로 본다 — 사이즈 정가에 상시 할인과 기획전 할인 중 큰 쪽을 적용한 값
     * (상품 화면·목록 카드·장바구니와 같은 {@link ProductService#discounted} 의 식: {@code 정가 × (100 − 율) / 100}, 소수 2자리 반올림).
     * 🐛 예전에는 정가로 걸러, 카드에 $70 으로 보이는 상품이 "$80 이하" 에서 빠지고 "$90 이상" 에 나왔다(docs/40 §22).
     *
     * <p>🐛 2026-10-19 데이터 규모 측정(상품 100만, docs/83 §5): 예전에는 조건에 맞는 후보를 <b>카테고리와 상관없이 전부</b> 앱으로
     * 읽었다 — 가격대는 하한 이상인 사이즈 줄 전부(수백만 줄)를 읽어 할인가를 앱에서 따졌고, 맞는 상품 id 를 {@code IN (…)} 으로 다시
     * 보냈다. 필터 검색을 초당 3번 섞자 catalog 3개가 20초 만에 {@code OutOfMemoryError: Java heap space} 로 쓰러졌다(실패 93.76%,
     * 힙 512MB). 이제 상관 서브쿼리({@code EXISTS})로 DB 안에서 판정한다 — 바깥 질의의 카테고리 조건과 함께 돌고, 앱으로 오는 것은
     * 그 쪽의 상품 10개와 개수뿐이다. 맞는 것이 없으면 0건이다("없음"이 "전부"로 뒤집히지 않는다).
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
     * <p>[JA] 価格 · サイズ · 色の条件 — 合う SKU が一つでもある商品。以前は候補をカテゴリに関係なく全部アプリに読み、合う id を IN で
     *      送り直していた(100 万商品で catalog がヒープ不足で倒れた)。今は相関サブクエリ(EXISTS)で DB の中で判定する。
     *
     * <p>[JA] 価格 · サイズ · 色の条件 — 合う SKU が一つでもある商品。以前は候補をカテゴリに関係なく全部アプリに読み、合う id を IN で
     *      送り直していた(100 万商品で catalog がヒープ不足で倒れた)。今は相関サブクエリ(EXISTS)で DB の中で判定する。
     */
    com.querydsl.core.types.Predicate skuFilter(SearchParamsRequest params) {
        if (!hasSkuFilter(params)) {
            return null;
        }
        java.math.BigDecimal low = params.getLowPrice();
        java.math.BigDecimal high = params.getHighPrice();
        List<String> sizes = filterValues(params.getSize());
        List<String> colors = filterValues(params.getColor());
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
            where.and(startsWithAny(color.color, colors));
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
     * 고른 사이즈 · 색상 · 브랜드 · 상세 값이 그 하위 카테고리에 하나도 없다 — 0건이 확실하다. 하위 카테고리의 값 목록이 이미 계산돼 있을 때만 판정한다
     * (없으면 계산을 맡기고 예전처럼 묻는다 — 요청이 기다리지 않는다). 비교는 검색과 같은 앞부분 일치(LIKE '값%').
     * 🐛 2026-12-02 운영: 메뉴가 카테고리 전체의 사이즈를 보여 신발에서 M 을 누를 수 있었고, 그 0건 조합이 최신 상품부터 끝까지 훑어
     * 5초 503 — 그동안 필터 검색 자리(운영 1개)를 쥐어 다른 손님의 필터 검색도 곧바로 503 이었다.
     * [JA] 選んだサイズ(または色)がそのサブカテゴリに一つもない — 0 件確定。値の一覧が計算済みのときだけ判定する。
     */
    /**
     * 하위 카테고리를 골랐으면 그 하위의 값 목록으로, 아니면 카테고리의 값 목록으로 같은 0건 판정.
     * 🐛 2026-12-05 운영(기동 데우기 실패 한 줄): 카테고리 2 · 3 + 사이즈 M 이 5초 503 — 두 카테고리에 M 을 가진 상품이 0개인데
     *    (여성 의류 16만 · 액세서리 26만), 플래너가 필터 키 GIN 대신 카테고리 인덱스로 상품을 모두 읽어 키를 하나씩 비교했다(14초 · 먼저
     *    읽기 · 거꾸로 읽기 둘 다). 메뉴에 없는 값은 화면에서 고를 수 없지만 북마크 · 옛 URL · 다른 카테고리에서 옮겨 온 필터는 온다.
     * [JA] サブカテゴリを選んでいればその値の一覧で、なければカテゴリの値の一覧で同じ 0 件判定。本番: カテゴリ 2 · 3 + サイズ M が
     *      5 秒 503 — M の商品は 0 個なのにカテゴリの商品を全部読んで比べていた(14 秒)。
     */
    boolean filterValuesOutsideScope(SearchParamsRequest params, Long categoryId) {
        Long subCategoryId = parseCategoryId(params.getSubCategory());
        if (facets == null || (subCategoryId == null && categoryId == null)) {
            return false;
        }
        boolean sub = subCategoryId != null;
        long id = sub ? subCategoryId : categoryId;
        List<String> sizes = filterValues(params.getSize());
        // 대소문자 없이 — 검색도 대소문자를 무시한다(필터 키는 소문자 · 예전 EXISTS 는 lower LIKE). 🐛 2026-12-05 컨테이너 시험: 메뉴 값 'XS' 에
        // '^xs' 가 '없음' 으로 판정돼 맞는 상품이 있는데 0건이었다(하위 카테고리 판정 — 2026-12-02 부터 같은 결함).
        // [JA] 大文字小文字なしで — 検索も無視する。メニュー値 'XS' に '^xs' が「ない」と判定され、合う商品があるのに 0 件だった。
        // 필터 키를 켰으면 사이즈 · 색상은 키('s:값' · 'c:값')와 <b>정확히 같은</b> 값만 맞는다(filterKeysOf) — 판정도 정확히 같음으로.
        // 앞부분으로 보면 메뉴의 다른 값이 '있음' 으로 만들어 0건 조합이 DB 로 간다. 🐛 2026-12-05 운영(1fd863a92 배포 뒤): 카테고리 2 +
        // 사이즈 M 이 그대로 5초 503 — 그 메뉴의 'Medium' 이 '^M' 의 앞부분으로 맞아 판정을 지났고, 검색은 's:m' 을 찾아 끝까지 훑었다.
        // 키를 끈 동안은 SKU EXISTS 의 앞부분 일치(LIKE '값%')라 앞부분 판정 그대로.
        // [JA] フィルターキー有効ならサイズ · 色はキーと完全一致だけ — 判定も完全一致で。前方で見るとメニューの 'Medium' が '^M' を「ある」にした。
        if (!sizes.isEmpty() && noneMatchIgnoreCase(sub ? facets.knownSubcategorySizes(id) : facets.knownCategorySizes(id), sizes, filterKeys)) {
            return true;
        }
        List<String> colors = filterValues(params.getColor());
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

    private static boolean hasSkuFilter(SearchParamsRequest params) {
        return params.getLowPrice() != null
                || params.getHighPrice() != null
                || !filterValues(params.getSize()).isEmpty()
                || !filterValues(params.getColor()).isEmpty();
    }

    /** 다중 선택 필터 하나에 받는 값의 상한 · 값 하나의 길이 상한. */
    // [JA] 複数選択フィルタ一つで受け取る値の上限・値一つの長さの上限。
    static final int MAX_FILTER_VALUES = 20;
    static final int MAX_FILTER_VALUE_LENGTH = 100;

    /**
     * 화면이 보내는 다중 선택 값({@code ^Red|^Blue} — browse.jsx 의 createRegex)을 <b>글자 그대로의 값 목록</b>으로 푼다.
     * 앞의 {@code ^} 를 떼고 {@code |} 로 나눈다. 정규식으로 읽지 않는다.
     *
     * <p>🐛 예전에는 이 문자열을 그대로 썼다:
     * <ul>
     *   <li>사이즈 · 색상은 SQL {@code ~*} 의 <b>정규식</b>이 됐다 — 익명 요청이 정규식을 고른다. {@code size=(} 는
     *       "invalid regular expression" 500, 역참조 · 중첩 반복은 그 SKU 표 전체에 대한 비싼 매칭이었다</li>
     *   <li>브랜드 · 스타일 · 소재 · 성별은 LIKE {@code '%^Nike|^Adidas%'} 가 됐다 — {@code ^} · {@code |} 를 글자로 찾으니
     *       <b>화면에서 고른 필터가 한 번도 맞지 않았다</b>(언제나 0건)</li>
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
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
     *
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
     *
     * <p>[JA] 画面が送る複数選択値({@code ^Red|^Blue})を文字どおりの値リストにする。以前は SQL の正規表現(500 · 高コスト)や
     * LIKE '%^Nike|^Adidas%'(常に 0 件)になっていた。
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
     * 그 식 인덱스(idx_product_name_search_key_trgm)를 쓴다. 검색어의 {@code %} · {@code _} 는 글자로(예전에는 {@code %} 하나가 전부를 맞혔다).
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
        List<String> colors = filterValues(params.getColor()).stream().map(v -> v.toLowerCase(java.util.Locale.ROOT)).toList();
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
     * 항목끼리는 예전처럼 OR. 값이 없으면 null.
     *
     * <p>🐛 2026-12-04 운영: 예전에는 상세 표를 LEFT JOIN 하고 값을 {@code ILIKE '%값%'} 로 — 항목 이름을 보지 않고, 어디든 포함이면 맞았다.
     * 성별 {@code Men} 을 고르면 {@code Women} 도 맞았고(실습: 같은 조건 6개 중 6개가 여성 상품), 스펙의 다른 줄('… for men')도 맞았다.
     * JOIN 이라 상품이 상세 줄 수만큼 불어 DISTINCT 로 접어야 했고, 그 질의는 계획을 고정할 수 없었다(색상 11 + 브랜드 2 + 성별 24초).
     * 메뉴의 값은 정확한 값(GenderFilter 의 Men · Women · Unisex, 스타일 · 소재는 details_cache)이라 같음으로 비교한다.
     * [JA] 詳細フィルター — その項目の値が選んだ値のどれかと(大小文字なしで)等しい行がある商品。以前は JOIN + ILIKE '%値%' で
     *      項目名を見ず、Men を選ぶと Women も一致した。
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
     * <p>{@code sync = true} — 만료 순간 같은 검색을 파드마다 한 번만 계산한다({@code SingleFlightCache}). 🐛 2026-10-19 mixed
     * {@code 160904Z}(docs/83 §5): 한꺼번에 채워진 키 48개가 같은 초에 만료되자 키마다 들어온 요청이 모두 DB 에서 다시 계산해 20초 동안
     * 커넥션 대기 22 · 서버 p95 1.5초.
     *
     * <p>트랜잭션(= 커넥션)은 여기서 열지 않는다({@code NOT_SUPPORTED}) — 캐시를 본 뒤 {@link SearchBulkhead} 가 자리를 얻고 나서 연다
     * (읽기 전용 · 시간 상한 {@code catalog.search.query-timeout-seconds}). 🐛 2026-10-20 실습: 필터 검색이 커넥션을 1 ~ 4초씩 쥐어 풀이
     * 늘 차고 home · 상품까지 5xx 였다. [JA] トランザクション(接続)はここでは開かない — 隔壁が席を得てから開く。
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
     * {@code a b c} 는 인덱스가 아무것도 거르지 못한다(2026-11-28 실습 1,000만: {@code 財布} 30초 넘음, {@code シャツ} 1.7ms).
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
     * 🐛 2026-12-05 운영 PostgreSQL 최종 측정(docs/111 §3): 좁은 가격 띠 20줄 중 19줄 · 이름 0건 첫 요청 셋이 5초 503 — 손님에게는 오류 화면.
     * 실패는 숨기지 않는다: 계수기 {@code catalog_search_timed_out_total{reason}} · 경보 CatalogSearchTimedOut, 매일 시험 · limit-run 은 실패로 센다.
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
        // (기존 Long.parseLong은 이름 검색 시 NumberFormatException → 500을 유발했다).
        // [JA] category は数値 id か名前(name)でありうる。数値でなければ id として解析せず null とする
        //      (以前の Long.parseLong は名前検索時に NumberFormatException → 500 を引き起こしていた)。
        Long categoryId = parseCategoryId(params.getCategory());
        // 이름으로 받은 카테고리는 번호로 — 모르는 이름이면 DB 에 묻지 않고 0건(아래 emptyResult).
        // 🐛 2026-12-05 운영(SQL 인젝션 점검 배포 뒤 확인): category=% 가 '검색이 오래 걸려 중단' 503 이었다 — 이름 비교
        //    (lower(category_name) = '%')에 맞는 상품이 0이라 목록 질의가 상품 200만을 최신순으로 끝까지 훑었다(5초 상한). 아무 글자나
        //    보내면 5초짜리 검색 하나 · 검색 격벽 한 자리 — 필터 메뉴(SearchFilterFacets.attach)는 같은 날 고쳤는데 본문이 남았다.
        //    이름 표를 읽지 못했으면(판정 못 함) 예전처럼 이름 비교로 간다.
        // [JA] 名前で受けたカテゴリは番号に — 知らない名前なら DB に聞かず 0 件。以前は 0 件の名前比較が 200 万商品を最後まで走査して 503 だった。
        boolean unknownCategoryName = false;
        String rawCategory = params.getCategory() == null ? "" : params.getCategory().trim();
        if (categoryId == null && !rawCategory.isEmpty() && facets != null) {
            categoryId = facets.knownCategoryId(rawCategory);
            unknownCategoryName = categoryId == null && facets.knownCategoryNamesLoaded();
        }

        // 1. SKU(가격·색상·사이즈) 필터를 **건 경우에만** 조건(EXISTS)을 만든다 — null 은 "이 필터를 걸지 않았다"는 뜻이다.
        //
        // 🔴 예전에는 조건이 없어도 매번 후보 id 질의를 돌렸다(상품 전량의 id 를 읽어 `in (...)` 에 넣었다).
        //    건 경우에도 후보를 앱으로 읽었다 — 100만 상품에서 힙 부족(skuFilter 주석).
        // [JA] 1. SKU(価格・色・サイズ)フィルタを**指定した場合だけ**条件(EXISTS)を作る — null は「このフィルタを指定していない」という意味である。
        //      🔴 以前は条件がなくても毎回候補 id のクエリを回していた(商品全量の id を読んで `in (...)` に入れていた)。
        //      指定した場合も候補をアプリへ読み込んでいた — 100 万商品でヒープ不足(skuFilter のコメント)。
        com.querydsl.core.types.Predicate skuFilter = skuFilter(params);

        // 2. Querydsl을 사용하여 모든 검색 조건(상품명, 브랜드, 상세 정보, 평점)을 조합하여 최종 상품 목록 조회
        // SKU 조건은 상관 서브쿼리(EXISTS)로 같은 WHERE 에 들어간다.
        // [JA] 2. Querydsl ですべての検索条件(商品名、ブランド、詳細情報、評価)を組み合わせて最終的な商品一覧を照会する。
        //      SKU 条件は相関サブクエリ(EXISTS)として同じ WHERE に入る。
        QProduct product = QProduct.product;
        BooleanBuilder builder = buildSearchPredicate(params, categoryId, skuFilter);

        // 상세(스타일 · 소재 · 성별) 필터는 EXISTS 다(detailsFilter) — 🐛 예전에는 상세 표를 조인해 상품마다 상세 줄 수만큼 불린 뒤
        // select distinct 로 다시 접었다(2026-12-04 까지). 이제 어느 질의도 조인 · DISTINCT 가 없다.
        // [JA] 詳細フィルターは EXISTS — 以前は詳細テーブルを結合して distinct で畳み直していた。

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
         * 🐛 2026-10-25 운영(상품 200만 · 카테고리 16 에 55,395개): 가격 필터의 개수 세기가 카테고리의 상품마다 EXISTS 를 돌려 42초 —
         * 검색 상한 5초에 걸려 늘 503 이었다. 그래서 SKU 조건이 있을 때만 세지 않게 했는데(61f546a8b125), 같은 날 하위 카테고리
         * (lab equipment — 상품 6,073개)만 고른 검색도 늘 503 이었다: 목록 10개는 16ms 인데 개수가 200만 상품을 상품 번호 순으로
         * 훑어 하위 카테고리 연결과 맞춰 봤다. 개수는 조건마다 계획이 달라 어느 조건이 안전한지 미리 알 수 없다 — 모든 검색에서 세지 않는다.
         * 맞는 것이 아주 드문 조건은 목록도 끝까지 훑는다(상한 5초 → 503).
         * [JA] 件数を最後まで数えない — 1 件多く取って「まだあるか」だけを見る。本番(200 万商品)で価格フィルターの件数が 42 秒、
         *      同じ日にサブカテゴリだけの検索も件数で 5 秒を超えて常に 503 だった(一覧 10 件は 16ms)。条件ごとに計画が違い安全な条件を
         *      前もって決められないので、すべての検索で数えない。
         */
        long totalProducts = 0;
        /*
         * 🐛 2026-10-25 운영: 가격 칸이 "4 ~ 0"(하한 > 상한 — 상한 칸의 스피너를 누르면 빈 칸이 0 이 된다)이면 맞는 SKU 가 하나도 없어
         * 목록 질의가 카테고리의 상품을 끝까지 훑었다(55,395개 · 상한 5초 → 503, 하한을 1씩 올려도 같다). 그런 범위는 DB 에 묻지 않고
         * 0건이다 — 화면은 "조건에 맞는 상품이 없습니다".
         * [JA] 価格の下限 > 上限(「4 ~ 0」)は合う SKU がなく、一覧がカテゴリを最後まで走査して 503 だった。DB に聞かず 0 件。
         */
        //
        // 🐛 2026-10-26 운영: 카테고리(consumer electronics)를 고른 채 옆 메뉴에서 다른 카테고리의 하위(food › dairy products)를
        // 누르면 두 조건이 AND 로 묶여 맞는 상품이 0 — 목록 질의가 그 카테고리를 끝까지 훑어 5초 상한 503 이었다(화면은 고쳤다 —
        // 하위를 누르면 그 상위로 바꾼다; 옛 화면 · 북마크 URL 은 그대로 온다). 이것도 DB 에 묻지 않고 0건이다.
        // [JA] カテゴリを選んだまま別カテゴリのサブカテゴリを押すと AND で 0 件確定なのに一覧がカテゴリを最後まで走査して 503 だった。DB に聞かず 0 件。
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
         * 🐛 예전에는 **조건 없이 매번** 이 여섯 개를 다 읽었다. 그중 둘은
         * `findAll()` — 카테고리 전체와 하위 카테고리 전체다. 그런데 화면은 첫 페이지의
         * 것만 쓰고 나머지는 버린다(browse.jsx 가 `pages[0]` 에서만 읽는다).
         *
         * 무한 스크롤을 붙인 뒤로 이게 더 도드라졌다 — 2·3·4페이지를 받을 때마다 쓰지도
         * 않을 카테고리 전체가 따라왔다. 상품 20개를 더 받자고 카테고리·하위카테고리·
         * 색상·사이즈·상세·브랜드 여섯 질의를 더 돌린 셈이다.
         *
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
                // 🔒 순서를 고정한다 — 🐛 예전에는 ORDER BY 없이 OFFSET/LIMIT 이라, 무한 스크롤의 2페이지가 1페이지와 겹치거나
                //    상품을 건너뛸 수 있었다(PostgreSQL 은 순서 없는 결과의 순서를 보장하지 않는다 — 계획 · 갱신에 따라 바뀐다).
                //    최신 등록 순. [JA] 順序を固定する — 以前は ORDER BY なしの OFFSET/LIMIT で、ページが重複 · 欠落し得た。
                .orderBy(product.productId.desc())
                .offset(pageRequest.getOffset())
                .limit(pageRequest.getPageSize() + 1)
                .fetch();
    }

    /** 맞는 상품이 많은 이름 검색의 목록 — 비트맵을 꺼 최신순 거꾸로 읽기(상품 번호 인덱스)만 남긴다. */
    // [JA] ヒットが多い名前検索の一覧 — ビットマップを切って新しい順の逆読み(商品番号索引)だけ残す。
    private static final String[] BACKWARD_ONLY = { "enable_bitmapscan" };
    /** 이름 검색의 먼저 읽기 — 표 훑기 · 일반 인덱스 훑기를 꺼 trigram 비트맵(이름 · 별칭 셋의 BitmapOr)만 남긴다. */
    // [JA] 名前検索の先読み — テーブル走査 · 通常索引走査を切って trigram ビットマップ(名前 · 別名 3 つの BitmapOr)だけ残す。
    private static final String[] BITMAP_ONLY = { "enable_seqscan", "enable_indexscan" };

    /**
     * 이 트랜잭션에서 {@code action} 동안만 플래너의 길 몇 개를 끈다 — 이름 검색 두 질의가 늘 같은 계획을 쓰게.
     *
     * <p>🐛 2026-12-03 운영 매일 시험(상품 200만, 이름 검색 503 68% · p95 5초)에서 플래너의 추정이 두 번 빗나갔다(실습 1,000만 · 검색어 200개로 재현):
     * <ul>
     *   <li>맞는 상품이 많은 목록({@code ORDER BY product_id DESC LIMIT}) — trigram 비트맵으로 맞는 상품을 <b>모두</b> 읽고 정렬했다. 맞는 줄이
     *       표 전체에 흩어져 블록마다 무작위 읽기({@code headphones} 5만 2천 줄 4초). 거꾸로 읽으면 한 쪽에서 멈춘다(0.05 ~ 0.48초, 다섯째 쪽도).
     *       드문 말이면 거꾸로 읽기가 끝까지 훑지만(97개 13초) 그 경우는 먼저 읽기(상한 이하)가 맡아 여기 오지 않는다 — 상한을 막 넘은
     *       1,700개가 가장 나쁜 쪽(실습 1초 · 운영 200만은 맞는 비율이 다섯 배라 더 짧다). → {@link #BACKWARD_ONLY}</li>
     *   <li>먼저 읽기(순서 없는 {@code LIMIT 1001}) — 세 글자 말({@code rpg} · {@code ssd} · {@code hat} …)은 표 훑기나 다른 인덱스 통째 훑기를
     *       골라 3 ~ 4초(맞는 줄 1,001개를 60만 줄 훑어 찾음). 이름 · 별칭 셋의 비트맵이면 0.08 ~ 0.12초 · 열네 개 모두 0.33초 안.
     *       표 훑기만 끄면 다른 인덱스 통째 훑기로 30초를 넘었다 — 둘 다 끈다. → {@link #BITMAP_ONLY}</li>
     * </ul>
     * 실습 검색어 200개(매일 시험의 것): 503 4 → 0 · 2초 넘음 78 → 5(먼저 읽기를 고치기 전) · p50 1.78 → 0.19초.
     * {@code set_config(…, true)} 는 트랜잭션 안에서만 — 끝에 되돌리고, 실패해도 트랜잭션이 끝나면 사라진다.
     * [JA] このトランザクションで action の間だけプランナーの経路をいくつか切る。一致が多い一覧はビットマップを切って逆順読み
     *      (人気語 4 秒 → 0.05 〜 0.48 秒)、先読みは表走査 · 通常インデックス走査を切って trigram ビットマップだけ(3 文字語 3 〜 4 秒 → 0.1 秒)。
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
     * <p>🐛 2026-12-02 운영(상품 200만 · 매일 시험 이름 검색 503 86%): 목록 질의는 {@code ORDER BY product_id DESC LIMIT} 이라 플래너가
     * '최신 상품부터 거꾸로 읽다가 맞는 21개에서 멈춘다' 를 고른다. 흔한 말은 몇 ms 지만 맞는 것이 드물거나 없는 말은 표를 끝까지 읽는다 —
     * 별칭(V27 name_ko · name_ja)을 채운 뒤 줄마다 비교가 셋이 되어 20초를 넘었다({@code paper shredder}). 순서 없는 LIMIT 은 trigram
     * 인덱스 셋(BitmapOr)으로 찾는다 — 200만 줄 비교(2026-12-03, 이 질의 · 흔함 · 드묾 · 없음 열넷): 모두 1초 안, 시간 초과 0
     * (지금 질의는 없는 말에서 10초 넘음 셋). 맞는 것이 많으면(상한 초과) 거꾸로 읽기가 금방 21개를 찾는다 — 평소 질의 그대로.
     * [JA] 名前検索の一致 id を順序なしで上限 + 1 件まで読む — 上限以下なら全件(アプリで最新順に切る)、超えたら null(通常の問い合わせ)。
     *      ORDER BY product_id DESC LIMIT は「新しい順に逆読みして 21 件で止まる」計画になり、まれな語・無い語は表を最後まで読んだ(本番 20 秒超)。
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
     * <p>🐛 2026-12-04 운영(손님 화면 · 상품 200만): 브랜드 · 색상 · 성별을 고르며 바꾸는 동안 검색 질의 시간 초과 10건(503). 목록 질의는
     * {@code ORDER BY product_id DESC LIMIT} 이라 플래너가 '최신부터 거꾸로 읽다 21개에서 멈춤' 을 고르는데, 브랜드 {@code Arbellu}(87개)
     * 를 10,001개로 추정해 금방 찬다고 봤다 — 맞는 것이 0 ~ 6개라 표 전체(실습 1,000만: 30초 넘음). 브랜드는 V30 인덱스, 상세는
     * EXISTS 로 그 상품만 읽으면 0.004 ~ 0.6초(실습). 색상 · 사이즈 · 가격만 걸린 검색은 거꾸로 읽기가 몇 ms 라(맞는 상품이 많다)
     * 먼저 읽기가 오히려 느려 그대로 둔다 — 카테고리 + 사이즈 + 색상이 드물게 겹치는 조합은 남은 일(docs/106 §9).
     * [JA] 名前なしでブランド · 詳細フィルターがある検索は先読みへ。ORDER BY … LIMIT の逆順読みがまれなブランドで表全体を読んだ(本番 503)。
     */
    boolean probesFilterFirst(SearchParamsRequest params) {
        return !filterValues(params.getBrand()).isEmpty() || hasDetailsFilter(params)
                // 필터 키(V31)를 켰으면 색상 · 사이즈도 — 키의 GIN 과 카테고리 인덱스의 교집합으로 먼저 읽는다(드문 겹침 15초 → 아래 표)
                // [JA] フィルタキー(V31)を有効にしたら色 · サイズも — キーの GIN とカテゴリ索引の共通部分で先読みする(まれな重なり 15 秒 → 下の表)
                || (filterKeys && filterKeysOf(params) != null);
    }

    /** 브랜드에서 출발하는 먼저 읽기의 상한 — 그 브랜드(+ 카테고리)의 상품이 이보다 많으면 흔한 브랜드라 플래너에 맡긴다. */
    // [JA] ブランドから出発する先読みの上限 — そのブランド(+ カテゴリ)の商品がこれより多ければありふれたブランドなのでプランナーに任せる。
    static final int BRAND_DRIVER_LIMIT = 5000;

    /**
     * 필터 검색의 먼저 읽기 — 이름 검색과 같은 상한 · 같은 쪽 자르기({@link #pageOfProbed}).
     *
     * <p>브랜드를 골랐으면 <b>앱이 출발점을 정한다</b>: ① 그 브랜드(+ 카테고리)의 상품 id 를 인덱스(V28 · V30)로 상한까지 ② 나머지 조건은
     * 그 id 안에서만. 🐛 2026-12-04 실습 배포 확인(1,000만): 플래너에 맡기면 색상 11 + 브랜드 2 + 성별이 503(5초) — 브랜드
     * 앞부분 일치는 이 DB 정렬에서 통계로 추정하지 못해 0.5%(5만, 실제 455)로, 성별은 이름 · 값을 따로 곱해 276(실제 3만)으로 보고
     * 성별 3만 개에서 출발했다(확장 통계도 고치지 못함). 앱이 정하면 ① 3ms ② 10 ~ 99ms. 브랜드가 흔하면(상한 초과) 예전처럼
     * 플래너(비트맵만)에 맡긴다. 브랜드가 없으면(상세만) 그대로 — 상세 줄 수만큼(운영 성별 1만 3천)이라 수백 ms 안.
     * [JA] ブランドを選んだらアプリが起点を決める — ① そのブランドの商品 id をインデックスで ② 残りの条件はその中だけ。プランナーに
     *      任せると推定を誤り(ブランド 5 万 · 性別 276)性別 3 万件から出発して 503 だった。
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
        // 🔴 예전 조건은 `!= null && !isEmpty()` 였다. 즉 <b>필터가 아무것도 못 찾으면
        //    조건 자체를 버렸다</b> — "맞는 게 없다" 가 "제한이 없다" 로 뒤집힌다.
        //    사용자에게는 이렇게 보인다: 가격대를 좁힐수록 상품이 줄다가, 맞는 게 하나도
        //    없는 구간을 고르는 순간 <b>카탈로그 전체</b>가 돌아온다. 색상·사이즈도 같다.
        //
        //    null(필터를 걸지 않음)과 빈 목록(걸었는데 매칭 없음)을 반드시 갈라야 한다.
        //
        //    지금은 EXISTS 라 맞는 SKU 가 없으면 그 상품이 빠질 뿐이다 — 조건이 사라질 수 없다(skuFilter).
        // [JA] 1. SKU 条件(Price、Color、Size — skuFilter)
        //      🔴 以前の条件は `!= null && !isEmpty()` だった。つまり**フィルタが何も見つけられないと条件自体を捨てていた** — 「一致なし」が「制限なし」に反転する。
        //      ユーザーにはこう見える: 価格帯を狭めるほど商品が減るが、一致が一つもない区間を選んだ瞬間**カタログ全体**が返ってくる。色・サイズも同じ。
        //      null(フィルタ指定なし)と空リスト(指定したが一致なし)は必ず区別しなければならない。
        //      今は EXISTS なので一致する SKU がなければその商品が抜けるだけ — 条件が消えることはない(skuFilter)。
        if (skuFilter != null) {
            // 필터 키(V31)를 켰으면 색상 · 사이즈는 키 조건만(메뉴 값과 같음 — 키는 소문자 정확 일치). 가격이 있으면 EXISTS 도
            // (가격은 키에 없다). 켜져 있을 때만(채우기 전에는 빈 칸 상품이 빠진다).
            // 🐛 2026-12-04 실습: 처음에는 EXISTS 를 두고 키 조건을 더했다 — 플래너가 EXISTS 쪽(상세 · SKU 표)에서 출발해 키 GIN 을
            //    쓰지 않았다(카테고리 + Men 6초 → 키만 1.1초, 차가운 버퍼).
            // [JA] フィルターキーを有効にしたら色 · サイズはキー条件だけ(価格があれば EXISTS も)。EXISTS を残すとプランナーがそちらから出発した。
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
            // 🐛 예전에는 여기서 **아무 일도 하지 않았다.** parseCategoryId 가 숫자가
            //    아니면 null 을 돌려주고, 그 다음 이름으로 거르는 코드는 어디에도 없었다
            //    (주석에는 "이름 검색은 별도 경로" 라고 적혀 있지만 그런 경로가 없다).
            //    그래서 category=shoes 처럼 이름으로 들어오면 **필터가 조용히 사라지고
            //    전체 상품이 나왔다** — 사용자에게는 "카테고리를 골랐는데 다 나온다"다.
            // [JA] 🐛 以前はここで**何もしていなかった。**parseCategoryId は数値でなければ null を返し、その後名前で絞るコードはどこにもなかった
            //      (コメントには「名前検索は別経路」とあるが、そんな経路はない)。
            //      そのため category=shoes のように名前で来ると**フィルタが黙って消えて全商品が出た** — ユーザーには「カテゴリを選んだのに全部出る」である。
            builder.and(product.category.categoryName.equalsIgnoreCase(params.getCategory().trim()));
        }

        // 2-1. subCategory 조건
        //
        // 🐛 하위 카테고리는 **화면에 그려지기만 했다.** 누를 수도 없었고(onClick 없음),
        //    누를 수 있었다 해도 보낼 파라미터도 여기 조건도 없었다.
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
            if (nameNgrams && hasBigram(params.getSearch())) {
                // 2글자 조각 배열(V29)로 먼저 거른다 — 한 GIN 으로 이름 · 별칭 셋, 2글자 말도. 위 LIKE 는 그대로 확인(조각이 다 있어도
                // 이어져 있지 않을 수 있다). [JA] 2 文字断片の配列で先に絞る — 上の LIKE はそのまま確認する。
                builder.and(nameNgramsMatch(product, params.getSearch()));
            }
        }

        // 4. brand 조건 — 대소문자 없는 앞부분 일치(lower(brand) LIKE '값%'), 인덱스 (category_id, lower(brand)) (catalog V28).
        //    🐛 예전에는 ILIKE '%값%'(어디든 포함)라 인덱스를 못 써, 하위 카테고리 안의 드문 브랜드가 최신 상품부터 수만 줄을 훑었다
        //    (2026-12-02 실습 점검 503 · 2 ~ 4초). 메뉴의 값은 정확한 이름이고 화면은 '^값'(앞부분)으로 보낸다 — 결과는 같다.
        // [JA] 4. brand 条件 — 大文字小文字なしの前方一致(lower(brand) LIKE '値%')、索引 (category_id, lower(brand)) (catalog V28)。
        //      🐛 以前は ILIKE '%値%'(どこでも含む)で索引が使えず、サブカテゴリ内のまれなブランドが新しい商品から数万行を走査した
        //      (2026-12-02 実習点検 503 · 2 ~ 4 秒)。メニューの値は正確な名前で画面は '^値'(前方)で送る — 結果は同じ。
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
        // 🐛 `SearchParamsRequest.shipping` 은 <b>받기만 하고 한 번도 쓰이지 않았다.</b>
        //    화면의 "무료배송" 체크박스는 URL 을 바꾸고 요청에도 실려 갔지만, 검색 조건에는
        //    들어간 적이 없다 — 별점 필터와 같은 모양의 결함이다(docs/40).
        //
        //    화면이 보내는 값은 0(무료)뿐이지만 조건은 "그 값 이하"로 둔다. 나중에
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