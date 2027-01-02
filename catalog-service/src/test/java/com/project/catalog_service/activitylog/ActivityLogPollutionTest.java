package com.project.catalog_service.activitylog;

import static com.project.catalog_service.activitylog.ActivityLogPrototype.OriginCount.WHOLE_PERIOD;
import static com.project.catalog_service.activitylog.ActivityLogPrototype.OriginCount.WITHIN_A_WEEK;
import static org.assertj.core.api.Assertions.assertThat;

import com.project.catalog_service.activitylog.ActivityLogPrototype.Hash;
import com.project.catalog_service.activitylog.ActivityLogPrototype.Pair;
import com.project.catalog_service.activitylog.ActivityLogPrototype.Row;
import com.project.catalog_service.config.EdgeCacheHeaders;
import com.project.catalog_service.searchlog.SearchOriginHashers;
import com.project.common.observability.SyntheticTraffic;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 행동 로그 P0 재현 ① ② ③(docs/138 §7-1) — 아직 막지 않은 동작을 기대값으로 적는다. P1 · P2 에서 막으면 기대값을 뒤집어
 * 그대로 '되돌리면 실패하는 시험' 으로 쓴다(docs/133 §7-1 과 같은 방식).
 * [JA] 行動ログ P0 の再現 ① ② ③ — まだ防いでいない動きを期待値に書く。P1 · P2 で防いだら期待値を反転してそのまま回帰テストにする。
 */
@Tag("containers")
@Testcontainers
@DisplayName("행동 로그 P0 재현 — 앞단 캐시 뒤의 조회 · 쌍 심기 · 합성 요청 (docs/138 §7-1)")
class ActivityLogPollutionTest {

    private static final String TABLE = "product_activity";
    private static final LocalDate MONDAY = LocalDate.parse("2026-11-02");
    private static final Instant T0 = MONDAY.atTime(10, 0).toInstant(ZoneOffset.UTC);

