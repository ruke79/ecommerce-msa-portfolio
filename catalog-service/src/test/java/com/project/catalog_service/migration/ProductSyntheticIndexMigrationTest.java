package com.project.catalog_service.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.catalog_service.repository.jpa.data.ProductRepository;

/**
 * 합성 상품 재고 채우기가 합성 상품만 읽는다(V38, 실제 PostgreSQL · 저장소의 질의 그대로).
 *
 * <p>운영과 같은 순서로 만든다 — 상품이 이미 많은 표에 V36 이 열을 더하고, 그 열의 통계는 없다.
 *
 * <p>[JA] 合成商品の在庫補充が合成商品だけを読む(V38)。本番と同じ順 — 商品が多い表に V36 が列を足し、その列の統計はない。
 */
@Tag("containers")
@Testcontainers
@DisplayName("합성 상품 부분 인덱스 (V38, PostgreSQL)")
class ProductSyntheticIndexMigrationTest {

    @Container
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("productdb")
                    .withUsername("product")
                    .withPassword("testpw")
                    // 통계는 이 시험이 정한다 — 자동 ANALYZE 가 끼어들면 결과가 때마다 다르다. [JA] 統計はこのテストが決める。
                    .withCommand("postgres", "-c", "autovacuum=off");

    private void migrateTo(String target) {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                // 운영(application.yml)과 같게 — 정하지 않으면 product 스키마가 생긴 뒤 이력을 잃고 V1 부터 다시 돈다(FlywayHistorySchemaTest).
                // [JA] 本番と同じ。決めないと product スキーマの作成後に履歴を見失い V1 からやり直す。
                .defaultSchema("product")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .target(target)
                .load().migrate();
    }

    @Test
    @DisplayName("🔴 V37: 재고 채우기가 상품 · SKU · 사이즈 표를 통째로 → V38: 합성 상품만 — 진짜 상품의 수량은 그대로")
    void restockReadsOnlySyntheticProducts() throws Exception {
        String restock = ProductRepository.class.getMethod("restockSynthetic", int.class).getAnnotation(Query.class).value()
                .replace(":quantity", "100");

        migrateTo("35");
        try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            // 행마다 도는 필터 키 · 가격 범위 트리거(V31 · V34)를 넣는 동안만 끈다 — 3만 행에 90초였다.
            // [JA] 行ごとのトリガーは投入の間だけ止める(3 万行で 90 秒かかった)。
            exec(db, "set session_replication_role = replica");
            exec(db, "insert into product.category (category_id, category_name, slug) values (1, 'c', 'c')");
            exec(db, "insert into product.product_color (color_id, color) values (1, 'red')");
            exec(db, "insert into product.product (product_id, category_id, name, slug, status, rating, version) "
                    + "select g, 1, 'p' || g, 'p-' || g, 'ACTIVE', 0, 0 from generate_series(1, 30000) g");
            exec(db, "insert into product.product_sku (skuproduct_id, product_id, color_id, sku, discount, sold, version) "
                    + "select g, g, 1, 's' || g, 0, 0, 0 from generate_series(1, 30000) g");
            exec(db, "insert into product.product_size (size_id, skuproduct_id, size, price, quantity, version) "
                    + "select g, g, 'M', 10, 5, 0 from generate_series(1, 30000) g");
            exec(db, "set session_replication_role = origin");
            exec(db, "analyze");

            migrateTo("37");
            assertThat(plan(db, restock)).as("V37 — 상품 몇 개를 찾으려고 표를 모두 읽는다").contains("Seq Scan on product p");

            migrateTo("latest");
            exec(db, "update product.product set synthetic = true where product_id in (7, 15000, 29999)");
            assertThat(plan(db, restock)).as("V38 — 합성 상품에서 출발해 그 SKU · 사이즈만")
                    .contains("idx_product_synthetic").doesNotContain("Seq Scan");

            assertThat(update(db, restock)).as("합성 상품 셋의 사이즈만").isEqualTo(3);
            assertThat(scalar(db, "select count(*) from product.product_size where quantity = 5")).isEqualTo(29997);
        }
    }

    private static String plan(Connection db, String sql) throws SQLException {
        StringBuilder out = new StringBuilder();
        try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery("explain " + sql)) {
            while (rs.next()) {
                out.append(rs.getString(1)).append('\n');
            }
        }
        return out.toString();
    }

    private static void exec(Connection db, String sql) throws SQLException {
        try (Statement st = db.createStatement()) {
            st.execute(sql);
        }
    }

    private static int update(Connection db, String sql) throws SQLException {
        try (Statement st = db.createStatement()) {
            return st.executeUpdate(sql);
        }
    }

    private static long scalar(Connection db, String sql) throws SQLException {
        try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
