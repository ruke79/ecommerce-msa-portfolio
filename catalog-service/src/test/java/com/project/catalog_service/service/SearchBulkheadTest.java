package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * 검색 격벽 — 전체 3 · 필터 검색 2, 자리를 못 얻으면 트랜잭션을 열지 않고 {@link SearchBulkhead.Busy}.
 *
 * <p>🐛 2026-10-20 실습(상품 1,000만 · 필터 검색 비율 1): 필터 검색이 커넥션을 1 ~ 4초씩 쥐어 풀 15개가 늘 찼고 home · 상품까지 5xx 였다.
 * 실제 풀 · 잠금으로 보는 쪽은 SearchFacetsTimeoutIntegrationTest.
 *
 * <p>[JA] 検索の隔壁 — 全体 3・フィルター検索 2、席を得られなければトランザクションを開かずに {@link SearchBulkhead.Busy}。
 *
 * <p>[JA] 2026-10-20 実習(商品 1,000 万 · フィルター検索比率 1): フィルター検索が接続を 1 〜 4 秒ずつ握ってプール 15 本が常に埋まり、home · 商品まで 5xx だった。
 * 実際のプール · ロックで確かめるのは SearchFacetsTimeoutIntegrationTest。
 *
 * <p>[JA] 検索の隔壁 — 全体 3・フィルター検索 2、席を得られなければトランザクションを開かずに Busy。
 *
 * <p>[JA] 検索の隔壁 — 全体 3・フィルター検索 2、席を得られなければトランザクションを開かずに Busy。
 */
@DisplayName("검색 격벽 — 전체 3 · 필터 검색 2 · 넘치면 트랜잭션 전에 거절")
class SearchBulkheadTest {

    /** 상한 없음 · 트랜잭션 없음 — 격벽과 상관없는 SearchService 단위 테스트용. */
    // [JA] 上限なし・トランザクションなし — バルクヘッドと関係ない SearchService 単体テスト用。
    static SearchBulkhead direct() {
        return new SearchBulkhead(TransactionOperations.withoutTransaction(), 1_000, 1_000, Duration.ZERO, new SimpleMeterRegistry());
    }

    /** 트랜잭션을 연 횟수를 센다 — 거절된 검색은 열지 않아야 한다(= 커넥션을 잡지 않는다). */
    // [JA] トランザクションを開いた回数を数える — 拒否された検索は開いてはならない(= コネクションを取らない)。
    static class CountingTransactions implements TransactionOperations {
        final AtomicInteger opened = new AtomicInteger();