    private static final long SHOWN = 1L;      // 손님이 보고 있는 상품
    // [JA] お客様が見ている商品
    private static final long HONEST = 2L;     // 진짜로 함께 본 상품
    // [JA] 本当に一緒に見られた商品
    private static final long PLANTED = 666L;  // 심으려는 상품
    // [JA] 仕込もうとする商品

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));
    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private static JdbcTemplate jdbc;
    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate strings;

    @BeforeAll
    static void connect() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        factory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        strings = new StringRedisTemplate(factory);
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    @BeforeEach
    void table() {
        jdbc.execute("DROP TABLE IF EXISTS " + TABLE);
        ActivityLogPrototype.createTable(jdbc, TABLE, Hash.HEX, MONDAY, 28);
        strings.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
            c.serverCommands().flushDb();
            return null;
        });
    }

    /**
     * 운영의 출처 해시 그대로(주마다 바뀌는 소금).
     * [JA] 本番の出所ハッシュのまま(週ごとに変わるソルト)。
     */
    private static String origin(String ip, Instant at) {
        return SearchOriginHashers.at(strings, Clock.fixed(at, ZoneOffset.UTC)).hash(ip);
    }

    private static String session(int n) {
        return String.format("%032x", n);
    }

    private static void visit(String session, String origin, Instant at, long... products) {
        List<Row> rows = new ArrayList<>();
        for (long p : products) {
            rows.add(new Row(session, origin, p, "view", "direct", at));
        }
        ActivityLogPrototype.insert(jdbc, TABLE, Hash.HEX, rows);
    }

    /**
     * 진짜 손님 40명이 저마다 한 번 SHOWN 과 HONEST 를 함께 봤다.
     * [JA] 本物のお客様 40 人がそれぞれ一回 SHOWN と HONEST を一緒に見た。
     */
    private static void honestVisitors() {
        for (int i = 0; i < 40; i++) {
            visit(session(i), origin("203.0.113." + i, T0), T0, SHOWN, HONEST);
        }
    }

    private static List<Long> othersOf(String sql) {
        return ActivityLogPrototype.pairsOf(jdbc, sql, SHOWN).stream().map(Pair::other).toList();
    }

    // ---------------------------------------------------------------- ① · ③

    @RestController
    static class ProductPage {
        final Map<String, Integer> served = new HashMap<>();

        @GetMapping("/api/product/{slug}")
        Map<String, String> product(@PathVariable("slug") String slug) {
            served.merge(slug, 1, Integer::sum);
            return Map.of("slug", slug);
        }
    }

    /**
     * 앞단 캐시 흉내 — 응답의 Cache-Control(s-maxage · stale-while-revalidate)을 그대로 따른다. 열쇠는 주소(쿼리 포함).
     * [JA] エッジキャッシュの模擬 — 応答の Cache-Control(s-maxage · stale-while-revalidate)にそのまま従う。キーはアドレス(クエリ込み)。
     */
    private static final class Edge {
        private static final Pattern S_MAXAGE = Pattern.compile("s-maxage=(\\d+)");
        private static final Pattern SWR = Pattern.compile("stale-while-revalidate=(\\d+)");
        private final Map<String, double[]> entries = new HashMap<>();   // {받은 시각, s-maxage, swr}
        // [JA] {受けた時刻, s-maxage, swr}
        private final MockMvc origin;

        Edge(MockMvc origin) {
            this.origin = origin;
        }

        void get(String url, double now) throws Exception {
            double[] e = entries.get(url);
            if (e != null && now - e[0] < e[1]) {
                return;
            }
            // 만료 뒤 swr 안이면 옛 응답을 주고 뒤에서 새로 받는다 — 원본에 닿는 수는 같다.
            // [JA] 期限切れ後も swr の中なら古い応答を返し、裏で取り直す — オリジンに届く数は同じ。
            MockHttpServletResponse r = origin.perform(
                    org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(java.net.URI.create(url))
                            .accept("application/json")).andReturn().getResponse();
            String cc = String.valueOf(r.getHeader("Cache-Control"));
            Matcher age = S_MAXAGE.matcher(cc);
            if (age.find()) {
                Matcher swr = SWR.matcher(cc);
                entries.put(url, new double[] { now, Double.parseDouble(age.group(1)), swr.find() ? Double.parseDouble(swr.group(1)) : 0 });
            }
        }
    }

    @Test
    @DisplayName("🔴 ① ③ 서버가 세면 인기 상품일수록 적게 센다 · 캐시를 비켜 가는 합성 요청은 모두 센다 — 순위가 뒤집힌다")
    void serverSideCountingIsWrongBehindTheEdge() throws Exception {
        ProductPage page = new ProductPage();
        EdgeCacheHeaders headers = new EdgeCacheHeaders(true, Duration.ofSeconds(30), Duration.ofSeconds(30));
        Edge edge = new Edge(MockMvcBuilders.standaloneSetup(page).addInterceptors(headers).setControllerAdvice(headers).build());

        // 10분 동안: 인기 상품 3,000번 · 드문 상품 6번(손님), 아무도 안 본 상품 60번(ops/70 — probe=daily-load)
        // [JA] 10 分間: 人気商品 3,000 回 · 珍しい商品 6 回(お客様)、誰も見ていない商品 60 回(ops/70 — probe=daily-load)
        Map<String, Integer> real = Map.of("popular", 3000, "rare", 6, "synthetic-only", 60);
        for (Map.Entry<String, Integer> e : real.entrySet()) {
            String url = "/api/product/" + e.getKey() + (e.getKey().startsWith("synthetic") ? "?probe=daily-load" : "");
            for (int i = 0; i < e.getValue(); i++) {
                edge.get(url, i * 600.0 / e.getValue());
            }
        }
        System.out.println("P0 ① 서버가 센 조회: " + page.served + " / 실제 " + real);

        assertThat(page.served).containsEntry("popular", 20)      // 3,000 → 20(0.7%)
                .containsEntry("rare", 6)                         // 6 → 6(100%)
                .containsEntry("synthetic-only", 60);             // 손님 0명인 상품이 1위
                // [JA] お客様 0 人の商品が 1 位
        // 머리로는 가를 수 있다 — 거르는 쪽이 이 판정을 쓰면 된다
        // [JA] ヘッダーでなら分けられる — ふるう側がこの判定を使えばよい
        assertThat(SyntheticTraffic.classify("daily-load")).isEqualTo(SyntheticTraffic.SYNTHETIC);
        assertThat(SyntheticTraffic.classify(null)).isNotEqualTo(SyntheticTraffic.SYNTHETIC);
    }

    // ---------------------------------------------------------------- ②

    @Test
    @DisplayName("🔴 ② 문턱이 없으면 한 사람이 세션을 갈아 끼워 쌍을 1위로 심는다 · 30분에 한 표는 막지 못한다 · 출처 3 문턱은 막는다")
    void oneVisitorPlantsAPair() {
        honestVisitors();
        String attacker = origin("198.51.100.7", T0);
        int votes = 0;
        for (int i = 0; i < 500; i++) {
            // 설계 §4 의 한 표 열쇠(날 · 상품 · 종류 · 출처 · 세션) — 세션이 들어 있어 세션만 바꾸면 늘 새 표다
            // [JA] 設計 §4 の一票のキー(日 · 商品 · 種類 · 出所 · セッション) — セッションが入っているので、セッションを変えれば常に新しい票になる
            String vote = MONDAY + "|" + PLANTED + "|view|" + attacker + "|" + session(1000 + i);
            if (Boolean.TRUE.equals(strings.opsForValue().setIfAbsent("vote:" + vote, "1", Duration.ofMinutes(30)))) {
                votes++;
                visit(session(1000 + i), attacker, T0, SHOWN, PLANTED);
            }
        }
        assertThat(votes).isEqualTo(500);

        assertThat(ActivityLogPrototype.pairsOf(jdbc, ActivityLogPrototype.pairsSql(TABLE, 1, 20, WHOLE_PERIOD), SHOWN))
                .containsExactly(new Pair(SHOWN, PLANTED, 500, 1), new Pair(SHOWN, HONEST, 40, 40));
        assertThat(othersOf(ActivityLogPrototype.pairsSql(TABLE, 3, 20, WHOLE_PERIOD))).containsExactly(HONEST);
    }

    @Test
    @DisplayName("②-가 IPv6 한 회선(/64)은 주소를 바꿔도 출처 하나 — 문턱 3 을 혼자 넘지 못한다(접기 전에는 주소 셋이 출처 셋이었다)")
    void oneIpv6LineIsOneOrigin() {
        honestVisitors();
        for (int i = 0; i < 60; i++) {
            visit(session(1000 + i), origin("2001:db8:1:2::" + (i % 3 + 1), T0), T0, SHOWN, PLANTED);
        }
        assertThat(ActivityLogPrototype.pairsOf(jdbc, ActivityLogPrototype.pairsSql(TABLE, 1, 20, WITHIN_A_WEEK), SHOWN))
                .containsExactly(new Pair(SHOWN, PLANTED, 60, 1), new Pair(SHOWN, HONEST, 40, 40));
        assertThat(othersOf(ActivityLogPrototype.pairsSql(TABLE, 3, 20, WITHIN_A_WEEK))).containsExactly(HONEST);
    }

    @Test
    @DisplayName("🔴 ②-나 출처 소금은 주마다 바뀐다 — 기간 전체로 세면 한 사람의 세 주가 출처 셋이 된다 · 한 주 안에서 세면 하나다")
    void threeWeeksOfOneVisitorAreThreeOrigins() {
        honestVisitors();
        for (int week = 0; week < 3; week++) {
            Instant at = T0.plus(Duration.ofDays(7L * week));
            visit(session(1000 + week), origin("198.51.100.7", at), at, SHOWN, PLANTED);
        }
        assertThat(othersOf(ActivityLogPrototype.pairsSql(TABLE, 3, 20, WHOLE_PERIOD))).containsExactly(HONEST, PLANTED);
        assertThat(othersOf(ActivityLogPrototype.pairsSql(TABLE, 3, 20, WITHIN_A_WEEK))).containsExactly(HONEST);
    }

    @Test
    @DisplayName("🔴 ②-다 상품 500개를 훑는 세션 하나가 쌍 249,500 을 만든다 — 세션당 20개로 자르면 380")
    void oneScrapingSessionSquaresThePairs() {
        long[] all = java.util.stream.LongStream.rangeClosed(1, 500).toArray();
        visit(session(1), origin("198.51.100.7", T0), T0, all);
        assertThat(count(ActivityLogPrototype.pairsSql(TABLE, 1, 0, WHOLE_PERIOD))).isEqualTo(500L * 499);
        assertThat(count(ActivityLogPrototype.pairsSql(TABLE, 1, 20, WHOLE_PERIOD))).isEqualTo(20L * 19);
    }

    private static long count(String sql) {
        return jdbc.queryForObject("SELECT count(*) FROM (" + sql + ") q", Long.class);
    }
}
