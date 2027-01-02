package com.project.catalog_service.activitylog;

import static org.assertj.core.api.Assertions.assertThat;

import com.project.catalog_service.activitylog.ActivityLogPrototype.Hash;
import com.project.catalog_service.activitylog.ActivityLogPrototype.OriginCount;
import com.project.catalog_service.activitylog.ActivityLogPrototype.Row;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

/**
 * 행동 로그 P0 재현 ④(docs/138 §7-1) — 조회를 부풀려 넣고 원시 표 · WAL · 컨슈머 지연 · 스탠바이 재생 밀림 · 보존 · 밤 집계를 잰다.
 *
 * <p>늘 도는 몫은 5만 건(모양만 본다 — 시간에는 기대값을 두지 않는다). 문서의 수치는 {@code ACTIVITY_LOAD_ROWS=1000000} 으로 쟀다.
 * [JA] 行動ログ P0 の再現 ④ — 閲覧を膨らませて生の表 · WAL · コンシューマー遅延 · スタンバイの再生遅れ · 保存 · 夜間集計を測る。普段は 5 万件、
 * 文書の数値は ACTIVITY_LOAD_ROWS=1000000 で測った。
 */
@Tag("containers")
@Testcontainers
@DisplayName("행동 로그 P0 재현 ④ — 조회를 부풀려 넣기 (docs/138 §7-1)")
class ActivityLogLoadTest {

    private static final int ROWS = Integer.parseInt(System.getenv().getOrDefault("ACTIVITY_LOAD_ROWS", "50000"));
    private static final int DAYS = 10;
    private static final int BATCH = 500;
    private static final LocalDate FIRST = LocalDate.parse("2026-11-02");
    private static final String TOPIC = "product-activity";
    private static final Network NET = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> primary = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withNetwork(NET).withNetworkAliases("primary")
            .withCommand("postgres", "-c", "wal_level=replica", "-c", "max_wal_senders=5", "-c", "shared_buffers=256MB");
    @Container
    static final ConfluentKafkaContainer kafka = new ConfluentKafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    private static GenericContainer<?> standby;
    private static HikariDataSource ds;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;

    @BeforeAll
    static void start() throws Exception {
        String user = primary.getUsername();
        primary.execInContainer("sh", "-c", "echo 'host replication all all trust' >> /var/lib/postgresql/data/pg_hba.conf");
        ds = new HikariDataSource();
        ds.setJdbcUrl(primary.getJdbcUrl());
        ds.setUsername(user);
        ds.setPassword(primary.getPassword());
        ds.setMaximumPoolSize(4);
        jdbc = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        jdbc.queryForObject("SELECT pg_reload_conf()", Boolean.class);
        standby = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine")).withNetwork(NET)
                .withCreateContainerCmdModifier(c -> c.withUser("postgres").withEntrypoint("sh", "-c"))
                .withCommand(new String[] { "pg_basebackup -h primary -U " + user + " -D /tmp/sb -R -C -S sb -X stream -c fast"
                        + " && chmod 700 /tmp/sb && exec postgres -D /tmp/sb" })
                .waitingFor(Wait.forLogMessage(".*started streaming WAL.*", 1).withStartupTimeout(Duration.ofMinutes(1)));
        standby.start();
    }

    @AfterAll
    static void stop() {
        if (standby != null) {
            standby.stop();
        }
        if (ds != null) {
            ds.close();
        }
    }

    /**
     * i 번째 조회 — 세션마다 다섯 상품, 상품 10만 개(앞 번호일수록 인기), 열흘에 고르게.
     * [JA] i 番目の閲覧 — セッションごとに五商品、商品 10 万件(番号が小さいほど人気)、十日に均等に。
     */
    private static Row row(int i) {
        SplittableRandom r = new SplittableRandom(i * 0x9E3779B97F4A7C15L);
        int session = i / 5;
        long product = 1 + (long) (Math.pow(r.nextDouble(), 3) * 100_000);
        Instant at = FIRST.plusDays((long) session * DAYS / (ROWS / 5 + 1)).atStartOfDay().toInstant(ZoneOffset.UTC)
                .plusSeconds(r.nextInt(86_400));
        return new Row(hex(session), hex(session / 3 + 0x40000000L), product, r.nextInt(10) == 0 ? "cart" : "view", "search", at);
    }

    /**
     * 해시처럼 고르게 흩어진 16진 32자.
     * [JA] ハッシュのように均等に散った 16 進 32 文字。
     */
    private static String hex(long n) {
        SplittableRandom r = new SplittableRandom(n);
        return String.format("%016x%016x", r.nextLong(), r.nextLong());
    }

    private static long wal() {
        return jdbc.queryForObject("SELECT pg_wal_lsn_diff(pg_current_wal_lsn(), '0/0')::bigint", Long.class);
    }

    private static long replayBehind() {
        return jdbc.queryForObject("SELECT coalesce(max(pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn)), -1)::bigint"
                + " FROM pg_stat_replication", Long.class);
    }

