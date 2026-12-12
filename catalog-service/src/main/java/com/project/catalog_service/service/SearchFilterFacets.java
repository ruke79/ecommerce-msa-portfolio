package com.project.catalog_service.service;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;

import com.project.common.dto.catalog.request.SearchParamsRequest;
import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.ProductDetailsDto;

import lombok.extern.slf4j.Slf4j;

/**
 * 검색 첫 쪽의 필터 메뉴(브랜드 · 색상 · 사이즈 · 상세) — 카테고리마다 중복 없는 값. <b>요청은 계산하지 않는다</b>: 캐시를 읽고, 없거나
 * 오래됐으면 전용 실행기에 계산을 맡긴 뒤 짧게만 기다린다({@code catalog.facets.wait}, 기본 1.5초). 그 안에 못 끝나면 메뉴 없이 결과만 나간다.
 *
 * <p>🐛 2026-10-20 실습(상품 1,000만, docs/83 §2.8): 메뉴 질의가 요청 안에서 돌았다(사이즈 DISTINCT 76초 — 큰 카테고리의 SKU × 사이즈
 * 전부를 조인한다). 캐시(8 ~ 10분)가 만료될 때마다 다시 돌며 커넥션을 몇 분씩 쥐었고, 파드마다 5개뿐인 풀이 차서 home · banners 까지
 * 5초 대기 끝에 5xx 였다(넓힘 측정 실패 10.33%, 두 번째 붕괴가 첫 채움 9분 뒤). 메뉴는 검색 결과 캐시({@code search_cache}, 60분)에도
 * 함께 들어 있어 오래 그대로였다 — 이제 결과 캐시에는 넣지 않고 매 요청 이 빈이 붙인다({@link #attach}).
 *
 * <ul>
 *   <li>값과 계산 시각을 함께 둔다({@link FacetEntry}, 캐시 48시간). {@code catalog.facets.refresh-after}(기본 24시간 — 2026-12-06 전 6시간)가 지나면 옛 값을
 *       내주면서 뒤에서 다시 계산한다 — 만료 순간 요청이 질의를 기다리지 않는다. 🐛 2026-11-21 운영(상품 200만): 기본 10분이었는데
 *       카테고리 하나의 메뉴 질의 넷이 약 100초(사이즈 59 · 색상 28 · 브랜드 16초)라 방문된 카테고리마다 10분에 100초씩 DB 를 썼다.
 *       메뉴는 상품 쓰기에서만 바뀌고 그때 캐시를 지운다 — 이 주기는 안전망이다. 미리 채우기는 {@link FacetWarmer}.</li>
 *   <li>계산은 키마다 하나(파드 안), 실행기 스레드는 {@code catalog.facets.threads}(기본 1)개 — 메뉴 질의가 파드의 커넥션을 한 개 넘게
 *       쓰지 않는다. 질의 자체의 시간 상한은 {@link FacetQueries}(기본 600초).</li>
 *   <li>그리고 <b>클러스터에서 한 파드만</b>({@link FacetRefreshClaim}) — 맡지 못한 파드는 옛 값을 그대로(없으면 메뉴 없이) 내주고, 새 값은 맡은
 *       파드가 쓴다. 🐛 2026-10-21 실습: 오래된 순간을 모든 파드가 같이 보아 같은 DISTINCT 를 파드 셋이 동시에 돌렸다 — DB 가 느려져
 *       home 까지 6초, 게이트웨이 503 1,472건(docs/83 §2.8). Redis 에 닿지 못하면 예전처럼 이 파드에서 계산한다.</li>
 *   <li>상품 쓰기의 {@code @CacheEvict}(ProductService)가 지우면 다음 요청이 다시 계산을 맡긴다.</li>
 *   <li>Redis 앞에 <b>파드 메모리 캐시</b>({@code catalog.facets.local-ttl}, 기본 60초 · {@code 0} 이면 끔) — 오래되지 않은 값만 담는다.
 *       🐛 2026-11-27 실습(docs/95 §7-3): 검색 첫 쪽 요청 하나가 Redis 에 GET 다섯 번을 <b>차례로</b> 보냈고 그중 넷이 이 메뉴였다 —
 *       catalog 를 왕복 10ms 노드에 두자 메뉴만 40ms, 계단 200 에서 커넥션 · 격벽이 먼저 찼다. 메뉴는 6시간마다 다시 계산하는 값이라 60초
 *       늦어도 된다: 상품 쓰기의 지우기는 그 요청을 받지 않은 파드에는 길어야 이 시간 뒤에 보인다(첫 화면 {@link HomeViewCache} 30초와 같은 계약).
 *       키는 카테고리 이름 검색이 늘릴 수 있어 {@value #LOCAL_MAX_KEYS} 개를 넘으면 통째로 비운다.</li>
 * </ul>
 *
 * <p>[JA] 検索 1 ページ目のフィルターメニュー(ブランド · 色 · サイズ · 詳細)— カテゴリごとの重複のない値。<b>リクエストは計算しない</b>:
 * キャッシュを読み、ないか古ければ専用実行器に計算を任せて短く待つだけ({@code catalog.facets.wait}、既定 1.5 秒)。その間に終わらなければ
 * メニューなしで結果だけ返す。
 * 🐛 2026-10-20 実習(商品 1,000 万、docs/83 §2.8): メニュー照会がリクエスト内で走った(サイズ DISTINCT 76 秒 — 大きなカテゴリの SKU ×
 * サイズ全部を結合する)。キャッシュ(8 〜 10 分)が切れるたびに再実行して接続を数分ずつ握り、Pod ごとに 5 個しかないプールが埋まって
 * home · banners まで 5 秒待ちの末 5xx だった(拡大計測の失敗 10.33%、二度目の崩壊は最初の充填の 9 分後)。メニューは検索結果キャッシュ
 * ({@code search_cache}、60 分)にも一緒に入っていて長くそのままだった — 今は結果キャッシュには入れず、毎リクエストこの Bean が付ける
 * ({@link #attach})。
 * <ul>
 *   <li>[JA] 値と計算時刻を一緒に置く({@link FacetEntry}、キャッシュ 24 時間)。{@code catalog.facets.refresh-after}(既定 10 分)を過ぎると
 *       古い値を返しながら裏で再計算する — 満了の瞬間にリクエストが照会を待たない。</li>
 *   <li>[JA] 計算はキーごとに一つ(Pod 内)、実行器スレッドは {@code catalog.facets.threads}(既定 1)個 — メニュー照会が Pod の接続を
 *       一つより多く使わない。照会自体の時間上限は {@link FacetQueries}(既定 600 秒)。</li>
 *   <li>[JA] そして<b>クラスターで一つの Pod だけ</b>({@link FacetRefreshClaim})— 引き受けられなかった Pod は古い値をそのまま(なければ
 *       メニューなしで)返し、新しい値は引き受けた Pod が書く。🐛 2026-10-21 実習: 古くなった瞬間を全 Pod が同時に見て、同じ DISTINCT を
 *       Pod 三つが同時に走らせた — DB が遅くなり home まで 6 秒、ゲートウェイ 503 が 1,472 件(docs/83 §2.8)。Redis に届かなければ以前どおり
 *       この Pod で計算する。</li>
 *   <li>[JA] 商品書き込みの {@code @CacheEvict}(ProductService)が消すと、次のリクエストが再び計算を任せる。</li>
 * </ul>
 * <p>[JA] 検索 1 ページ目のフィルターメニュー。リクエストは計算しない — キャッシュを読み、なければ専用実行器に任せて短く待つだけ。1,000 万商品で
 * メニュー照会(76 秒)がリクエスト内で走り、キャッシュ満了のたびに接続を数分握ってプールが詰まり、home まで 5xx だった。
 */
