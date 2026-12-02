package com.project.catalog_service.searchlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 자동완성 사전 표(catalog V26) — 실제 PostgreSQL 에 Flyway 로 올려, ops/69 이 넣는 모양(COPY 의 열 순서)과 읽는 SQL 을 본다.
 * [JA] 自動補完辞書の表(V26) — 実際の PostgreSQL で ops/69 が入れる形と読む SQL を見る。
 */
@Tag("containers")
@Testcontainers
@DisplayName("자동완성 사전 표(V26) — 넣기 · 무게 순서 읽기 · 출처 · 무게 제약 (PostgreSQL)")
class AutocompleteTermTablePostgresTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("productdb").withUsername("product").withPassword("testpw");

    private static DriverManagerDataSource ds;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        ds = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(ds).schemas("product").defaultSchema("product")
                .locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(ds);
    }

    @Test
    @DisplayName("ops/69 의 열 순서(term, locale, weight, source)로 넣고 무게 순서로 읽는다 · 같은 (검색어, 언어)는 하나")
    void insertAndReadInWeightOrder() {
        jdbc.update("INSERT INTO product.autocomplete_term(term, locale, weight, source) VALUES "
                + "('laptop','en',2940,'esci'),('lamp','en',30,'catalog'),('ssd','ja',1460,'esci')");
        jdbc.update("INSERT INTO product.autocomplete_term(term, locale, weight, source) VALUES ('laptop','en',5,'catalog') "
                + "ON CONFLICT (term, locale) DO UPDATE SET weight = GREATEST(product.autocomplete_term.weight, EXCLUDED.weight)");

        List<AutocompleteTerms.Term> rows = AutocompleteTerms.tableReader(ds).get();
        assertThat(rows).extracting(AutocompleteTerms.Term::term).containsExactly("laptop", "ssd", "lamp");
        assertThat(rows.get(0).weight()).isEqualTo(2940);
    }

    @Test
    @DisplayName("🔴 모르는 출처 · 무게 0 은 넣을 수 없다(사전에 아무 값이나 들어가지 않게)")
    void constraints() {
        assertThatThrownBy(() -> jdbc.update("INSERT INTO product.autocomplete_term(term, locale, weight, source) VALUES ('x','en',1,'web')"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO product.autocomplete_term(term, locale, weight, source) VALUES ('y','en',0,'esci')"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
