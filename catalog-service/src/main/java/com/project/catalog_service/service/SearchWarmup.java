package com.project.catalog_service.service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongSupplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.netflix.appinfo.ApplicationInfoManager;
import com.netflix.appinfo.InstanceInfo.InstanceStatus;
import com.project.catalog_service.model.Category;
import com.project.catalog_service.repository.jpa.data.CategoryRepository;
import com.project.common.dto.catalog.request.SearchParamsRequest;

import lombok.extern.slf4j.Slf4j;

/**
 * 기동 때 검색을 데운 뒤에 손님을 받는다(2026-12-05 운영 매일 시험 · docs/111 §3).
 *
 * <h3>왜</h3>
 *
 * <p>catalog 를 재시작한 직후 DB 를 쓰는 검색(카테고리 목록 · 가격 필터 · 필터 키 · 이름 검색)의 첫 요청은 JIT · 커넥션 풀 · PostgreSQL
 * 버퍼(가격 EXISTS 의 사이즈 표 · 키 GIN · 이름 trigram)가 모두 차갑다 — 운영에서 첫 회 1 ~ 2.5초, 매일 시험(초당 20)의 데우기 1분에
 * 5xx 88건(가격 필터 43 · 이름 검색 44 · 최대 6.5초)이었다. 측정 9분은 오류 0% · p99 68ms 였으니 '차가운 몇십 초' 만의 문제다.
 *
 * <h3>어떻게</h3>
 *
 * <ol>
 *   <li>catalog 는 Eureka 에 {@code STARTING} 으로 등록된다({@code eureka.instance.initial-status} — 게이트웨이 · cart · order 는 Eureka 로
 *       catalog 를 찾고 UP 인 인스턴스만 고른다). k8s 의 준비 상태만 늦추면 소용없다 — 손님 길은 Eureka 다.</li>
 *   <li>{@link ApplicationRunner} 라 준비 상태(readiness)보다 먼저 돈다 — 그동안 옛 파드가 계속 손님을 받는다(롤링).</li>
 *   <li>상위 카테고리 몇 개의 목록 · 가격 필터 · 성별 · 사이즈 필터 키와 이름 검색어 몇 개를 <b>결과 캐시 없이</b>
 *       ({@link SearchService#searchUncached}) 돌린다. 전체 시간 상한 {@code budget}(60초) — 넘으면 남은 것은 건너뛴다.</li>
 *   <li><b>무엇이 실패하든</b>(finally) Eureka 를 UP 으로 바꾸고 {@code settle}(45초) 기다린다 — 게이트웨이가 새 등록부를 받을 시간
 *       (Eureka 서버 응답 캐시 · 클라이언트 30초 주기). 그 뒤에야 준비 상태가 되어 옛 파드가 내려간다 — 새 파드를 모르는 틈을 줄인다.</li>
 * </ol>
 * Eureka 가 없는 곳(시험 · 단독 실행)은 상태 · 기다림 없이 데우기만. 끄기: {@code CATALOG_SEARCH_WARMUP_ENABLED=false}(Eureka UP 은 그대로 한다).
 *
 * <p>[JA] 起動時に検索を温めてから客を受ける。catalog は Eureka に STARTING で登録され(客の経路は Eureka — readiness だけ遅らせても無駄)、
 *      ApplicationRunner で readiness より前に代表的な検索をキャッシュなしで回し、何があっても(finally)UP にしてゲートウェイが知る時間を待つ。
 */
@Slf4j
@Component
public class SearchWarmup implements ApplicationRunner {

    private final SearchService search;
    private final CategoryRepository categories;
    private final ObjectProvider<ApplicationInfoManager> eureka;
    private final boolean enabled;
    private final Duration budget;
    private final Duration settle;
    private final int categoryCount;
    private final List<String> terms;

    LongSupplier nanoClock = System::nanoTime;
    Sleeper sleeper = ms -> Thread.sleep(ms);

    interface Sleeper {
        void sleep(long ms) throws InterruptedException;
    }

    @Autowired
    public SearchWarmup(SearchService search, CategoryRepository categories, ObjectProvider<ApplicationInfoManager> eureka,
            @Value("${catalog.search.warmup.enabled:true}") boolean enabled,
            @Value("${catalog.search.warmup.budget:60s}") Duration budget,
            @Value("${catalog.search.warmup.eureka-settle:45s}") Duration settle,
            @Value("${catalog.search.warmup.categories:3}") int categoryCount,
            @Value("${catalog.search.warmup.terms:shirt,shoes,laptop,headphones,bag}") List<String> terms) {
        this.search = search;
        this.categories = categories;
        this.eureka = eureka;
        this.enabled = enabled;
        this.budget = budget;
        this.settle = settle;
        this.categoryCount = categoryCount;
        this.terms = terms;
    }