@Slf4j
@Service
public class SearchFilterFacets implements KnownSubcategoryValues {

    private final FacetQueries queries;
    private final CacheManager cacheManager;
    private final Executor executor;
    /**
     * 다시 계산 주기 기본값 — 24시간(2026-12-06 전 6시간). 메뉴는 상품 쓰기에서만 바뀌고 관리자 등록 · 변형 추가는 캐시를 지운다 — 이 주기는
     * 그 밖의 변화(상태 바뀜 등)를 거두는 안전망이다. 🐛 2026-12-06 운영 HPA 3회차(docs/107 §7-1): 6시간이면 키마다 계산 시각이 흩어져 매시
     * 회차마다 약 1/6 을 다시 계산했다 — catalog 파드마다 매시간 5 ~ 7분, DB 가 디스크를 분당 1.5 ~ 1.7GB 읽고(%util 85 ~ 90%) 새 파드가
     * 뜰 때마다 그 몫이 바로 돌았다. 손님 5xx 는 0 이었지만 PG 기준선 · ES 비교 측정을 흔든다. Redis 수명
     * ({@code RedisCacheConfig.FACETS_TTL}, 흩어짐 뒤 최소)은 이보다 길어야 옛 값이 남는다(RedisCacheResilienceTest).
     * [JA] 再計算周期の既定 — 24 時間(以前 6 時間)。6 時間では毎時の回ごとに約 1/6 を再計算し、Pod ごとに毎時 5 〜 7 分 DB がディスクを
     *      読み続けた。Redis の寿命(散らした後の最小)はこれより長くなければならない。
     */
    public static final String DEFAULT_REFRESH_AFTER = "24h";

