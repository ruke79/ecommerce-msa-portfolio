package com.project.catalog_service.service;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.hibernate.Session;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * 검색의 DB 작업 격벽 — 파드 안에서 동시에 DB 를 쓰는 검색 수에 상한을 두고, 자리를 얻은 뒤에야 트랜잭션(커넥션)을 연다.
 *
 * <ul>
 *   <li>검색 전체 {@code catalog.search.bulkhead.max-concurrent}(기본 3) — 풀(파드마다 5)의 나머지는 home · banners · 상품 · 장바구니 쪽 몫.
 *       단 <b>풀 − {@value #RESERVED_CONNECTIONS}</b> 을 넘지 않는다({@link #limitForPool}) — 풀이 작으면 검색 자리가 줄어든다.</li>
 *   <li>그 안에서 가격 · 색상 · 사이즈 필터 검색 {@code catalog.search.bulkhead.max-concurrent-filtered}(기본 2) — 필터 없는 검색이 한 자리는 늘 쓴다.</li>
 *   <li>자리를 {@code catalog.search.bulkhead.wait}(기본 {@value #DEFAULT_WAIT_MS}ms)까지만 기다리고, 못 얻으면 커넥션을 건드리지 않은 채 {@link Busy}(503) —
 *       캐시가 맞는 검색({@code search_cache})은 여기까지 오지 않는다.</li>
 *   <li>트랜잭션은 읽기 전용 · 시간 상한 {@code catalog.search.query-timeout-seconds}(기본 5초 — 넘으면 DB 에서 취소, SearchController 가 503).</li>
 *   <li>그 커넥션의 소켓 읽기도 상한 + {@code catalog.search.network-timeout-grace}(기본 5초)까지만 기다린다 — 커넥션이 풀로 돌아가면
 *       Hikari 가 원래 값으로 되돌린다.</li>
 * </ul>
 *
 * <p>🐛 2026-10-20 실습(상품 1,000만 · 필터 검색 비율 1, docs/83 §2.8): 시간 상한으로 질의가 몇 분씩 매달리지는 않았지만, 필터 검색 하나가
 * 개수 세기 + 목록으로 1 ~ 4초씩 커넥션을 쥐어 풀 15개(파드 3 × 5)가 늘 찼다 — 커넥션 대기 30 ~ 46, 받는 데 평균 2 ~ 3.5초, home · banners ·
 * 상품까지 5초 대기 끝에 5xx(실패 17.70% · 21.48%, 필터 검색 아닌 쪽 5xx 300여 건). 커넥션은 트랜잭션이 열릴 때 잡히므로 자리는 그 전에 얻는다.
 * 캐시 단일 계산({@code sync = true})이 같은 검색을 하나로 모은 뒤라 같은 키의 동시 요청은 자리를 하나만 쓴다.
 *
 * <p>🐛 2026-10-21 실습 8시간(mixed {@code 030018Z}, docs/83 §2.8): 끝난 뒤 쉬는 동안에도 파드 셋 모두 자리 3/3 을 스레드 셋이 쥐고
 * 있었다 — 모두 개수 세기({@code fetchOne})의 PostgreSQL 소켓 읽기(SSL)에서, 스레드는 몇 시간째. 시간 상한은 DB 에 취소 요청을 <b>새 연결로</b>
 * 보낼 뿐이라, 원래 연결이 죽었으면(노드 재부팅 · 사라진 상대 — RST 가 오지 않는다) 답이 돌아오지 않고 읽기는 깨어나지 않는다. 그 뒤로 DB 를 쓰는
 * 검색은 모두 0.2초 뒤 503 이었다(실패 4.64% — 5xx 28만 건 중 검색 셋이 27.9만), 풀(5)에도 둘만 남았다. 소켓 상한이면 그 연결은 버려지고
 * (SQLSTATE 08006 — Hikari 가 풀에서 뺀다) 자리는 돌아온다.
 *
 * <p>🐛 2026-11-30 운영 매일 트래픽 시험 첫 실행(docs/106): 운영 풀은 3(external 오버레이의 {@code DB_POOL_SIZE}) 인데 검색 자리도 3 —
 * 5초 상한까지 가는 검색 셋이 풀을 통째로 쥐어 커넥션 대기 18 ~ 21, 첫 화면 · 상품 상세가 3.8초, 그 요청들이 게이트웨이 격벽(25)을
 * 채워 상품 화면 전체가 약 1분 동안 절반쯤 503 이었다(초당 20 · 읽기만). 이 격벽이 막으려던 바로 그 일이 풀 3 에서는 한 번도 막히지 않았다 —
 * 실습은 풀 5 라 드러나지 않았다. 이제 자리 = min(설정, 풀 − 2) · 최소 1: 둘은 필터 메뉴 계산(파드마다 하나 · 최대 600초)과 home · 상품 몫.
 *
 * <p>[JA] 検索の DB 作業の隔壁 — ポッド内で同時に DB を使う検索数に上限を置き、席を得てからトランザクション(接続)を開く。席を待てなければ
 * 接続に触れずに 503。1,000 万商品のフィルター検索が接続を 1〜4 秒ずつ握ってプール全体が埋まり、home・商品まで 5xx だった。
 *      その接続のソケット読み取りにも上限を置く — 時間上限の取り消しは別接続で送るだけなので、元の接続が死んでいると読み取りが永遠に
 *      起きず、席が戻らなかった(8 時間実習で全ポッドの席 3/3 が数時間ふさがった)。
 */
@Slf4j
@Component
public class SearchBulkhead {

    /** 자리를 못 얻었다 — 커넥션은 잡지 않았다(SearchController 가 503 · Retry-After). */
    // [JA] 枠を得られなかった — コネクションは取っていない(SearchController が 503・Retry-After)。
    public static class Busy extends RuntimeException {
        private final String limit;

        Busy(String limit) {
            super("search bulkhead full: " + limit, null, false, false);
            this.limit = limit;
        }

        public String getLimit() {
            return limit;
        }
    }

    /** 검색이 가져가지 못하는 커넥션 수 — 필터 메뉴 계산 하나 + home · 상품 · 배너 하나. [JA] 検索が使えない接続数 — フィルターメニューの計算一つ + home · 商品 · バナー一つ。 */
    static final int RESERVED_CONNECTIONS = 2;

    private final TransactionOperations transaction;
    /** 짧은 이름 검색어(trigram 인덱스를 못 쓰는 1 ~ 2 글자) 몫 — 시간 상한이 짧다({@link #runShortTerm}). [JA] 短い名前検索語(trigram インデックスが使えない 1 〜 2 文字)の分 — 時間上限が短い({@link #runShortTerm})。 */
    private final TransactionOperations shortTermTransaction;
    private final Semaphore all;
    private final Semaphore filtered;
    /** 검색 전체 자리 수(지표 · 시험용). [JA] 検索全体の枠数(指標 · 試験用)。 */
    private final int seats;
    /**
     * 자리를 기다리는 기본 상한(ms).
     *
     * <p>🐛 2026-12-04 운영(손님 화면): 필터를 고르고 검색이 끝나기 전에 다른 메뉴를 고르면 "サーバーが一時的に応答していません" — 화면이
     * 버린 앞 요청도 서버에서는 끝까지 돌며 자리를 쥐고(필터 검색 자리 2 · 파드 하나), 새 요청은 200ms 만 기다린 뒤 503 이었다.
     * 200ms 는 검색 하나가 0.6 ~ 5초이던 때의 값 — PostgreSQL 메모리(docs/106 §9) · 필터 먼저 읽기 뒤 검색은 대부분 0.1초 안팎이라
     * 앞 요청이 곧 끝난다. 기다리는 동안 쥐는 것은 톰캣 스레드뿐(커넥션은 자리를 얻은 뒤에 연다). 화면은 그래도 받은 503 을 한 번
     * 다시 보낸다(browse.jsx fetchBrowsePage).
     * [JA] 席を待つ既定の上限。画面が捨てた前の要求もサーバーでは最後まで走り席を握る — 200ms だけ待って 503 だった。今の検索は
     *      ほとんど 0.1 秒前後なので前の要求がすぐ終わる。待つ間に握るのは Tomcat スレッドだけ(接続は席を得てから開く)。
     */
    static final long DEFAULT_WAIT_MS = 1500;

    private final long waitNanos;
    private final Counter rejectedAll;
    private final Counter rejectedFiltered;

    @Autowired
    public SearchBulkhead(PlatformTransactionManager transactionManager,
            @Value("${catalog.search.query-timeout-seconds:5}") int timeoutSeconds,
            @Value("${catalog.search.bulkhead.max-concurrent:3}") int maxConcurrent,
            @Value("${catalog.search.bulkhead.max-concurrent-filtered:2}") int maxFiltered,
            @Value("${catalog.search.bulkhead.wait:" + DEFAULT_WAIT_MS + "ms}") Duration wait,
            @Value("${catalog.search.network-timeout-grace:5s}") Duration networkGrace,
            @Value("${catalog.search.short-term-timeout-seconds:1}") int shortTermTimeoutSeconds,
            @Value("${spring.datasource-data.hikari.maximum-pool-size:5}") int poolSize,
            MeterRegistry registry) {
        this(readOnly(transactionManager, timeoutSeconds, networkGrace),
                readOnly(transactionManager, Math.max(1, Math.min(shortTermTimeoutSeconds, timeoutSeconds)), networkGrace),
                limitForPool(maxConcurrent, poolSize), maxFiltered, wait, registry);
        int limit = limitForPool(maxConcurrent, poolSize);
        if (limit < maxConcurrent) {
            log.warn("검색 격벽: 동시 {} — 설정 {} 이 풀 {} 에서 home · 상품 · 필터 메뉴 몫({})을 남기지 못해 줄였다(필터 검색 {})",
                    limit, maxConcurrent, poolSize, RESERVED_CONNECTIONS, Math.min(maxFiltered, limit));
        } else {
            log.info("검색 격벽: 동시 {} · 필터 검색 {} (풀 {})", limit, Math.min(maxFiltered, limit), poolSize);
        }
    }

    /**
     * 검색 자리 = min(설정, 풀 − {@value #RESERVED_CONNECTIONS}) · 최소 1. 풀 5 → 3(설정 그대로), 풀 4 → 2, 풀 3 → 1.
     * [JA] 検索の席 = min(設定, プール − 2)・最低 1 — 小さいプールで検索がプール全体を握らないように。
     */
    static int limitForPool(int configured, int poolSize) {
        return Math.max(1, Math.min(configured, poolSize - RESERVED_CONNECTIONS));
    }

    SearchBulkhead(TransactionOperations transaction, int maxConcurrent, int maxFiltered, Duration wait, MeterRegistry registry) {
        this(transaction, transaction, maxConcurrent, maxFiltered, wait, registry);
    }

    SearchBulkhead(TransactionOperations transaction, TransactionOperations shortTermTransaction, int maxConcurrent, int maxFiltered,
            Duration wait, MeterRegistry registry) {
        this.transaction = transaction;
        this.shortTermTransaction = shortTermTransaction;
        this.seats = Math.max(1, maxConcurrent);
        this.all = new Semaphore(seats, true);
        this.filtered = new Semaphore(Math.max(1, Math.min(maxFiltered, maxConcurrent)), true);
        this.waitNanos = Math.max(0, wait.toNanos());
        this.rejectedAll = counter(registry, "all");
        this.rejectedFiltered = counter(registry, "filtered");
    }

    int seats() {
        return seats;
    }

    private static TransactionOperations readOnly(PlatformTransactionManager transactionManager, int timeoutSeconds, Duration networkGrace) {
        if (!(transactionManager instanceof JpaTransactionManager jpa) || jpa.getEntityManagerFactory() == null) {
            throw new IllegalStateException("검색 격벽은 JPA 트랜잭션 관리자가 필요하다: " + transactionManager.getClass().getName());
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        template.setTimeout(timeoutSeconds);
        int socketMillis = (int) Math.min(Integer.MAX_VALUE, Duration.ofSeconds(timeoutSeconds).plus(networkGrace).toMillis());
        return new TransactionOperations() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                RuntimeException[] failure = new RuntimeException[1];
                try {
                    return template.execute(status -> {
                        boundSocketReads(jpa, socketMillis);
                        try {
                            return action.doInTransaction(status);
                        } catch (RuntimeException e) {
                            failure[0] = e;
                            throw e;
                        }
                    });
                } catch (RuntimeException e) {
                    // 버려진 연결에서는 롤백도 실패한다('Unable to rollback') — 그 예외가 원래 원인(소켓 시간 초과)을 덮지 않게 한다
                    // [JA] 捨てられた接続ではロールバックも失敗する('Unable to rollback') — その例外が元の原因(ソケットタイムアウト)を覆わないようにする
                    if (failure[0] != null && e != failure[0]) {
                        failure[0].addSuppressed(e);
                        throw failure[0];
                    }
                    throw e;
                }
            }
        };
    }

    /**
     * 이 트랜잭션의 커넥션에 소켓 읽기 상한을 건다({@link java.sql.Connection#setNetworkTimeout}) — 넘으면 PgJDBC 가 연결을 버리고 08006.
     * Hikari 는 바꾼 값을 기억했다가 커넥션이 풀로 돌아올 때 되돌린다(다른 요청 · 필터 메뉴 계산 600초에는 번지지 않는다).
     *
     * <p>[JA] このトランザクションのコネクションにソケット読み取りの上限をかける({@link java.sql.Connection#setNetworkTimeout}) — 超えると PgJDBC が接続を捨てて 08006。
     * Hikari は変えた値を覚えておき、コネクションがプールに戻るときに元に戻す(他のリクエスト・フィルタメニュー計算の 600 秒には波及しない)。
     */
    private static void boundSocketReads(JpaTransactionManager jpa, int millis) {
        EntityManagerFactoryUtils.getTransactionalEntityManager(jpa.getEntityManagerFactory()).unwrap(Session.class)
                .doWork(connection -> connection.setNetworkTimeout(Runnable::run, millis));
    }

    private static Counter counter(MeterRegistry registry, String limit) {
        return Counter.builder("catalog.search.bulkhead.rejected")
                .description("검색 격벽이 자리를 못 줘 503 으로 돌려보낸 수 — all(검색 전체) · filtered(필터 검색)")
                .tag("limit", limit)
                .register(registry);
    }

    /**
     * 자리를 얻고(필터 검색이면 두 자리) 읽기 전용 · 시간 상한 트랜잭션 안에서 {@code search} 를 돌린다.
     *
     * @throws Busy 기다림 상한 안에 자리를 못 얻었다 — 커넥션을 잡기 전이다
     *
     * <p>[JA] 枠を得て(フィルタ検索なら二枠)、読み取り専用・時間上限付きトランザクションの中で {@code search} を回す。
     * Busy: 待ち時間の上限内に枠を得られなかった — コネクションを取る前である。
     */
    public <T> T run(boolean filteredSearch, Supplier<T> search) {
        return run(transaction, filteredSearch, search);
    }

    /**
     * {@link #run} 과 같은 자리 · 같은 격벽이되 시간 상한이 짧다({@code catalog.search.short-term-timeout-seconds}, 기본 1초) — 짧은 이름
     * 검색어(SearchService.shortNameTerm)는 trigram 인덱스가 거르지 못해 상품을 끝까지 훑는다.
     *
     * <p>🐛 2026-11-28 운영 HAR: 일본어 두 글자 이름 검색이 5초 상한에 걸려 503 두 번(5.05초) — 실습 1,000만에서 `財布` 는 30초를 넘겼고
     * `シャツ`(세 글자)는 인덱스로 1.7ms. 5초 동안 검색 격벽 자리(파드마다 3)와 커넥션을 쥐어 다른 검색까지 막을 수 있었다.
     * [JA] 短い名前検索語(trigram 索引が使えない 1 〜 2 文字)は時間上限を短く — 2026-11-28 本番で日本語二文字が 5 秒で 503 だった。
     */
    public <T> T runShortTerm(boolean filteredSearch, Supplier<T> search) {
        return run(shortTermTransaction, filteredSearch, search);
    }

    private <T> T run(TransactionOperations tx, boolean filteredSearch, Supplier<T> search) {
        long deadline = System.nanoTime() + waitNanos;
        if (filteredSearch && !acquire(filtered, deadline)) {
            throw busy(rejectedFiltered, "filtered");
        }
        try {
            if (!acquire(all, deadline)) {
                throw busy(rejectedAll, "all");
            }
            try {
                return tx.execute(status -> search.get());
            } finally {
                all.release();
            }
        } finally {
            if (filteredSearch) {
                filtered.release();
            }
        }
    }

    private static boolean acquire(Semaphore permits, long deadlineNanos) {
        try {
            return permits.tryAcquire(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Busy busy(Counter counter, String limit) {
        counter.increment();
        // 몰릴 때는 초당 수백 건이다 — 수는 지표(catalog_search_bulkhead_rejected_total)로 본다
        // [JA] 集中するときは毎秒数百件になる — 件数はメトリクス(catalog_search_bulkhead_rejected_total)で見る
        log.debug("검색 격벽이 찼다 — 503 limit={}", limit);
        return new Busy(limit);
    }
}
