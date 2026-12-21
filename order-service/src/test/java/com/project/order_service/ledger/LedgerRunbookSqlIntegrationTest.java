package com.project.order_service.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * 원장 런북 SQL 을 실제 psql 로(docs/129 §3) — V31 위에 일부러 틀린 채우기 하나를 두고: 점검이 어긋남 1 → 반대 분개 미리 보기는
 * 아무것도 남기지 않음 → 적용 → 같은 거래를 다시 뒤집기 · 반대 분개를 뒤집기 · 균형이 틀린 고친 분개는 거절 → 맞는 고친 분개 → 점검 0.
 * 주문 표는 대사가 읽는 열만 가진 작은 표다(나머지 열은 대사와 상관없다).
 *
 * <p>[JA] 元帳ランブックの SQL を実際の psql で — わざと誤った埋め戻し一つから、点検 1 → プレビューは何も残さない → 適用 →
 * 二重反転 · 反転の反転 · 均衡しない訂正は拒否 → 正しい訂正 → 点検 0。
 */
@Tag("containers")
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("원장 런북 SQL (psql) — 반대 분개 · 고친 분개로 어긋남이 0 이 되고, 잘못 쓰면 거절된다")
class LedgerRunbookSqlIntegrationTest {

    static final Path ROOT = Path.of("..");

    @Container
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("orderdb").withUsername("postgres").withPassword("testpw")
            .withCopyFileToContainer(MountableFile.forHostPath(ROOT.resolve("order-service/src/main/resources/db/migration/V31__ledger.sql")), "/rb/V31.sql")
            .withCopyFileToContainer(MountableFile.forHostPath(ROOT.resolve("ops/sql/ledger")), "/rb/ledger");

    static ExecResult psql(String file, String... vars) throws Exception {
        String v = String.join(" ", java.util.Arrays.stream(vars).map(x -> "-v " + x).toList());
        return pg.execInContainer("sh", "-c", "psql -X -q -At -U postgres -d orderdb " + v + " < " + file + " 2>&1");
    }

    static String sql(String q) throws Exception {
        ExecResult r = pg.execInContainer("psql", "-X", "-q", "-At", "-U", "postgres", "-d", "orderdb", "-v", "ON_ERROR_STOP=1", "-c", q);
        assertThat(r.getExitCode()).as(r.getStderr()).isZero();
        return r.getStdout().trim();
    }

    static String check() throws Exception {
        return psql("/rb/ledger/check.sql").getStdout().trim().replace('\n', ' ');
    }

    @BeforeAll
    static void schema() throws Exception {
        sql("CREATE SCHEMA orders; CREATE TABLE orders.orders (order_id bigint PRIMARY KEY, total numeric(19,2), refunded_amount numeric(19,2) DEFAULT 0,"
                + " paid_created_at timestamp, order_status varchar(20), delivered_created_at timestamp, completed_at timestamp)");
        ExecResult v31 = pg.execInContainer("psql", "-X", "-q", "-U", "postgres", "-d", "orderdb", "-v", "ON_ERROR_STOP=1", "-f", "/rb/V31.sql");
        assertThat(v31.getExitCode()).as(v31.getStderr()).isZero();
        // 주문 7001(100, 배송 전) — 채우기가 90 으로 잘못 쌓았다 [JA] 埋め戻しが 90 で誤って積んだ
        sql("INSERT INTO orders.orders VALUES (7001, 100, 0, now(), 'PAID', null, null)");
        sql("BEGIN; WITH r AS (INSERT INTO orders.ledger_transaction (source_key, kind, order_id, currency, occurred_at)"
                + " VALUES ('pay:7001', 'BACKFILL', 7001, 'USD', now()) RETURNING transaction_id)"
                + " INSERT INTO orders.ledger_entry (transaction_id, account_code, side, amount)"
                + " SELECT transaction_id, a, s, 90 FROM r, (VALUES ('1100-STRIPE', 'D'), ('2100', 'C')) v(a, s); COMMIT;");
    }

    static String tx(String key) throws Exception {
        return sql("SELECT transaction_id FROM orders.ledger_transaction WHERE source_key = '" + key + "'");
    }

    @Test
    @Order(1)
    @DisplayName("점검 · 목록 · 주문 보기가 틀린 채우기를 보인다")
    void checkFindsTheMismatch() throws Exception {
        assertThat(check()).isEqualTo("mismatch|1 missing|0 unbalanced_tx|0");
        assertThat(psql("/rb/ledger/list.sql").getStdout()).contains("7001|100.00|90.00|90.00|f");
        assertThat(psql("/rb/ledger/show.sql", "order=7001").getStdout()).contains("pay:7001|BACKFILL").contains("1100-STRIPE|90.00");
    }

    @Test
    @Order(2)
    @DisplayName("반대 분개 — apply 없으면 아무것도 남지 않고, apply 면 한 번만 쌓이며 반대 분개를 다시 뒤집지 못한다")
    void reverse() throws Exception {
        String pay = tx("pay:7001");
        ExecResult preview = psql("/rb/ledger/reverse.sql", "tx=" + pay);
        assertThat(preview.getStdout()).contains("reversal:" + pay).contains("プレビュー");
        assertThat(sql("SELECT count(*) FROM orders.ledger_transaction")).isEqualTo("1");

        assertThat(psql("/rb/ledger/reverse.sql", "tx=" + pay, "apply=on").getStdout()).contains("コミットした");
        assertThat(sql("SELECT count(*) FROM orders.ledger_transaction WHERE kind = 'REVERSAL' AND reverses = " + pay)).isEqualTo("1");

        assertThat(psql("/rb/ledger/reverse.sql", "tx=" + pay, "apply=on").getStdout()).contains("already exists");
        assertThat(psql("/rb/ledger/reverse.sql", "tx=" + tx("reversal:" + pay), "apply=on").getStdout()).contains("reverse check failed");
        assertThat(sql("SELECT count(*) FROM orders.ledger_transaction")).isEqualTo("2");
        // 돈은 0 이 되어 여전히 어긋난다(기대 100) [JA] お金は 0 になり依然ずれる
        assertThat(check()).isEqualTo("mismatch|1 missing|0 unbalanced_tx|0");
    }

    @Test
    @Order(3)
    @DisplayName("고친 분개 — 균형이 틀리면 트리거가 거절, 맞으면 점검이 0")
    void post() throws Exception {
        pg.execInContainer("sh", "-c", "sed \"s/('2100',        'C', 100.00/('2100', 'C', 99.00/\" /rb/ledger/post.sql > /rb/post-bad.sql");
        ExecResult bad = psql("/rb/post-bad.sql", "order=7001", "key=fix:pay:7001:bad", "currency=USD", "apply=on");
        assertThat(bad.getStdout()).doesNotContain("コミットした");
        assertThat(sql("SELECT count(*) FROM orders.ledger_transaction WHERE source_key = 'fix:pay:7001:bad'")).isEqualTo("0");

        assertThat(psql("/rb/ledger/post.sql", "order=7001", "key=fix:pay:7001:1", "currency=USD", "apply=on").getStdout()).contains("コミットした");
        assertThat(check()).isEqualTo("mismatch|0 missing|0 unbalanced_tx|0");
    }
}