    private static long size(String table) {
        return jdbc.queryForObject("SELECT sum(pg_total_relation_size(relid))::bigint FROM pg_partition_tree('" + table + "')", Long.class);
    }

    private static void waitReplay() throws InterruptedException {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_stat_replication WHERE state = 'streaming'", Long.class))
                .as("스탠바이가 붙어 있다 — 없으면 밀림 0 은 뜻이 없다").isEqualTo(1);
        long target = wal();
        long from = System.nanoTime();
        while (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT bool_and(replay_lsn >= '0/0'::pg_lsn + " + target
                + "::numeric) FROM pg_stat_replication", Boolean.class))) {
            assertThat(seconds(from)).as("스탠바이 재생이 따라잡는 시간(초)").isLessThan(120);
            Thread.sleep(20);
        }
    }

    private static void report(String format, Object... args) {
        System.out.println("P0 ④ " + String.format(format, args));
    }

    @Test
    @DisplayName("한 줄의 크기 · WAL — 해시를 글자로 · 이진으로, 색인 하나, 레코드마다 원장 한 줄")
    void rowCost() {
        int n = Math.max(20_000, ROWS / 5);
        double hex = cost("cost_hex", Hash.HEX, n, false, false)[0];
        double binary = cost("cost_bin", Hash.BINARY, n, false, false)[0];
        double index = cost("cost_bin_index", Hash.BINARY, n, true, false)[1];
        double ledger = cost("cost_bin_ledger", Hash.BINARY, n, false, true)[1];
        double plain = cost("cost_bin_again", Hash.BINARY, n, false, false)[1];
        assertThat(hex).as("설계의 어림 80바이트보다 크다").isGreaterThan(120);
        assertThat(binary).isLessThan(hex * 0.9);
        assertThat(index).isGreaterThan(plain * 1.3);
        assertThat(ledger).isGreaterThan(plain * 1.5);
    }

    /**
     * {줄당 바이트, 줄당 WAL}.
     * [JA] {一行のバイト数, 一行の WAL}。
     */
    private double[] cost(String table, Hash hash, int n, boolean index, boolean ledger) {
        ActivityLogPrototype.createTable(jdbc, table, hash, FIRST, DAYS);
        if (index) {
            jdbc.execute("CREATE INDEX ON " + table + " (day, session)");
        }
        jdbc.execute("CREATE TABLE IF NOT EXISTS ledger_probe (event_id varchar(64) PRIMARY KEY, processed_at timestamptz)");
        jdbc.execute("CHECKPOINT");
        long wal = wal();
        for (int from = 0; from < n; from += BATCH) {
            List<Row> rows = rows(from, Math.min(n, from + BATCH));
            tx.executeWithoutResult(s -> {
                if (ledger) {
                    jdbc.batchUpdate("INSERT INTO ledger_probe VALUES ('activity-' || ?::text, now()) ON CONFLICT DO NOTHING",
                            rows, rows.size(), (ps, r) -> ps.setString(1, java.util.UUID.randomUUID().toString()));
                }
                ActivityLogPrototype.insert(jdbc, table, hash, rows);
            });
        }
        double walPerRow = (wal() - wal) / (double) n;
        double bytes = size(table) / (double) n;
        report("%-16s %d줄 · 줄당 %.0f바이트 · WAL 줄당 %.0f바이트", table, n, bytes, walPerRow);
        jdbc.execute("DROP TABLE " + table);
        return new double[] { bytes, walPerRow };
    }

    private static List<Row> rows(int from, int to) {
        List<Row> rows = new ArrayList<>(to - from);
        for (int i = from; i < to; i++) {
            rows.add(row(i));
        }
        return rows;
    }

    @Test
    @DisplayName("토픽 → 컨슈머 한 스레드 → 원시 표 — 처리량 · 지연 · WAL · 스탠바이 재생, 이어서 보존(DELETE · 파티션 떼기)과 밤 집계")
    void throughTheTopic() throws Exception {
        String table = "product_activity";
        ActivityLogPrototype.createTable(jdbc, table, Hash.HEX, FIRST, DAYS);
        JsonMapper json = JsonMapper.builder().build();
        AtomicLong sent = new AtomicLong();
        AtomicLong stored = new AtomicLong();
        AtomicLong maxLag = new AtomicLong();
        AtomicLong maxBehind = new AtomicLong();
        AtomicBoolean done = new AtomicBoolean();
        long walBefore = wal();
        long t0 = System.nanoTime();

        CompletableFuture<Double> producing = CompletableFuture.supplyAsync(() -> {
            try (KafkaProducer<String, String> p = new KafkaProducer<>(Map.of("bootstrap.servers", kafka.getBootstrapServers(),
                    "acks", "1", "linger.ms", "50"), new StringSerializer(), new StringSerializer())) {
                for (int i = 0; i < ROWS; i++) {
                    Row r = row(i);
                    p.send(new ProducerRecord<>(TOPIC, r.session(), json.writeValueAsString(Map.of("product", r.product(), "type", r.type(),
                            "ref", r.ref(), "session", r.session(), "origin", r.origin(), "at", r.at().toEpochMilli()))));
                    sent.incrementAndGet();
                }
            }
            return seconds(t0);
        });
        CompletableFuture<Void> sampling = CompletableFuture.runAsync(() -> {
            while (!done.get()) {
                maxLag.accumulateAndGet(sent.get() - stored.get(), Math::max);
                maxBehind.accumulateAndGet(replayBehind(), Math::max);
                sleep(100);
            }
        });
        long cpu0 = ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(Map.of("bootstrap.servers", kafka.getBootstrapServers(),
                "group.id", "activity-log", "auto.offset.reset", "earliest", "enable.auto.commit", "false", "max.poll.records",
                String.valueOf(BATCH)), new StringDeserializer(), new StringDeserializer())) {
            c.subscribe(List.of(TOPIC));
            while (stored.get() < ROWS && seconds(t0) < 600) {
                ConsumerRecords<String, String> polled = c.poll(Duration.ofMillis(500));
                if (polled.isEmpty()) {
                    continue;
                }
                List<Row> rows = new ArrayList<>(polled.count());
                for (ConsumerRecord<String, String> rec : polled) {
                    var n = json.readTree(rec.value());
                    rows.add(new Row(n.path("session").asString(""), n.path("origin").asString(""), n.path("product").asLong(0L),
                            n.path("type").asString(""), n.path("ref").asString(""), Instant.ofEpochMilli(n.path("at").asLong(0L))));
                }
                tx.executeWithoutResult(s -> ActivityLogPrototype.insert(jdbc, table, Hash.HEX, rows));
                c.commitSync();
                stored.addAndGet(rows.size());
            }
        }
        double consumed = seconds(t0);
        double cpu = (ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime() - cpu0) / 1e9;
        long caughtUpFrom = System.nanoTime();
        waitReplay();
        double catchUp = seconds(caughtUpFrom);
        done.set(true);
        sampling.join();
        long wal = wal() - walBefore;
        report("토픽 → 표 %,d건: 보내기 %.1f초 · 적기 끝 %.1f초(초당 %,.0f건) · 컨슈머 지연 최대 %,d건 · 컨슈머 스레드 CPU 1,000건에 %.1fms",
                ROWS, producing.join(), consumed, ROWS / consumed, maxLag.get(), cpu * 1e6 / ROWS);
        report("표 %.1fMB(줄당 %.0f바이트) · WAL %.1fMB · 스탠바이 재생 밀림 최대 %.2fMB · 적기가 끝난 뒤 %.2f초에 따라잡음",
                mb(size(table)), size(table) / (double) ROWS, mb(wal), mb(maxBehind.get()), catchUp);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class)).isEqualTo(ROWS);

        nightly(table);
        retention(table);
    }

    private void nightly(String table) {
        jdbc.execute("ANALYZE " + table);
        for (OriginCount count : OriginCount.values()) {
            long wal = wal();
            long t = System.nanoTime();
            jdbc.execute("DROP TABLE IF EXISTS coview_next");
            jdbc.execute("CREATE TABLE coview_next AS " + ActivityLogPrototype.pairsSql(table, 3, 20, count));
            report("밤 집계(%s) %.1f초 · 쌍 %,d · WAL %.1fMB", count, seconds(t),
                    jdbc.queryForObject("SELECT count(*) FROM coview_next", Long.class), mb(wal() - wal));
        }
        report("집계의 임시 파일 %.1fMB", mb(jdbc.queryForObject(
                "SELECT temp_bytes FROM pg_stat_database WHERE datname = current_database()", Long.class)));
    }

    private void retention(String table) {
        jdbc.execute("CHECKPOINT");
        long size = size(table);
        long wal = wal();
        int deleted = jdbc.update("DELETE FROM " + table + " WHERE day = ?", java.sql.Date.valueOf(FIRST));
        long deleteWal = wal() - wal;
        long afterDelete = size(table);
        wal = wal();
        jdbc.execute("DROP TABLE " + ActivityLogPrototype.partition(table, FIRST.plusDays(1)));
        long dropWal = wal() - wal;
        report("보존 하루치 %,d건: DELETE WAL %.2fMB · 표 크기 %.1f → %.1fMB / 파티션 떼기 WAL %.3fMB · → %.1fMB",
                deleted, mb(deleteWal), mb(size), mb(afterDelete), mb(dropWal), mb(size(table)));
        assertThat(afterDelete).as("DELETE 는 표를 줄이지 않는다").isGreaterThanOrEqualTo(size);
        assertThat(size(table)).isLessThan(size);
        assertThat(dropWal).isLessThan(deleteWal / 4);
    }

    private static double seconds(long from) {
        return (System.nanoTime() - from) / 1e9;
    }

    private static double mb(long bytes) {
        return bytes / 1048576.0;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