    /**
     * 미리 채우기({@link FacetWarmer})는 손님 쪽 문턱({@code refresh-after})보다 이만큼 <b>먼저</b> 다시 계산한다 — 기본 2시간(warmer 간격 1시간의 두 배라
     * 낡기 전에 적어도 한 번은 돈다). 🐛 2026-12-08 운영 14:01: 문턱이 같아서 warmer 는 '이미 낡은 것' 만 다시 계산했고, 전역 메뉴({@code all})는
     * 아예 목록에 없어 낡은 채 4시간을 기다리다 첫 손님이 불러냈다 — 무거운 집계 넷(22 · 1.8 · 14 · 28초, 이전 직후의 차가운 DB)이 67초 동안 이어
     * 돌며 그 창의 필터 검색 11건이 5초 상한, 9건이 격벽 503(docs/91 §7-4). 이제 warmer 가 늘 먼저 계산해 손님 요청이 재계산을 부르지 않는다.
     * 문턱은 {@code refresh-after} 의 절반 아래로 내려가지 않는다(시험의 짧은 주기).
     * [JA] 事前計算は客側のしきい値より 2 時間早く再計算する。以前は同じしきい値で、全体メニュー(all)は一覧になく、古いまま最初の客が
     *      呼び出した(12-08 — 重い集計 4 つが 67 秒続き、その間のフィルター検索 11 件が 5 秒上限 · 9 件が隔壁 503)。
     */
    public static final String DEFAULT_WARM_AHEAD = "2h";

    private final Duration refreshAfter;
    private Duration warmAhead = Duration.parse("PT" + DEFAULT_WARM_AHEAD.toUpperCase(java.util.Locale.ROOT));
    private final Duration waitBudget;
    private final Clock clock;
    private final FacetRefreshClaim claim;
    private final Map<String, CompletableFuture<List<Object>>> inFlight = new ConcurrentHashMap<>();
    private final long localTtlMillis;
    private final Map<String, LocalEntry> local = new ConcurrentHashMap<>();

    /** 파드 메모리의 메뉴 — Redis 의 값(계산 시각 그대로)과 이 파드에서 버릴 시각. [JA] Pod メモリのメニュー — Redis の値(計算時刻そのまま)と、この Pod で捨てる時刻。 */
    private record LocalEntry(FacetEntry entry, long expiresAtMillis) {
    }

    /** 파드 메모리 캐시의 키 상한 — 카테고리 수 × 4 보다 넉넉하게, 이름 검색의 마구잡이 키가 메모리를 키우지 않게. [JA] Pod メモリキャッシュのキー上限 — カテゴリー数 × 4 より余裕をもって、名前検索の雑多なキーがメモリを膨らませないように。 */
    static final int LOCAL_MAX_KEYS = 512;

    /** 다른 파드가 이 메뉴를 계산하고 있다 — 이 파드는 계산하지 않는다(기다리던 요청은 메뉴 없이). */
    // [JA] 別のポッドがこのメニューを計算している — このポッドは計算しない(待っていたリクエストはメニューなしで)。
    static final class ClaimedElsewhere extends RuntimeException {
        ClaimedElsewhere() {
            super(null, null, false, false);
        }
    }

    @Autowired
    public SearchFilterFacets(FacetQueries queries, @Qualifier("redisCacheManager") CacheManager cacheManager,
            @Value("${catalog.facets.refresh-after:" + DEFAULT_REFRESH_AFTER + "}") Duration refreshAfter,
            @Value("${catalog.facets.wait:1500ms}") Duration wait,
            @Value("${catalog.facets.threads:1}") int threads,
            @Value("${catalog.facets.local-ttl:60s}") Duration localTtl,
            @Value("${catalog.facets.warm.ahead:" + DEFAULT_WARM_AHEAD + "}") Duration warmAhead,
            FacetRefreshClaim claim) {
        this(queries, cacheManager, newExecutor(threads), refreshAfter, wait, Clock.systemUTC(), claim, localTtl);
        warmAhead(warmAhead);
    }

    /** 미리 채우기가 손님보다 먼저 다시 계산하는 폭(시험 · 설정). [JA] 事前計算が客より先に再計算する幅 */
    SearchFilterFacets warmAhead(Duration ahead) {
        if (ahead == null || ahead.isNegative()) {
            throw new IllegalArgumentException("catalog.facets.warm.ahead 는 0 이상이어야 한다: " + ahead);
        }
        this.warmAhead = ahead;
        return this;
    }

    /** 손님보다 먼저 계산하는 실제 폭(ms) — 미리 채우기 한 바퀴가 이보다 길면 손님이 먼저 낡은 메뉴를 본다(FacetWarmer 가 경고). [JA] 実際の先行幅 */
    long warmLeadMillis() {
        return refreshAfter.toMillis() - warmThresholdMillis();
    }

    /** 이 객체의 시계(ms) — 미리 채우기 한 바퀴를 같은 시계로 잰다(시험). [JA] この時計 */
    long nowMillis() {
        return clock.millis();
    }