        @Override
        public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> action) {
            opened.incrementAndGet();
            return action.doInTransaction(null);
        }
    }

    @Test
    @DisplayName("🔴 검색 자리는 풀 − 2 를 넘지 않는다 — 풀 3(운영)이면 1 · 4 면 2 · 5 이상이면 설정(3) 그대로, 최소 1")
    void searchSeatsLeaveConnectionsForHomeAndProducts() {
        // 🐛 2026-11-30 운영 매일 시험: 풀 3 · 검색 자리 3 — 5초 검색 셋이 풀을 통째로 쥐어 첫 화면 · 상품이 3.8초, 게이트웨이 격벽이 차 503
        // [JA] 🐛 2026-11-30 本番の毎日の試験: プール 3 · 検索枠 3 — 5 秒の検索三つがプールを丸ごと握り、トップ · 商品が 3.8 秒、ゲートウェイのバルクヘッドが埋まって 503
        assertThat(SearchBulkhead.limitForPool(3, 3)).isEqualTo(1);
        assertThat(SearchBulkhead.limitForPool(3, 4)).isEqualTo(2);
        assertThat(SearchBulkhead.limitForPool(3, 5)).isEqualTo(3);
        assertThat(SearchBulkhead.limitForPool(3, 20)).isEqualTo(3);
        assertThat(SearchBulkhead.limitForPool(3, 2)).as("풀이 더 작아도 검색은 하나는 돈다").isEqualTo(1);
        assertThat(SearchBulkhead.limitForPool(1, 10)).isEqualTo(1);
    }

    @Test
    @DisplayName("🔴 스프링이 만드는 격벽은 검색 데이터소스(datasource-data)의 풀 크기를 읽는다 — 키가 yml 과 같고, 그 값으로 자리를 줄인다")
    void springConstructorReadsTheSearchPoolSize() throws Exception {
        java.lang.reflect.Constructor<?> spring = java.util.Arrays.stream(SearchBulkhead.class.getDeclaredConstructors())
                .filter(c -> c.isAnnotationPresent(org.springframework.beans.factory.annotation.Autowired.class)).findFirst().orElseThrow();
        List<String> keys = new ArrayList<>();
        for (java.lang.annotation.Annotation[] annotations : spring.getParameterAnnotations()) {
            for (java.lang.annotation.Annotation a : annotations) {
                if (a instanceof org.springframework.beans.factory.annotation.Value v) {
                    keys.add(v.value());
                }
            }
        }
        assertThat(keys).as("풀 크기를 읽는다").contains("${spring.datasource-data.hikari.maximum-pool-size:5}");
        String yml = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/application-local.yml"));
        assertThat(yml).as("그 키가 검색 데이터소스의 풀 크기(DB_POOL_SIZE)다")
                .containsPattern("(?s)\\n  datasource-data:\\n.*?\\n    hikari:\\n.*?\\n      pool-name: catalog-data\\n      maximum-pool-size: \\$\\{DB_POOL_SIZE:5}");

        // 스프링 생성자 그대로 — 운영 풀 3 이면 자리 1, 풀 5 면 설정(3)
        // [JA] Spring のコンストラクタそのまま — 本番プール 3 なら枠 1、プール 5 なら設定値(3)
        jakarta.persistence.EntityManagerFactory emf = org.mockito.Mockito.mock(jakarta.persistence.EntityManagerFactory.class);
        org.springframework.orm.jpa.JpaTransactionManager jpa = new org.springframework.orm.jpa.JpaTransactionManager(emf);
        assertThat(new SearchBulkhead(jpa, 5, 3, 2, Duration.ofMillis(200), Duration.ofSeconds(5), 1, 3, new SimpleMeterRegistry()).seats())
                .as("풀 3").isEqualTo(1);
        assertThat(new SearchBulkhead(jpa, 5, 3, 2, Duration.ofMillis(200), Duration.ofSeconds(5), 1, 5, new SimpleMeterRegistry()).seats())
                .as("풀 5").isEqualTo(3);

        // 풀 3 의 격벽 — 검색 하나가 돌면 둘째는 트랜잭션(커넥션) 전에 거절
        // [JA] プール 3 のバルクヘッド — 検索一つが動いていれば二つ目はトランザクション(接続)の前に拒否
        CountingTransactions tx = new CountingTransactions();
        SearchBulkhead bulkhead = new SearchBulkhead(tx, SearchBulkhead.limitForPool(3, 3), 2, Duration.ofMillis(50), new SimpleMeterRegistry());
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> slow = pool.submit(() -> bulkhead.run(false, () -> {
                inside.countDown();
                await(release);
                return "slow";
            }));
            assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> bulkhead.run(false, () -> "second")).isInstanceOf(SearchBulkhead.Busy.class);
            assertThat(tx.opened.get()).as("풀 3 에서 검색이 쥐는 커넥션은 하나").isEqualTo(1);
            release.countDown();
            assertThat(slow.get(5, TimeUnit.SECONDS)).isEqualTo("slow");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("🔴 필터 검색은 두 개까지 — 셋째는 기다림 상한(0.1초) 뒤 Busy · 트랜잭션을 열지 않는다, 그동안 필터 없는 검색은 돈다")
    void filteredSearchesAreCappedAtTwo() throws Exception {
        CountingTransactions tx = new CountingTransactions();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SearchBulkhead bulkhead = new SearchBulkhead(tx, 3, 2, Duration.ofMillis(100), registry);
        CountDownLatch inside = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<String>> running = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                running.add(pool.submit(() -> bulkhead.run(true, () -> {
                    inside.countDown();
                    await(release);
                    return "slow";
                })));
            }
            assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();

            long start = System.nanoTime();
            assertThatThrownBy(() -> bulkhead.run(true, () -> "third"))
                    .isInstanceOfSatisfying(SearchBulkhead.Busy.class, b -> assertThat(b.getLimit()).isEqualTo("filtered"));
            assertThat(Duration.ofNanos(System.nanoTime() - start).toMillis()).as("기다림 상한까지만").isLessThan(2_000);
            assertThat(tx.opened.get()).as("거절된 검색은 트랜잭션(커넥션)을 열지 않았다").isEqualTo(2);

            assertThat(bulkhead.run(false, () -> "plain")).as("전체 3 중 남은 한 자리").isEqualTo("plain");
            assertThat(registry.get("catalog.search.bulkhead.rejected").tag("limit", "filtered").counter().count()).isEqualTo(1.0);

            release.countDown();
            for (Future<String> f : running) {
                assertThat(f.get(5, TimeUnit.SECONDS)).isEqualTo("slow");
            }
            assertThat(bulkhead.run(true, () -> "again")).as("끝나면 자리가 돌아온다").isEqualTo("again");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("🔴 검색 전체는 세 개까지 — 필터 없는 검색 셋이 쥐고 있으면 넷째는 Busy(all)")
    void allSearchesAreCappedAtThree() throws Exception {
        CountingTransactions tx = new CountingTransactions();
        SearchBulkhead bulkhead = new SearchBulkhead(tx, 3, 2, Duration.ofMillis(50), new SimpleMeterRegistry());
        CountDownLatch inside = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            for (int i = 0; i < 3; i++) {
                pool.submit(() -> bulkhead.run(false, () -> {
                    inside.countDown();
                    await(release);
                    return null;
                }));
            }
            assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> bulkhead.run(false, () -> "fourth"))
                    .isInstanceOfSatisfying(SearchBulkhead.Busy.class, b -> assertThat(b.getLimit()).isEqualTo("all"));
            assertThatThrownBy(() -> bulkhead.run(true, () -> "filtered"))
                    .as("필터 검색 자리를 얻어도 전체가 차면 거절 — 필터 자리는 돌려준다").isInstanceOf(SearchBulkhead.Busy.class);
            assertThat(tx.opened.get()).isEqualTo(3);
        } finally {
            release.countDown();
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
        // 위의 거절에서 필터 자리가 새지 않았다 — 두 개가 그대로 있다
        // [JA] 上の拒否でフィルタ枠が漏れていない — 二つがそのまま残っている
        CountDownLatch hold = new CountDownLatch(1);
        ExecutorService two = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch in = new CountDownLatch(2);
            for (int i = 0; i < 2; i++) {
                two.submit(() -> bulkhead.run(true, () -> {
                    in.countDown();
                    await(hold);
                    return null;
                }));
            }
            assertThat(in.await(5, TimeUnit.SECONDS)).as("필터 자리 둘이 모두 남아 있다").isTrue();
        } finally {
            hold.countDown();
            two.shutdownNow();
        }
    }

    @Test
    @DisplayName("검색이 실패해도 자리를 돌려준다")
    void permitsAreReleasedOnFailure() {
        SearchBulkhead bulkhead = new SearchBulkhead(new CountingTransactions(), 1, 1, Duration.ZERO, new SimpleMeterRegistry());
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> bulkhead.run(true, () -> {
                throw new IllegalStateException("query failed");
            })).isInstanceOf(IllegalStateException.class);
        }
        assertThat(bulkhead.run(true, () -> "ok")).isEqualTo("ok");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("🔴 기본 대기(DEFAULT_WAIT_MS)면 앞 필터 검색 둘이 0.4초 뒤 끝날 때 셋째는 503 이 아니라 자리를 얻는다 — 예전 200ms 는 Busy(2026-12-04 운영 메뉴 연달아 고르기)")
    void defaultWaitOutlastsShortSearches() throws Exception {
        assertThat(SearchBulkhead.DEFAULT_WAIT_MS).as("검색 하나가 0.1초 안팎인 지금, 앞 요청 몇 개가 끝날 시간").isGreaterThanOrEqualTo(1_000);
        SearchBulkhead bulkhead = new SearchBulkhead(new CountingTransactions(), 3, 2, Duration.ofMillis(SearchBulkhead.DEFAULT_WAIT_MS),
                new SimpleMeterRegistry());
        CountDownLatch inside = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 2; i++) {
                pool.submit(() -> bulkhead.run(true, () -> {
                    inside.countDown();
                    try {
                        Thread.sleep(400);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return "earlier";
                }));
            }
            assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(bulkhead.run(true, () -> "latest")).as("앞 요청이 끝나기를 기다렸다가 자리를 얻는다").isEqualTo("latest");
        } finally {
            pool.shutdownNow();
        }
    }
}
