package com.project.delivery_service.migration;

import static org.assertj.core.api.Assertions.assertThat;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * V8 — 이미 저장된 통관번호를 비운다. 나머지 값과 열은 그대로다(옛 파드가 뜬다).
 * [JA] V8 — 保存済みの通関番号を空にする。ほかの値と列はそのまま(旧 Pod が起動できる)。
 */
@Tag("containers")
@Testcontainers
@DisplayName("V8 통관번호 비우기 — 실제 PostgreSQL")
class CustomsNumbersScrubMigrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("deliverydb").withUsername("product").withPassword("testpw");

    @Test
    @DisplayName("🔴 V7 까지의 상자에 있던 두 번호가 V8 뒤에 비고, 송장은 남는다")
    void scrubsStoredNumbers() {
        var ds = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").target("7").load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.update("insert into delivery.delivery (delivery_id, order_id, customer_id, recipient_name, recipient_phone, postal_code,"
                + " address_line1, country, created_at, updated_at) values (1, 42, 7, 'n', 'p', 'z', 'a', 'KR', now(), now())");
        jdbc.update("insert into delivery.shipment (shipment_id, delivery_id, sequence_no, tracking_number, status, international,"
                + " poll_failures, customs_clearance_no, customs_declaration_no, created_at, updated_at)"
                + " values (1, 1, 1, 'T-1', 'PENDING', true, 0, 'P-TEST', 'D-TEST', now(), now()),"
                + "        (2, 1, 2, 'T-2', 'PENDING', true, 0, null, 'D-ONLY', now(), now())");

        Flyway.configure().dataSource(ds).locations("classpath:db/migration").target("8").load().migrate();

        assertThat(jdbc.queryForObject("select count(*) from delivery.shipment"
                + " where customs_clearance_no is not null or customs_declaration_no is not null", Integer.class)).isZero();
        assertThat(jdbc.queryForList("select tracking_number from delivery.shipment order by shipment_id", String.class))
                .containsExactly("T-1", "T-2");
    }
}