    /** 미리 채우기의 문턱(ms) — refresh-after − ahead, 단 refresh-after 의 절반 아래로는 아니다. [JA] 事前計算のしきい値 */
    long warmThresholdMillis() {
        long after = refreshAfter.toMillis();
        return Math.max(after - warmAhead.toMillis(), after / 2);
    }

    SearchFilterFacets(FacetQueries queries, CacheManager cacheManager, Executor executor, Duration refreshAfter, Duration wait,
            Clock clock) {
        this(queries, cacheManager, executor, refreshAfter, wait, clock, FacetRefreshClaim.LOCAL);
    }

    SearchFilterFacets(FacetQueries queries, CacheManager cacheManager, Executor executor, Duration refreshAfter, Duration wait,
            Clock clock, FacetRefreshClaim claim) {
        this(queries, cacheManager, executor, refreshAfter, wait, clock, claim, Duration.ZERO);
    }

    SearchFilterFacets(FacetQueries queries, CacheManager cacheManager, Executor executor, Duration refreshAfter, Duration wait,
            Clock clock, FacetRefreshClaim claim, Duration localTtl) {
        if (localTtl == null || localTtl.isNegative()) {
            throw new IllegalArgumentException("catalog.facets.local-ttl 은 0 이상이어야 한다: " + localTtl);
        }
        this.localTtlMillis = localTtl.toMillis();
        this.claim = claim;
        this.queries = queries;
        this.cacheManager = cacheManager;
        this.executor = executor;
        this.refreshAfter = refreshAfter;
        this.waitBudget = wait;
        this.clock = clock;
    }