    record Result(int ran, int failed, int skipped, long millis) {
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            if (enabled) {
                Result r = warm();
                log.info("검색 데우기: {}개 · 실패 {} · 건너뜀 {} · {}ms(상한 {}s)", r.ran(), r.failed(), r.skipped(), r.millis(),
                        budget.toSeconds());
            } else {
                log.info("검색 데우기 꺼짐(catalog.search.warmup.enabled=false)");
            }
        } catch (RuntimeException e) {
            log.warn("검색 데우기 실패 — 그대로 뜬다 ({})", e.getClass().getSimpleName());
        } finally {
            markUp();
        }
    }

    Result warm() {
        long t0 = nanoClock.getAsLong();
        long limit = budget.toNanos();
        List<SearchParamsRequest> plan = plan();
        int ran = 0;
        int failed = 0;
        for (SearchParamsRequest p : plan) {
            if (nanoClock.getAsLong() - t0 >= limit) {
                break;
            }
            long q0 = nanoClock.getAsLong();
            try {
                search.searchUncached(p);
            } catch (RuntimeException e) {
                // 시간 초과 · 격벽 · 짧은 검색어 — 데우는 중이라 실패도 데운 것이다(질의가 DB 에서 돌았다).
                // 무엇이 실패했는지 한 줄씩 — 2026-12-05 운영 첫 배포에서 '실패 2' 만 남아 SQL 취소 시각으로 거꾸로 맞춰야 했다.
                // [JA] 何が失敗したか一行ずつ — 件数だけでは取消時刻から逆算するしかなかった。
                failed++;
                log.info("검색 데우기 실패: {} · {}ms · {}", describe(p), (nanoClock.getAsLong() - q0) / 1_000_000L,
                        e.getClass().getSimpleName());
            }
            ran++;
        }
        return new Result(ran, failed, plan.size() - ran, (nanoClock.getAsLong() - t0) / 1_000_000L);
    }

    /** 데울 검색 — 매일 시험(docs/106)이 5xx 를 본 모양: 카테고리 목록 · 가격 필터 · 필터 키(성별 · 사이즈) · 이름 검색. */
    // [JA] 温める検索 — 毎日の試験(docs/106)が 5xx を見た形: カテゴリ一覧 · 価格フィルター · フィルターキー(性別 · サイズ) · 名前検索。
    List<SearchParamsRequest> plan() {
        List<SearchParamsRequest> out = new ArrayList<>();
        List<Long> ids = categories.findAll().stream().map(Category::getCategoryId)
                .filter(java.util.Objects::nonNull).sorted(Comparator.naturalOrder()).limit(Math.max(categoryCount, 0)).toList();
        for (Long id : ids) {
            String c = String.valueOf(id);
            out.add(params(p -> p.setCategory(c)));
            out.add(params(p -> {
                p.setCategory(c);
                p.setLowPrice(java.math.BigDecimal.ZERO);
                p.setHighPrice(java.math.BigDecimal.valueOf(300));
            }));
            out.add(params(p -> {
                p.setCategory(c);
                p.setGender("^Men");
            }));
            out.add(params(p -> {
                p.setCategory(c);
                p.setSize("^M");
            }));
        }
        for (String term : terms) {
            if (term != null && !term.isBlank()) {
                out.add(params(p -> p.setSearch(term.strip())));
            }
        }
        return out;
    }

    /** 로그용 — 데우기가 채우는 칸만(검색어는 설정의 대표어라 그대로 적는다). */
    // [JA] ログ用 — 温めが埋める欄だけ(検索語は設定の代表語なのでそのまま書く)。
    static String describe(SearchParamsRequest p) {
        StringBuilder b = new StringBuilder();
        if (p.getCategory() != null) {
            b.append("카테고리 ").append(p.getCategory());
        }
        if (p.getLowPrice() != null || p.getHighPrice() != null) {
            b.append(b.isEmpty() ? "" : " · ").append("가격 ").append(p.getLowPrice()).append("~").append(p.getHighPrice());
        }
        if (p.getGender() != null) {
            b.append(b.isEmpty() ? "" : " · ").append("성별 ").append(p.getGender());
        }
        if (p.getSize() != null) {
            b.append(b.isEmpty() ? "" : " · ").append("사이즈 ").append(p.getSize());
        }
        if (p.getSearch() != null) {
            b.append(b.isEmpty() ? "" : " · ").append("검색어 ").append(p.getSearch());
        }
        return b.isEmpty() ? "(조건 없음)" : b.toString();
    }

    private static SearchParamsRequest params(java.util.function.Consumer<SearchParamsRequest> fill) {
        SearchParamsRequest p = new WarmupParams();
        p.setPage(1);
        p.setPageSize(20);
        p.setIncludeFilters(false);
        fill.accept(p);
        return p;
    }

    /** SearchParamsRequest 는 protected 기본 생성자 — 데우기 전용 하위 클래스. */
    // [JA] SearchParamsRequest は protected の既定コンストラクタ — 温め専用のサブクラス。
    static final class WarmupParams extends SearchParamsRequest {
        WarmupParams() {
            super();
        }
    }

    /** STARTING 이면 UP 으로 바꾸고 게이트웨이가 알 시간을 기다린다. 이미 UP(설정이 UP) · Eureka 없음이면 아무것도 안 한다. */
    // [JA] STARTING なら UP に変え、ゲートウェイが知る時間を待つ。既に UP(設定が UP) · Eureka なしなら何もしない。
    void markUp() {
        ApplicationInfoManager aim = eureka.getIfAvailable();
        if (aim == null || aim.getInfo() == null) {
            return;
        }
        if (aim.getInfo().getStatus() == InstanceStatus.UP) {
            return;
        }
        aim.setInstanceStatus(InstanceStatus.UP);
        log.info("Eureka 상태 UP — 게이트웨이가 새 등록부를 받을 때까지 {}s 기다린 뒤 준비 상태로", settle.toSeconds());
        try {
            if (!settle.isZero() && !settle.isNegative()) {
                sleeper.sleep(settle.toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
