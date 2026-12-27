package com.project.common.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.common.audit.AdminAuditLog.Outcome;

/**
 * 여섯 서비스의 감사 표 마이그레이션 — 실제 PostgreSQL 에서 쌓이고, 고치기 · 지우기 · 비우기는 거절된다.
 *
 * <p>[JA] 六つのサービスの監査テーブルのマイグレーション — 本物の PostgreSQL で追記でき、更新 · 削除 · 空にすることは拒否される。
 */
@Tag("containers")
@Testcontainers
@DisplayName("관리자 감사 표 (PostgreSQL)")
class AdminAuditTablePostgresTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @ParameterizedTest(name = "{0} — {1}.admin_audit")
    @CsvSource({ "order,orders", "coupon,coupon", "catalog,product", "delivery,delivery", "notification,notification", "user,users" })
    @DisplayName("🔴 쌓기만 된다 — UPDATE · DELETE · TRUNCATE 거절, 같은 요청의 결과는 한 번")
    void appendOnly(String module, String schema) throws Exception {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(postgres.getJdbcUrl());
        ds.setUser(postgres.getUsername());
        ds.setPassword(postgres.getPassword());
        String table = schema + ".admin_audit";
        Path sql;
        try (Stream<Path> files = Files.list(repoRoot().resolve(module + "-service/src/main/resources/db/migration"))) {
            sql = files.filter(p -> p.toString().endsWith("__admin_audit.sql")).findFirst().orElseThrow();
        }
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
            st.execute(Files.readString(sql));

            AdminAuditLog log = new AdminAuditLog(ds, table);
            UUID id = UUID.randomUUID();
            log.attempt(id, "7", "ORDER_REFUND", "가".repeat(500), "d\u0000", null);
            log.result(id, "7", "ORDER_REFUND", "T-1", null, Outcome.OK, 200, null, "trace");
            log.attempt(UUID.randomUUID(), "7", "ORDER_REFUND", null, null, null);
            assertThatThrownBy(() -> log.result(id, "7", "ORDER_REFUND", "T-1", null, Outcome.OK, 200, null, null))
                    .isInstanceOf(SQLException.class).hasMessageContaining("admin_audit_once");

            for (String change : new String[] { "UPDATE " + table + " SET actor_id = '8'", "DELETE FROM " + table, "TRUNCATE " + table }) {
                assertThatThrownBy(() -> st.execute(change)).as(change).hasMessageContaining("append-only");
            }
            try (ResultSet rs = st.executeQuery("SELECT count(*), count(DISTINCT request_id), count(outcome), max(length(target)) FROM " + table)) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(3);
                assertThat(rs.getInt(2)).isEqualTo(2);
                assertThat(rs.getInt(3)).isEqualTo(1);
                assertThat(rs.getInt(4)).isEqualTo(200);
            }
        }
    }
}