    /** 데몬 스레드 · 대기열 상한 — 넘치면 그 계산은 다음 요청이 다시 맡긴다(메뉴만 비고 결과는 나간다). */
    // [JA] デーモンスレッド・待ち行列の上限 — あふれたらその計算は次のリクエストが改めて依頼する(メニューだけ空で、結果は返る)。
    private static ExecutorService newExecutor(int threads) {
        int n = Math.max(1, threads);
        return new ThreadPoolExecutor(n, n, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), r -> {
            Thread t = new Thread(r, "facet-refresh");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        if (executor instanceof ExecutorService es) {
            es.shutdownNow();
        }
    }

    /**
     * 첫 쪽 결과에 메뉴를 붙인 복사본. {@code includeFilters=false} 면 그대로. 네 가지를 먼저 모두 맡기고 한 기한(기본 1.5초) 안에서 모은다 —
     * 하나씩 기다리면 최악이 네 배다.
     * <p>[JA] 最初のページの結果にメニューを付けたコピー。{@code includeFilters=false} ならそのまま。四つを先にすべて依頼し、一つの期限(既定 1.5 秒)内で集める
     * — 一つずつ待つと最悪で四倍になる。
     */
    public SearchResultDto attach(SearchResultDto dto, SearchParamsRequest params) {
        if (dto == null || params == null || !params.isIncludeFilters()) {
            return dto;
        }
        String rawCategory = params.getCategory() == null ? "" : params.getCategory().trim();
        Long parsed = SearchService.parseCategoryId(rawCategory);
        if (parsed == null && !rawCategory.isEmpty()) {
            // 이름으로 받은 카테고리 — 번호로 바꿔 번호 경로와 같은 키 · 같은 질의로. 모르는 이름이면 검색도 0건이니 메뉴를 묻지 않는다.
            // 🐛 2026-12-05 까지는 이름이 ILIKE 의 패턴 · 캐시 키 그대로였다(category=% 가 전체 DISTINCT, 글자마다 새 키 — 대기열을 밀어냈다).
            // [JA] 名前で受けたカテゴリ — 番号に変えて番号の経路と同じキー · 照会に。知らない名前なら検索も 0 件なのでメニューを照会しない。
            parsed = categoryIdByName(rawCategory);
            if (parsed == null) {
                return dto;
            }
        }
        Long categoryId = parsed;
        String all = categoryId == null ? "all" : String.valueOf(categoryId);
        Long subcategoryId = SearchService.parseCategoryId(params.getSubCategory());
        CompletableFuture<List<Object>> brands = subcategoryId != null ? subBrands(subcategoryId)
                : categoryId != null
                ? lookup("brands_cache", "id:" + categoryId, () -> queries.brands(categoryId))
                : lookup("brands_cache", "all", queries::allBrands);
        // 하위 카테고리를 골랐으면 메뉴 넷(브랜드 · 색상 · 사이즈 · 상세) 모두 그 하위의 것 — 카테고리 전체의 것을 보이면 그 하위에 없는
        // 값(신발의 M · 남성 의류에 없는 브랜드)을 고를 수 있고, 그 조합은 0건인데 목록이 끝까지 훑었다(2026-12-02 운영 · 실습 점검 503).
        // [JA] サブカテゴリを選んだら色 · サイズはそのサブカテゴリのもの — 全体のものだと無い値を選べ、0 件なのに最後まで走査していた。
        CompletableFuture<List<Object>> colors = subcategoryId != null ? subColors(subcategoryId)
                : lookup("colors_cache", all, () -> queries.colors(categoryId));
        CompletableFuture<List<Object>> sizes = subcategoryId != null ? subSizes(subcategoryId)
                : lookup("sizes_cache", all, () -> queries.sizes(categoryId));
        CompletableFuture<List<Object>> details = subcategoryId != null ? subDetails(subcategoryId)
                : lookup("details_cache", all, () -> queries.details(categoryId));

        long deadline = System.nanoTime() + waitBudget.toNanos();
        return dto.toBuilder()
                .brandsDB(cast(await(brands, deadline)))
                .colors(cast(await(colors, deadline)))
                .sizes(cast(await(sizes, deadline)))
                .details(SearchFilterFacets.<ProductDetailsDto>cast(await(details, deadline)))
                .build();
    }

    /** 이름 → 번호 표를 다시 읽는 간격 — 카테고리는 드물게 바뀐다. [JA] 名前 → 番号の表を読み直す間隔。 */
    static final Duration CATEGORY_NAMES_TTL = Duration.ofMinutes(10);

    private record CategoryNames(Map<String, Long> ids, long loadedAtMillis) {
    }

    private volatile CategoryNames categoryNames;

    /** 이름(대소문자 무시) → 카테고리 번호, 모르면 null. 표를 읽지 못하면 null(메뉴만 빈다). */
    // [JA] 名前(大文字小文字無視) → カテゴリ番号、知らなければ null。表を読めなければ null(メニューだけ空になる)。
    @Override
    public boolean knownCategoryNamesLoaded() {
        return categoryNames != null;
    }

    @Override
    public Long knownCategoryId(String name) {
        return categoryIdByName(name);
    }

    Long categoryIdByName(String name) {
        long now = clock.millis();
        CategoryNames names = categoryNames;
        if (names == null || now - names.loadedAtMillis() >= CATEGORY_NAMES_TTL.toMillis()) {
            try {
                names = new CategoryNames(queries.categoryIdsByName(), now);
                categoryNames = names;
            } catch (RuntimeException e) {
                log.warn("카테고리 이름 표를 읽지 못했다 — 이 요청은 메뉴 없이 ({})", e.getClass().getSimpleName());
                if (names == null) {
                    return null;
                }
                names = new CategoryNames(names.ids(), now); // 옛 표로 한 간격 더 — 요청마다 다시 묻지 않는다
                // [JA] 古い表でもう一間隔 — リクエストごとに問い直さない
                categoryNames = names;
            }
        }
        return names.ids().get(name.trim().toLowerCase(java.util.Locale.ROOT));
    }

    /**
     * 전역 메뉴 넷(카테고리를 고르지 않은 검색 — 키 {@code all}, 브랜드는 {@code allBrands})을 미리 채운다. 🐛 2026-12-08: warmer 목록에 없어 늘 손님이
     * 계산했다 — 가장 무거운 집계(옛 노드 · 차가운 DB 에서 22 ~ 29초)라 손님 시간에 돌면 검색이 막힌다. 키 · 질의는 {@link #attach} 의 것과 같다.
     * [JA] 全体メニュー四つ(カテゴリ未選択の検索 — キー all)を前もって満たす。以前は一覧になく常に客が計算した(最も重い集計)。
     */
    public CompletableFuture<Void> warmGlobal() {
        return CompletableFuture.allOf(
                quiet(warmEntry("brands_cache", "all", queries::allBrands)),
                quiet(warmEntry("colors_cache", "all", () -> queries.colors(null))),
                quiet(warmEntry("sizes_cache", "all", () -> queries.sizes(null))),
                quiet(warmEntry("details_cache", "all", () -> queries.details(null))));
    }

    /**
     * 그 카테고리의 메뉴 넷을 미리 채운다({@link FacetWarmer}) — 없거나 오래된 것만 계산을 맡기고, 끝나면(실패 · 다른 파드가 맡음 포함) 완료.
     * 요청과 같은 키 · 같은 맡기라 둘이 겹쳐도 계산은 한 번이다.
     * [JA] そのカテゴリのメニュー四つを前もって満たす — ないか古いものだけ計算を任せ、終われば(失敗 · 他 Pod が引き受けも)完了。
     */
    public CompletableFuture<Void> warm(long categoryId) {
        String all = String.valueOf(categoryId);
        return CompletableFuture.allOf(
                quiet(warmEntry("brands_cache", "id:" + categoryId, () -> queries.brands(categoryId))),
                quiet(warmEntry("colors_cache", all, () -> queries.colors(categoryId))),
                quiet(warmEntry("sizes_cache", all, () -> queries.sizes(categoryId))),
                quiet(warmEntry("details_cache", all, () -> queries.details(categoryId))));
    }

    /**
     * 미리 채우기의 한 칸 — 새것이면 그 값, <b>없거나 오래됐으면 계산이 끝날 때까지</b>의 future(요청의 {@link #lookup} 은 옛 값을 바로 준다).
     * 🐛 2026-12-05 운영(배포 5분 뒤): 미리 채우기가 lookup 을 써서 오래된 메뉴는 옛 값을 바로 받고 다시 계산은 뒤로 맡기기만 했다 — 카테고리 20 ·
     *    하위 104 × 넷을 한꺼번에 실행기에 쏟아 대기열(64)이 차 나머지는 버려졌고(경고 24줄), 요약은 '0초', 받아들여진 계산은 그 뒤 스레드
     *    하나로 이어져 그 사이 검색(평소 92ms)이 5초 503 둘. 이제 하나씩 끝을 기다린다 — 대기열은 카테고리 하나의 넷까지, 요약 시간이 실제 시간.
     * [JA] 事前計算の一枠 — 新しければその値、なければ・古ければ計算が終わるまで待つ future。以前は古い値をすぐ受け取り再計算を裏に積むだけで、
     *      キューが溢れ要約は 0 秒、その後の再計算の間に検索が 5 秒 503 になった。
     */
    CompletableFuture<List<Object>> warmEntry(String cacheName, String key, Supplier<? extends List<?>> loader) {
        Cache cache = cacheManager.getCache(cacheName);
        FacetEntry hit = read(cache, cacheName, key);
        long threshold = warmThresholdMillis();   // 손님보다 먼저 — 낡기 전에 [JA] 客より先に — 古くなる前に
        if (hit != null && !staleBy(hit, threshold)) {
            remember(cacheName + "::" + key, hit);
            return CompletableFuture.completedFuture(hit.getValues());
        }
        return refresh(cache, cacheName, key, loader, threshold);
    }

    /** 그 하위 카테고리의 색상 · 사이즈를 미리 채운다(FacetWarmer — 카테고리 다음). */
    // [JA] そのサブカテゴリの色 · サイズを先に埋める(FacetWarmer — カテゴリの次)。
    public CompletableFuture<Void> warmSubcategory(long subcategoryId) {
        return CompletableFuture.allOf(
                quiet(warmEntry("colors_cache", "sub:" + subcategoryId, () -> queries.colorsBySubcategory(subcategoryId))),
                quiet(warmEntry("sizes_cache", "sub:" + subcategoryId, () -> queries.sizesBySubcategory(subcategoryId))),
                quiet(warmEntry("brands_cache", "sub:" + subcategoryId, () -> queries.brandsBySubcategory(subcategoryId))),
                quiet(warmEntry("details_cache", "sub:" + subcategoryId, () -> queries.detailsBySubcategory(subcategoryId))));
    }

    private CompletableFuture<List<Object>> subBrands(long subcategoryId) {
        return lookup("brands_cache", "sub:" + subcategoryId, () -> queries.brandsBySubcategory(subcategoryId));
    }

    private CompletableFuture<List<Object>> subDetails(long subcategoryId) {
        return lookup("details_cache", "sub:" + subcategoryId, () -> queries.detailsBySubcategory(subcategoryId));
    }

    private CompletableFuture<List<Object>> subColors(long subcategoryId) {
        return lookup("colors_cache", "sub:" + subcategoryId, () -> queries.colorsBySubcategory(subcategoryId));
    }

    private CompletableFuture<List<Object>> subSizes(long subcategoryId) {
        return lookup("sizes_cache", "sub:" + subcategoryId, () -> queries.sizesBySubcategory(subcategoryId));
    }

    /**
     * 하위 카테고리의 사이즈 · 색상 — 이미 계산된 값만(파드 메모리 · Redis, 오래됐어도), 없으면 계산을 맡기고 null(기다리지 않는다).
     * 검색이 '고른 값이 그 하위에 하나도 없다' 를 DB 없이 판정하는 데 쓴다(SearchService.filterValuesOutsideScope).
     * [JA] サブカテゴリのサイズ · 色 — 計算済みの値だけ。なければ計算を任せて null(待たない)。
     */
    @Override
    public List<String> knownSubcategorySizes(long subcategoryId) {
        return known(subSizes(subcategoryId));
    }

    @Override
    public List<String> knownSubcategoryColors(long subcategoryId) {
        return known(subColors(subcategoryId));
    }

    @Override
    public List<String> knownSubcategoryBrands(long subcategoryId) {
        return known(subBrands(subcategoryId));
    }

    /** 상세의 값만(이름은 버린다 — 검색의 스타일 · 소재 · 성별 조건은 값만 본다). */
    // [JA] 詳細の値だけ(名前は捨てる — 検索のスタイル · 素材 · 性別条件は値だけを見る)。
    @Override
    public List<String> knownSubcategoryDetailValues(long subcategoryId) {
        return knownDetailValues(subDetails(subcategoryId));
    }

    @Override
    public List<String> knownCategorySizes(long categoryId) {
        return known(lookup("sizes_cache", String.valueOf(categoryId), () -> queries.sizes(categoryId)));
    }

    @Override
    public List<String> knownCategoryColors(long categoryId) {
        return known(lookup("colors_cache", String.valueOf(categoryId), () -> queries.colors(categoryId)));
    }

    @Override
    public List<String> knownCategoryBrands(long categoryId) {
        return known(lookup("brands_cache", "id:" + categoryId, () -> queries.brands(categoryId)));
    }

    @Override
    public List<String> knownCategoryDetailValues(long categoryId) {
        return knownDetailValues(lookup("details_cache", String.valueOf(categoryId), () -> queries.details(categoryId)));
    }

    private static List<String> knownDetailValues(CompletableFuture<List<Object>> f) {
        if (!f.isDone() || f.isCompletedExceptionally()) {
            return null;
        }
        List<Object> v = f.getNow(null);
        if (v == null) {
            return null;
        }
        List<String> out = new java.util.ArrayList<>(v.size());
        for (Object o : v) {
            if (o instanceof ProductDetailsDto d) {
                out.add(d.getValue());
            }
        }
        return out;
    }

    private static List<String> known(CompletableFuture<List<Object>> f) {
        if (!f.isDone() || f.isCompletedExceptionally()) {
            return null;
        }
        List<Object> v = f.getNow(null);
        return v == null ? null : cast(v);
    }

    private static CompletableFuture<?> quiet(CompletableFuture<List<Object>> f) {
        return f.handle((v, e) -> null);
    }

    /** 파드 메모리에 있으면 그 값, 아니면 캐시(오래됐으면 뒤에서 다시 계산을 맡긴다), 없으면 진행 중인 계산. [JA] Pod メモリにあればその値、なければキャッシュ(古ければ裏で再計算を任せる)、それもなければ進行中の計算。 */
    CompletableFuture<List<Object>> lookup(String cacheName, String key, Supplier<? extends List<?>> loader) {
        String localKey = cacheName + "::" + key;
        FacetEntry near = local(localKey);
        if (near != null) {
            return CompletableFuture.completedFuture(near.getValues());
        }
        Cache cache = cacheManager.getCache(cacheName);
        FacetEntry hit = read(cache, cacheName, key);
        if (hit != null) {
            if (stale(hit)) {
                refresh(cache, cacheName, key, loader, refreshAfter.toMillis());
            } else {
                remember(localKey, hit);
            }
            return CompletableFuture.completedFuture(hit.getValues());
        }
        return refresh(cache, cacheName, key, loader, refreshAfter.toMillis());
    }

    /** 파드 메모리의 값 — 버릴 시각이 지났거나 오래된(refresh-after) 값이면 없는 것으로(다음은 Redis 를 본다). [JA] Pod メモリの値 — 捨てる時刻を過ぎたか古い(refresh-after)値ならないものとする(次は Redis を見る)。 */
    private FacetEntry local(String localKey) {
        if (localTtlMillis == 0) {
            return null;
        }
        LocalEntry e = local.get(localKey);
        if (e == null) {
            return null;
        }
        if (clock.millis() >= e.expiresAtMillis() || stale(e.entry())) {
            local.remove(localKey, e);
            return null;
        }
        return e.entry();
    }

    private void remember(String localKey, FacetEntry entry) {
        if (localTtlMillis == 0) {
            return;
        }
        if (local.size() >= LOCAL_MAX_KEYS && !local.containsKey(localKey)) {
            local.clear();
        }
        local.put(localKey, new LocalEntry(entry, clock.millis() + localTtlMillis));
    }

    private FacetEntry read(Cache cache, String cacheName, String key) {
        if (cache == null) {
            return null;
        }
        try {
            FacetEntry hit = cache.get(key, FacetEntry.class);
            return hit != null && hit.getValues() != null ? hit : null;
        } catch (RuntimeException e) {
            // 옛 모양(목록 그대로 — 2026-10-20 전)이거나 Redis 오류 — 없는 것으로 보고 다시 만든다
            // [JA] 古い形(リストそのまま — 2026-10-20 より前)か Redis エラー — ないものとみなして作り直す
            log.debug("필터 메뉴 캐시 읽기 실패 — 다시 계산 cache={} ({})", cacheName, e.getClass().getSimpleName());
            return null;
        }
    }

    private boolean stale(FacetEntry entry) {
        return staleBy(entry, refreshAfter.toMillis());
    }

    private boolean staleBy(FacetEntry entry, long thresholdMillis) {
        return clock.millis() - entry.getComputedAtMillis() >= thresholdMillis;
    }

    /** 이보다 오래 걸린 메뉴 계산은 INFO 한 줄. */
    // [JA] これより長くかかったメニュー計算は INFO 1 行。
    static final long SLOW_COMPUTE_LOG_MILLIS = 1000;

    /** 맡기를 확인하지 못해 이 파드에서 계산할 때의 표시 — 풀 것이 없다. */
    // [JA] 引き受けを確認できずこのポッドで計算するときの印 — 解放するものはない。
    private static final String LOCAL_TOKEN = new String("unclaimed");

    /** {@code thresholdMillis} — 이보다 새것이면 맡은 뒤에도 다시 계산하지 않는다(손님 = refresh-after, 미리 채우기 = 그보다 이르게).
     * [JA] これより新しければ引き受けた後も再計算しない(客 = refresh-after、事前計算 = それより早く)。 */
    private CompletableFuture<List<Object>> refresh(Cache cache, String cacheName, String key, Supplier<? extends List<?>> loader,
            long thresholdMillis) {
        String flightKey = cacheName + "::" + key;
        CompletableFuture<List<Object>> mine = new CompletableFuture<>();
        CompletableFuture<List<Object>> running = inFlight.putIfAbsent(flightKey, mine);
        if (running != null) {
            return running;
        }
        try {
            executor.execute(() -> {
                String token = null;
                try {
                    try {
                        token = claim.tryClaim(flightKey);
                    } catch (RuntimeException e) {
                        token = LOCAL_TOKEN;   // 맡기를 확인하지 못했다(Redis) — 메뉴가 없는 것보다 낫다, 예전처럼 이 파드에서 ／ [JA] 引き受けを確認できなかった(Redis) — メニューがないよりましなので、以前どおりこのポッドで
                        log.debug("필터 메뉴 계산 맡기 실패 — 이 파드에서 계산 cache={} ({})", cacheName, e.getClass().getSimpleName());
                    }
                    if (token == null) {
                        mine.completeExceptionally(new ClaimedElsewhere());   // 옛 값은 캐시에 그대로 · 새 값은 맡은 파드가 쓴다 ／ [JA] 古い値はキャッシュにそのまま・新しい値は引き受けたポッドが書く
                        return;
                    }
                    // 맡기 직전에 다른 파드가 새로 써 두었으면 다시 하지 않는다
                    // [JA] 引き受ける直前に別のポッドが新しく書いていたらやり直さない
                    FacetEntry fresh = read(cache, cacheName, key);
                    if (fresh != null && !staleBy(fresh, thresholdMillis)) {
                        mine.complete(fresh.getValues());
                        return;
                    }
                    long t0 = clock.millis();
                    ArrayList<Object> values = new ArrayList<>(loader.get());
                    long took = clock.millis() - t0;
                    if (took >= SLOW_COMPUTE_LOG_MILLIS) {
                        // 무거운 메뉴 질의가 언제 · 얼마나 DB 를 쥐었는지 — 검색 지연과 시각을 맞춰 본다(2026-12-05 운영 503 의 조사에 없던 줄)
                        // [JA] 重いメニュークエリがいつ · どれだけ DB を握ったか — 検索遅延と時刻を突き合わせて見る(2026-12-05 本番 503 の調査になかった行)
                        log.info("필터 메뉴 계산 {}ms cache={} key={}", took, cacheName, key);
                    }
                    FacetEntry computed = new FacetEntry(values, clock.millis());
                    remember(flightKey, computed);
                    if (cache != null) {
                        try {
                            cache.put(key, computed);
                        } catch (RuntimeException e) {
                            log.warn("필터 메뉴 캐시 쓰기 실패 — 다음 요청이 다시 계산한다 cache={} ({})", cacheName, e.getClass().getSimpleName());
                        }
                    }
                    mine.complete(values);
                } catch (Throwable t) {
                    // 옛 값이 있으면 캐시에 그대로 남는다 — 지우지 않는다
                    // [JA] 古い値があればキャッシュにそのまま残る — 消さない
                    log.warn("필터 메뉴 계산 실패 cache={} ({})", cacheName, t.getClass().getSimpleName());
                    mine.completeExceptionally(t);
                } finally {
                    if (token != null && token != LOCAL_TOKEN) {
                        claim.release(flightKey, token);
                    }
                    inFlight.remove(flightKey, mine);
                }
            });
        } catch (RejectedExecutionException e) {
            inFlight.remove(flightKey, mine);
            log.warn("필터 메뉴 계산 대기열이 찼다 — 이번 요청은 메뉴 없이 cache={}", cacheName);
            mine.completeExceptionally(e);
        }
        return mine;
    }

    private static List<Object> await(CompletableFuture<List<Object>> future, long deadlineNanos) {
        try {
            long left = Math.max(0, deadlineNanos - System.nanoTime());
            return future.get(left, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return List.of();   // 계산은 계속된다 — 다음 요청이 캐시에서 받는다 ／ [JA] 計算は続く — 次のリクエストがキャッシュから受け取る
        } catch (ExecutionException e) {
            return List.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> cast(List<Object> values) {
        return new ArrayList<>((List<T>) (List<?>) values);
    }
}
