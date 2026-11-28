package com.project.catalog_service.searchlog;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 검색 기록 집계 표(catalog V25) — 실제 PostgreSQL 에 Flyway 로 V25 까지 올려, 묶음 더하기 · 출처 세기 · 보존 · 상품 확인 SQL 을 본다.
 * [JA] 検索ログの集計表 — 実際の PostgreSQL に V25 まで上げ、束の加算 · 出所の数え · 保存 · 商品確認の SQL を見る。
 */
@Tag("containers")
@Testcontainers
@DisplayName("검색 기록 집계 표 — 묶음 upsert · 한 주 안의 서로 다른 출처 · 보존 · 상품 확인 (PostgreSQL)")
class SearchLogStorePostgresTest {

    @Container
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("productdb")
                    .withUsername("product")
                    .withPassword("testpw");

    private static DriverManagerDataSource ds;
    private static JdbcTemplate jdbc;
    private SearchLogStore store;

    /** 2026-11-23(월) ~ 29(일) 의 한 주, 다음 주는 30(월) 부터. [JA] 2026-11-23(月) 〜 29(日) の一週、次の週は 30(月) から。 */
    private static final long MON = Instant.parse("2026-11-23T10:00:00Z").toEpochMilli();
    private static final long WED = Instant.parse("2026-11-25T10:00:00Z").toEpochMilli();
    private static final long NEXT_MON = Instant.parse("2026-11-30T10:00:00Z").toEpochMilli();

    @BeforeAll
    static void migrate() {
        ds = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(ds).schemas("product").defaultSchema("product")
                .locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(ds);
    }

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE product.search_term_daily, product.search_term_origin, product.search_blocklist");
        store = new SearchLogStore(ds, new DataSourceTransactionManager(ds));
    }

    private static String origin(int n) {
        return String.format("%032x", n);
    }

    private static SearchPerformedEvent ev(String term, int origin, boolean zero, long at) {
        return new SearchPerformedEvent(term, origin(origin), zero, at);
    }

    @Test
    @DisplayName("묶음 안 · 묶음 사이 모두 날짜 · 검색어마다 더한다(0건 수 포함)")
    void upsertsCounts() {
        store.record(List.of(ev("dress", 1, false, MON), ev("dress", 2, true, MON), ev("coat", 1, false, WED)));
        store.record(List.of(ev("dress", 3, false, MON)));
        LocalDate since = LocalDate.parse("2026-11-23");
        assertThat(store.top(since, 10, false)).containsExactly(
                new SearchLogStore.TermCount("dress", 3, 1), new SearchLogStore.TermCount("coat", 1, 0));
        assertThat(store.top(since, 10, true)).containsExactly(new SearchLogStore.TermCount("dress", 3, 1));
        assertThat(store.totals(since)).isEqualTo(new SearchLogStore.Totals(4, 1));
    }

    @Test
    @DisplayName("후보는 한 주 안에서 서로 다른 출처 N 개 이상 — 한 출처가 여러 주 · 여러 번 찾아도 1")
    void distinctOriginsWithinAWeek() {
        List<SearchPerformedEvent> batch = new ArrayList<>();
        for (int o = 1; o <= 5; o++) {
            batch.add(ev("red dress", o, false, WED));
        }
        // 한 사람이 'spam' 을 다섯 주에 걸쳐 — 소금이 주마다 바뀌어 해시는 다섯 개지만 주마다 1 이라 후보가 되지 못한다
        // [JA] 一人が 'spam' を五週にわたって — 塩が週ごとに変わりハッシュは五つだが週ごとに 1 なので候補になれない
        for (int w = 0; w < 5; w++) {
            for (int i = 0; i < 4; i++) {
                batch.add(ev("spam", 100 + w, false, MON + w * 7L * 86_400_000L));
            }
        }
        // 넷뿐인 검색어
        // [JA] 四つだけの検索語
        for (int o = 1; o <= 4; o++) {
            batch.add(ev("wool coat", o, false, WED));
        }
        store.record(batch);
        assertThat(store.popular(LocalDate.parse("2026-11-01"), 5, 10))
                .containsExactly(new SearchLogStore.Popular("red dress", 5, 5));
        assertThat(store.popular(LocalDate.parse("2026-11-01"), 4, 10)).extracting(SearchLogStore.Popular::term)
                .containsExactly("red dress", "wool coat");
    }

    @Test
    @DisplayName("보존 — 기준일 앞의 날짜 · 주만 지운다")
    void purge() {
        store.record(List.of(ev("dress", 1, false, MON), ev("dress", 1, false, NEXT_MON)));
        assertThat(store.purgeBefore(LocalDate.parse("2026-11-30"))).isEqualTo(2);
        assertThat(store.top(LocalDate.parse("2026-01-01"), 10, false)).containsExactly(new SearchLogStore.TermCount("dress", 1, 0));
    }

    @Test
    @DisplayName("금칙어 넣기 · 고치기 · 빼기")
    void blocklist() {
        store.block("spamword", "광고");
        store.block("spamword", "광고 2");
        assertThat(store.blockedTerms()).containsExactly("spamword");
        assertThat(store.unblock("spamword")).isTrue();
        assertThat(store.unblock("spamword")).isFalse();
    }

    @Test
    @DisplayName("상품 확인 — 이름 비교(search_key · NFKC)로 살아 있는 상품만, % · _ 는 글자로")
    void productMatcher() {
        jdbc.update("insert into product.category (category_id, category_name, slug) values (9700, 'sl', 'sl')");
        jdbc.update("insert into product.product (product_id, category_id, name, slug, brand, status, rating, version) "
                + "values (9701, 9700, 'Red Dress 100%', 'rd', 'b', 'ACTIVE', 0, 0), "
                + "(9702, 9700, 'Gone Coat', 'gc', 'b', 'DELETED', 0, 0)");
        var has = SearchSuggestionCandidates.productMatcher(ds);
        assertThat(has.test("red dress")).isTrue();
        assertThat(has.test("ｒｅｄ ｄｒｅｓｓ")).isTrue();
        assertThat(has.test("100%")).isTrue();
        assertThat(has.test("gone coat")).isFalse();
        assertThat(has.test("r_d")).isFalse();
        assertThat(has.test("zzqqxx")).isFalse();
    }
}
