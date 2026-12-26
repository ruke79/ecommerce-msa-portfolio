package com.project.cart_service.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 쓰이지 않는 장바구니 줄 인덱스 지우기(V9) — 실제 PostgreSQL 에서.
 *
 * <p>{@code idx_cart_product(_uid, name, size, style)} 는 그 열로 찾는 질의가 없는데 줄을 담고 · 고치고 · 지울 때마다 함께 고쳐졌다.
 * V8 까지 올리고 줄을 심어, 서비스가 내는 질의 모양 셋(장바구니로 읽기 · 줄 하나 · 장바구니 지우기) 가운데 그 인덱스를 쓰는 것이
 * 없음을 먼저 보고(지워도 되는 근거), V9 뒤 그 인덱스만 사라지고 나머지 인덱스 · 질의 계획은 그대로인지 본다.
 *
 * <p>[JA] 使われていないカート行インデックスの削除(V9)。V8 まで上げて行を入れ、サービスが出すクエリの形のどれもそのインデックスを
 *      使わないことを先に確かめ、V9 の後はそのインデックスだけが消え、他のインデックスと実行計画はそのままであることを見る。
 */
@Tag("containers")
@Testcontainers
@DisplayName("쓰이지 않는 장바구니 줄 인덱스 지우기 (V9, PostgreSQL)")
class CartProductUnusedIndexDropMigrationTest {

    @Container
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("cartdb")
                    .withUsername("product")
                    .withPassword("testpw");

    private Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .target(target)
                .load();
    }

    /** 서비스가 내는 질의 모양 — findByUserId(@EntityGraph) · cartProductRepository.findById · 장바구니 지우기의 줄 지우기. */
    // [JA] サービスが出すクエリの形 — findByUserId(@EntityGraph) · cartProductRepository.findById · カート削除時の行の削除。
    private static final List<String> SERVICE_QUERIES = List.of(
            "select c.cart_id, cp.cartproduct_id, cp.qty from cart.cart c"
                    + " left join cart.cart_product cp on cp.cart_id = c.cart_id where c.user_id = 1234",
            "select * from cart.cart_product where cartproduct_id = 777",
            "delete from cart.cart_product where cart_id = 1234");

    @Test
    @DisplayName("🔴 V8 — 그 인덱스를 쓰는 질의가 없다 · V9 뒤 그 인덱스만 사라지고 계획은 그대로")
    void theUnusedIndexIsDroppedAndNothingElseChanges() throws SQLException {
        flyway("8").migrate();
        try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
            exec(db, "insert into cart.cart (cart_id, user_id, version) select g, g, 0 from generate_series(1, 2000) g");
            exec(db, "insert into cart.cart_product (cartproduct_id, cart_id, product_id, color_id, _uid, name, size, style, qty, price,"
                    + " shipping, selected, version) select g, 1 + g % 2000, g, 5, 'u' || g, '상품 ' || g, 'M', 0, 1, 10, 0, true, 0"
                    + " from generate_series(1, 20000) g");
            exec(db, "analyze cart.cart");
            exec(db, "analyze cart.cart_product");

            assertThat(indexes(db)).as("V8 — 지울 인덱스가 있다").contains("idx_cart_product", "idx_cart_product_cart");
            List<String> before = plans(db);
            assertThat(before).as("V8 — 서비스 질의는 그 인덱스를 쓰지 않는다(지워도 되는 근거)")
                    .noneMatch(plan -> plan.matches("(?s).*\\bidx_cart_product\\b(?!_cart).*"));
            assertThat(before.get(0)).contains("idx_cart_product_cart");

            flyway("9").migrate();
            exec(db, "analyze cart.cart_product");

            List<String> after = indexes(db);
            assertThat(after).as("V9 — 그 인덱스만 사라진다").doesNotContain("idx_cart_product")
                    .contains("idx_cart_product_cart");
            List<String> expected = new ArrayList<>(indexes8);
            expected.remove("idx_cart_product");
            assertThat(after).containsExactlyInAnyOrderElementsOf(expected);
            assertThat(shapes(plans(db))).as("질의 계획의 모양은 그대로").isEqualTo(shapes(before));

            // 줄을 담고 · 고치고 · 지우는 쓰기는 그대로 된다
            // [JA] 行を入れ · 直し · 消す書き込みはそのまま通る
            exec(db, "insert into cart.cart_product (cartproduct_id, cart_id, product_id, color_id, _uid, name, size, style, qty, price,"
                    + " shipping, selected, version) values (900001, 1, 1, 5, 'x', '새 줄', 'L', 0, 2, 10, 0, true, 0)");
            exec(db, "update cart.cart_product set qty = 3, name = '고친 이름' where cartproduct_id = 900001");
            exec(db, "delete from cart.cart_product where cartproduct_id = 900001");
        }
    }

    private List<String> indexes8;

    private List<String> indexes(Connection db) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Statement st = db.createStatement();
                ResultSet rs = st.executeQuery("select indexname from pg_indexes where schemaname = 'cart' order by 1")) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        if (indexes8 == null) {
            indexes8 = List.copyOf(names);
        }
        return names;
    }

    private static List<String> plans(Connection db) throws SQLException {
        List<String> out = new ArrayList<>();
        for (String sql : SERVICE_QUERIES) {
            StringBuilder plan = new StringBuilder();
            try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery("explain (costs off) " + sql)) {
                while (rs.next()) {
                    plan.append(rs.getString(1)).append('\n');
                }
            }
            out.add(plan.toString());
        }
        return out;
    }

    /** 계획에서 노드 종류와 인덱스 이름만 — 통계에 따라 달라지는 것은 뺀다. */
    // [JA] 計画からノードの種類とインデックス名だけ — 統計で変わるものは除く。
    private static List<String> shapes(List<String> plans) {
        return plans.stream().map(p -> p.replaceAll("\\s+", " ").trim()).toList();
    }

    private static void exec(Connection db, String sql) throws SQLException {
        try (Statement st = db.createStatement()) {
            st.execute(sql);
        }
    }
}
