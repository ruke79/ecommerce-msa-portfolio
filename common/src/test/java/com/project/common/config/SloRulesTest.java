package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsProperties;
import org.springframework.boot.micrometer.metrics.autoconfigure.PropertiesMeterFilter;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

/**
 * SLO(docs/91) — 지연 경계 버킷 · 기록 규칙 · 소진율 경보가 서로 맞는다.
 *
 * <p>경보는 {@code http_server_requests_seconds_bucket{le="0.3"}} 같은 <b>정확한 경계</b>를 읽는다. Micrometer 의 기본 히스토그램
 * 버킷에는 0.3 · 1.0 이 없다 — application-common.yml 의 {@code management.metrics.distribution.slo} 가 빠지거나 규칙의 경계가
 * 바뀌면 그 시계열이 없어 지연 SLI 가 조용히 비고 경보는 울릴 수 없다. 실제로 울리는지는 promtool 시험
 * (observability/tests/slo-rules.test.yml, {@code SloRulesPromtoolTest})이 본다.
 *
 * <p>[JA] SLO(docs/91)— 遅延境界のバケット · 記録ルール · バーンレート警報が互いに合う。
 * 警報は {@code http_server_requests_seconds_bucket{le="0.3"}} のような<b>正確な境界</b>を読む。Micrometer の既定のヒストグラムバケットには
 * 0.3 · 1.0 がない — application-common.yml の {@code management.metrics.distribution.slo} が抜けたりルールの境界が変わったりすると、
 * その時系列がなく遅延 SLI が黙って空になり、警報は鳴りようがない。実際に鳴るかは promtool 試験
 * (observability/tests/slo-rules.test.yml、{@code SloRulesPromtoolTest})が見る。
 *
 * <p>[JA] SLO — 遅延境界のバケット · 記録ルール · バーンレート警報が互いに合う。既定のバケットに 0.3 · 1.0 はない。
 */
@DisplayName("SLO — 지연 경계 버킷 · 기록 규칙 · 소진율 경보 (docs/91)")
class SloRulesTest {

    private static final List<String> WINDOWS = List.of("5m", "30m", "1h", "6h");

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static MetricsProperties commonMetricsProperties() throws IOException {
        StandardEnvironment env = new StandardEnvironment();
        List<PropertySource<?>> docs = new YamlPropertySourceLoader().load("application-common",
                new FileSystemResource(repoRoot().resolve("common/src/main/resources/application-common.yml")));
        // 프로필 문서는 빼고 기본 문서만(그 경계는 모든 프로필에 같아야 한다)
        // [JA] プロファイルのドキュメントは除いて基本ドキュメントだけ(その境界はすべてのプロファイルで同じでなければならない)
        docs.stream().filter(d -> d.getProperty("spring.config.activate.on-profile") == null)
                .forEach(d -> env.getPropertySources().addLast(d));
        return Binder.get(env).bind("management.metrics", MetricsProperties.class).orElseGet(MetricsProperties::new);
    }

    private static final String HTTP_TIMER = "http.server.requests";
    /** Spring Cloud Gateway 의 라우트 타이머(GatewayMetricsFilter — {@code spring.cloud.gateway.server.webflux.metrics.enabled}). */
    // [JA] Spring Cloud Gateway のルートタイマー(GatewayMetricsFilter — {@code spring.cloud.gateway.server.webflux.metrics.enabled})。
    private static final String GATEWAY_TIMER = "spring.cloud.gateway.requests";

    /** http.server.requests 타이머 하나를 기록하고 Prometheus 출력의 le 값을 모은다. */
    // [JA] http.server.requests タイマーを一つ記録し、Prometheus 出力の le 値を集める。
    private static Set<String> exposedBuckets(MetricsProperties props) {
        return exposedBuckets(props, HTTP_TIMER, "method", "GET", "uri", "/api/search", "status", "200");
    }

    /** 그 이름의 타이머 하나를 기록하고 Prometheus 출력의 le 값을 모은다. props 가 null 이면 기본 히스토그램(percentiles-histogram)만. */
    // [JA] その名前のタイマーを一つ記録し、Prometheus 出力の le 値を集める。props が null ならデフォルトのヒストグラム(percentiles-histogram)だけ。
    private static Set<String> exposedBuckets(MetricsProperties props, String timer, String... tags) {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        if (props != null) {
            registry.config().meterFilter(new PropertiesMeterFilter(props));
        }
        Timer.Builder b = Timer.builder(timer).tags(tags);
        if (props == null) {
            b.publishPercentileHistogram();
        }
        b.register(registry).record(Duration.ofMillis(120));
        Matcher m = Pattern.compile(timer.replace('.', '_') + "_seconds_bucket\\{.*?le=\"([^\"]+)\"").matcher(registry.scrape());
        Set<String> out = new TreeSet<>();
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> group(String name) throws IOException {
        Map<String, Object> rules = new org.yaml.snakeyaml.Yaml().load(
                Files.readString(repoRoot().resolve("observability/alert-rules.yml"), StandardCharsets.UTF_8));
        return ((List<Map<String, Object>>) rules.get("groups")).stream()
                .filter(g -> name.equals(g.get("name"))).findFirst()
                .map(g -> (List<Map<String, Object>>) g.get("rules")).orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Set<String> slos(List<Map<String, Object>> rules, String record) {
        return rules.stream().filter(r -> record.equals(r.get("record")))
                .map(r -> (String) ((Map<String, Object>) r.get("labels")).get("slo")).collect(Collectors.toCollection(TreeSet::new));
    }

    @Test
    @DisplayName("🔴 application-common.yml 의 slo 경계가 Prometheus 출력에 le 로 있다 — 기본 히스토그램만으로는 없다")
    void sloBoundariesAreExposedAsBuckets() throws IOException {
        Set<String> withSlo = exposedBuckets(commonMetricsProperties());
        assertThat(withSlo).as("application-common.yml 의 management.metrics.distribution.slo").contains("0.3", "1.0");
        assertThat(exposedBuckets(null)).as("기본 히스토그램 버킷만 — 그래서 slo 설정이 필요하다").doesNotContain("0.3", "1.0");
        // 게이트웨이 라우트 타이머 — SLO gateway 의 2초 경계. percentiles-histogram 은 켜지 않으므로 slo 경계가 유일한 버킷이다
        // [JA] ゲートウェイのルートタイマー — SLO gateway の 2 秒の境界。percentiles-histogram は有効にしないので、slo の境界が唯一のバケットだ
        Set<String> gateway = exposedBuckets(commonMetricsProperties(), GATEWAY_TIMER, "routeId", "catalog-service", "httpStatusCode", "200");
        assertThat(gateway).as("application-common.yml 의 slo." + GATEWAY_TIMER).contains("2.0");
        assertThat(gateway).as("라우트 타이머에는 경계 버킷만(+Inf 포함) — 백분위 히스토그램을 켜면 라우트 × 상태마다 70여 개").hasSizeLessThanOrEqualTo(4);
    }

    /** 히스토그램 SLO(http.server.requests · gateway 라우트 타이머) — 지연 경계가 버킷(le)이다. site-probe 는 탐침 시간(probe_duration_seconds)이라 따로. */
    // [JA] ヒストグラム SLO(http.server.requests · gateway ルートタイマー) — 遅延の境界がバケット(le)だ。site-probe はプローブ時間(probe_duration_seconds)なので別。
    private static final Set<String> HTTP_SLOS = Set.of("catalog-browse", "catalog-search", "order-create", "gateway");

    @SuppressWarnings("unchecked")
    private static String label(Map<String, Object> r, String key) {
        return (String) ((Map<String, Object>) r.get("labels")).get(key);
    }

    @Test
    @DisplayName("🔴 slo 그룹이 읽는 경계(le)는 모두 노출되는 버킷이다 · SLO 마다 지연 목표의 threshold_seconds 가 그 SLO 의 지연 SLI 에 있다")
    void ruleBoundariesMatchExposedBuckets() throws IOException {
        List<Map<String, Object>> rules = group("slo");
        Map<String, Set<String>> exposedByTimer = Map.of(
                HTTP_TIMER, exposedBuckets(commonMetricsProperties()),
                GATEWAY_TIMER, exposedBuckets(commonMetricsProperties(), GATEWAY_TIMER, "routeId", "catalog-service", "httpStatusCode", "200"));
        exposedByTimer.forEach((timer, exposed) -> {
            Set<String> used = new TreeSet<>();
            for (Map<String, Object> r : rules) {
                Matcher m = Pattern.compile(Pattern.quote(timer.replace('.', '_')) + "_seconds_bucket\\{[^}]*le=\"([^\"]+)\"").matcher(String.valueOf(r.get("expr")));
                while (m.find()) {
                    used.add(m.group(1));
                }
            }
            assertThat(used).as(timer + " 의 경계를 읽는 규칙").isNotEmpty();
            assertThat(exposed).as(timer + " — 규칙의 le 가 실제 버킷에 없으면 지연 SLI 가 빈다").containsAll(used);
        });

        for (Map<String, Object> objective : rules.stream().filter(r -> "slo:objective:latency".equals(r.get("record"))).toList()) {
            String slo = label(objective, "slo");
            String threshold = label(objective, "threshold_seconds");
            List<String> slow = rules.stream().filter(r -> String.valueOf(r.get("record")).startsWith("slo:sli_slow:") && slo.equals(label(r, "slo")))
                    .map(r -> String.valueOf(r.get("expr"))).toList();
            assertThat(slow).as(slo + " 의 지연 SLI 넷").hasSize(WINDOWS.size());
            String expected = HTTP_SLOS.contains(slo) ? "le=\"" + threshold + "\"" : "> bool " + threshold;
            assertThat(slow).as(slo + " — 목표의 경계 " + threshold + " 를 SLI 가 읽는다").allMatch(e -> e.contains(expected));
        }
    }

    @Test
    @DisplayName("🔴 SLO 여섯(browse · search · order-create · gateway · site-probe · search-canary)마다 목표 둘 · 창 넷의 SLI · 요청 수 · 예산용 증가분, 소진율 경보 넷은 목표에서 예산을 계산하고 요청이 적으면 울리지 않는다")
    void everySloHasObjectivesSlisAndBurnAlerts() throws IOException {
        List<Map<String, Object>> rules = group("slo");
        Set<String> names = slos(rules, "slo:objective:availability");
        assertThat(names).containsExactlyInAnyOrder("catalog-browse", "catalog-search", "order-create", "gateway", "site-probe", "search-canary");
        for (String r : List.of("slo:objective:latency", "slo:requests:rate1h", "slo:requests:increase1h", "slo:errors:increase1h", "slo:slow:increase1h")) {
            assertThat(slos(rules, r)).as(r).isEqualTo(names);
        }
        for (String w : WINDOWS) {
            assertThat(slos(rules, "slo:sli_error:ratio_rate" + w)).as("오류 SLI " + w).isEqualTo(names);
            assertThat(slos(rules, "slo:sli_slow:ratio_rate" + w)).as("지연 SLI " + w).isEqualTo(names);
        }
        Map<String, String> alerts = rules.stream().filter(r -> r.containsKey("alert"))
                .collect(Collectors.toMap(r -> (String) r.get("alert"), r -> String.valueOf(r.get("expr"))));
        assertThat(alerts).containsOnlyKeys("SloErrorBudgetBurnFast", "SloErrorBudgetBurnSlow",
                "SloLatencyBudgetBurnFast", "SloLatencyBudgetBurnSlow", "SiteProbeDown", "SearchCanaryDown");
        alerts.forEach((name, expr) -> {
            if (name.equals("SiteProbeDown") || name.equals("SearchCanaryDown")) {
                return;
            }
            assertThat(expr).as(name).contains(name.contains("Error") ? "slo:objective:availability" : "slo:objective:latency")
                    .contains("slo:requests:rate1h > 0.03");
            assertThat(expr).as(name + " — 긴 창과 짧은 창 둘 다")
                    .contains(name.endsWith("Fast") ? "ratio_rate1h" : "ratio_rate6h")
                    .contains(name.endsWith("Fast") ? "ratio_rate5m" : "ratio_rate30m");
        });
        // 검색은 catalog-browse 에서 빠지고 catalog-search 에만 — 드문 필터 조합의 503 이 상품 · 홈의 예산을 쓰지 않게
        // [JA] 検索は catalog-browse から外して catalog-search にだけ — まれなフィルター組み合わせの 503 が商品 · ホームの予算を使わないように
        String browse = rules.stream().filter(r -> "slo:requests:rate1h".equals(r.get("record")) && "catalog-browse".equals(label(r, "slo")))
                .map(r -> String.valueOf(r.get("expr"))).findFirst().orElseThrow();
        assertThat(browse).contains("uri!~\".*(actuator|admin|internal|search).*\"");
    }

    @Test
    @DisplayName("🔴 14일 예산 — 오류 · 지연 예산 사용률 · 절반(경고) · 소진(심각) 경보, 요청이 적으면 울리지 않는다(보존 15일 안)")
    void budgetGroupFitsRetention() throws IOException {
        List<Map<String, Object>> rules = group("slo-budget");
        Set<String> budgets = rules.stream().filter(r -> "slo:budget_used:ratio14d".equals(r.get("record")))
                .map(r -> label(r, "budget")).collect(Collectors.toCollection(TreeSet::new));
        assertThat(budgets).containsExactly("error", "latency");
        Map<String, String> alerts = rules.stream().filter(r -> r.containsKey("alert"))
                .collect(Collectors.toMap(r -> (String) r.get("alert"), r -> String.valueOf(r.get("expr"))));
        assertThat(alerts).containsOnlyKeys("SloErrorBudgetHalfSpent", "SloErrorBudgetExhausted");
        assertThat(alerts.get("SloErrorBudgetHalfSpent")).contains(">= 0.5", "slo:requests:avg_rate14d > 0.03");
        assertThat(alerts.get("SloErrorBudgetExhausted")).contains(">= 1 ", "slo:requests:avg_rate14d > 0.03");
        // 창(14d) < 운영 Prometheus 보존 — 넘으면 앞부분이 없는 채로 셈이 틀린다
        // [JA] ウィンドウ(14d) < 運用 Prometheus の保持期間 — 超えると前半がないまま計算が狂う
        String compose = Files.readString(repoRoot().resolve("docker-compose-observability.oci.yml"), StandardCharsets.UTF_8);
        Matcher retention = Pattern.compile("retention\\.time=(\\d+)d").matcher(compose);
        assertThat(retention.find()).isTrue();
        assertThat(Integer.parseInt(retention.group(1))).as("보존(일) > 예산 창 14일").isGreaterThan(14);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("🔴 바깥 탐침 — 운영 덧씌우기의 blackbox-exporter(정확한 판 · 포트 없음 · 설정 마운트), TLS 검증, Prometheus 작업이 운영 주소를 30초마다 그 모듈로")
    void siteProbeIsWiredOnProductionNode() throws IOException {
        org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();
        Map<String, Object> services = (Map<String, Object>) yaml.<Map<String, Object>>load(Files.readString(
                repoRoot().resolve("docker-compose-observability.oci.yml"), StandardCharsets.UTF_8)).get("services");
        Map<String, Object> exporter = (Map<String, Object>) services.get("blackbox-exporter");
        assertThat(exporter).as("운영 덧씌우기의 blackbox-exporter").isNotNull();
        assertThat((String) exporter.get("image")).matches("prom/blackbox-exporter:v\\d+\\.\\d+\\.\\d+");
        assertThat(exporter).as("관측 포트는 공개하지 않는다").doesNotContainKeys("ports", "network_mode");
        assertThat((List<String>) exporter.get("volumes")).contains("./observability/blackbox.yml:/etc/blackbox/blackbox.yml:ro");

        String bbText = Files.readString(repoRoot().resolve("observability/blackbox.yml"), StandardCharsets.UTF_8);
        assertThat(bbText.replaceAll("(?m)^\\s*#.*$", "")).as("TLS 검증을 끄지 않는다").doesNotContain("insecure_skip_verify");
        Map<String, Object> modules = (Map<String, Object>) yaml.<Map<String, Object>>load(bbText).get("modules");

        Map<String, Object> prom = yaml.load(Files.readString(repoRoot().resolve("observability/prometheus.oci.yml"), StandardCharsets.UTF_8));
        Map<String, Object> job = ((List<Map<String, Object>>) prom.get("scrape_configs")).stream()
                .filter(j -> "site-probe".equals(j.get("job_name"))).findFirst().orElseThrow();
        assertThat(job).containsEntry("metrics_path", "/probe").containsEntry("scrape_interval", "30s");
        List<Map<String, Object>> statics = (List<Map<String, Object>>) job.get("static_configs");
        assertThat(statics).hasSizeGreaterThanOrEqualTo(2).allSatisfy(sc -> {
            assertThat((List<String>) sc.get("targets")).allMatch(t -> t.startsWith("https://www.ysyproject.com/"));
            assertThat(modules).as("작업이 부르는 모듈이 blackbox.yml 에 있다").containsKey((String) ((Map<String, Object>) sc.get("labels")).get("module"));
        });
        assertThat(String.valueOf(job.get("relabel_configs"))).contains("__param_target", "__param_module", "blackbox-exporter:9115");
        // API 대상은 앞단 캐시를 지나친다 — catalog 의 EdgeCacheHeaders 가 probe 쿼리에는 no-store(docs/91 §2-9). 빼면 원본이 죽어도
        // 앞단 캐시의 200 으로 탐침이 성공한다
        // [JA] API 対象は前段キャッシュを素通りする — catalog の EdgeCacheHeaders が probe クエリには no-store(docs/91 §2-9)。外すとオリジンが死んでも
        //      前段キャッシュの 200 でプローブが成功する
        List<String> apiTargets = statics.stream().flatMap(sc -> ((List<String>) sc.get("targets")).stream())
                .filter(t -> t.contains("/api/")).toList();
        assertThat(apiTargets).as("API 탐침 대상").isNotEmpty().allMatch(t -> t.matches(".*[?&]probe=[^&]+.*"));
        // 규칙은 이 작업 이름으로 탐침을 읽는다
        // [JA] ルールはこのジョブ名でプローブを読む
        assertThat(Files.readString(repoRoot().resolve("observability/alert-rules.yml"), StandardCharsets.UTF_8))
                .contains("probe_success{job=\"site-probe\"}");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("🔴 검색 카나리(docs/118 §2-3) — 작업이 30초마다 검색 API 둘을 probe=search-canary 로(앞단 캐시를 지나친다), 모듈은 JSON · 결과 1건 이상 · searchTimedOut 이면 실패, 규칙 · 즉시 경보가 그 작업을 읽는다")
    void searchCanaryIsWired() throws IOException {
        org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();
        Map<String, Object> modules = (Map<String, Object>) yaml.<Map<String, Object>>load(Files.readString(
                repoRoot().resolve("observability/blackbox.yml"), StandardCharsets.UTF_8)).get("modules");
        Map<String, Object> prom = yaml.load(Files.readString(repoRoot().resolve("observability/prometheus.oci.yml"), StandardCharsets.UTF_8));
        Map<String, Object> job = ((List<Map<String, Object>>) prom.get("scrape_configs")).stream()
                .filter(j -> "search-canary".equals(j.get("job_name"))).findFirst().orElseThrow();
        // 30초 × 대상 둘 = 초당 0.067 — 요청 하한(0.03)을 늘 넘어야 손님이 적은 날에도 예산 경보가 산다
        // [JA] 30 秒 × 対象二つ = 毎秒 0.067 — リクエスト下限(0.03)を常に超えないと、客の少ない日に予算警報が死ぬ。
        assertThat(job).containsEntry("metrics_path", "/probe").containsEntry("scrape_interval", "30s");
        List<Map<String, Object>> statics = (List<Map<String, Object>>) job.get("static_configs");
        List<String> targets = statics.stream().flatMap(sc -> ((List<String>) sc.get("targets")).stream()).toList();
        assertThat(targets).as("흔한 이름 · 가격 띠 — 둘").hasSize(2)
                .allMatch(t -> t.startsWith("https://www.ysyproject.com/catalog-service/api/search?"))
                // probe 쿼리 = 앞단 캐시를 지나친다(EdgeCacheHeaders) — 값은 작업 이름(SyntheticTraffic 허용 목록)
                // [JA] probe クエリ = 前段キャッシュを通り越す — 値はジョブ名(許可リスト)。
                .allMatch(t -> t.matches(".*[?&]probe=search-canary(&.*)?$"));
        assertThat(targets).as("하나는 이름 검색 · 하나는 가격 띠").anyMatch(t -> t.contains("search=")).anyMatch(t -> t.contains("lowPrice="));
        String module = statics.stream().map(sc -> (String) ((Map<String, Object>) sc.get("labels")).get("module")).distinct()
                .reduce((a, b) -> { throw new AssertionError("모듈은 하나: " + a + " · " + b); }).orElseThrow();
        Map<String, Object> http = (Map<String, Object>) ((Map<String, Object>) modules.get(module)).get("http");
        assertThat((Map<String, Object>) http.get("headers")).containsEntry("X-Synthetic", "search-canary").containsEntry("Accept", "application/json");
        // 상한을 넘은 검색은 200 · 빈 결과 · searchTimedOut — 본문을 보지 않으면 실패를 성공으로 센다
        // [JA] 上限超えの検索は 200 · 空 · searchTimedOut — 本文を見ないと失敗を成功と数える。
        assertThat(String.valueOf(http.get("fail_if_body_matches_regexp"))).contains("searchTimedOut");
        assertThat(String.valueOf(http.get("fail_if_body_not_matches_regexp"))).contains("totalProducts");
        assertThat(String.valueOf(job.get("relabel_configs"))).contains("__param_target", "__param_module", "blackbox-exporter:9115");

        List<Map<String, Object>> rules = group("slo");
        assertThat(rules.stream().filter(r -> "search-canary".equals(label(r, "slo")) && r.containsKey("record"))
                .map(r -> String.valueOf(r.get("expr"))).filter(e -> e.contains("probe_")))
                .as("SLO search-canary 의 SLI 는 그 작업의 탐침만").isNotEmpty().allMatch(e -> e.contains("{job=\"search-canary\"}"));
        assertThat(rules.stream().filter(r -> "SearchCanaryDown".equals(r.get("alert"))).map(r -> String.valueOf(r.get("expr"))))
                .containsExactly("probe_success{job=\"search-canary\"} == 0");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> at(Map<String, Object> m, String... path) {
        Map<String, Object> cur = m;
        for (String p : path) {
            cur = cur == null ? null : (Map<String, Object>) cur.get(p);
        }
        return cur;
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("🔴 SLO gateway — 게이트웨이가 라우트 타이머를 켠다(4.3 기본 꺼짐), 규칙이 빼는 라우트는 게이트웨이에 있는 SockJS · WebSocket 라우트뿐이다")
    void gatewaySliIsWired() throws IOException {
        Map<String, Object> gw = null;
        for (Object doc : new org.yaml.snakeyaml.Yaml().loadAll(Files.readString(
                repoRoot().resolve("gateway-server/src/main/resources/application-local.yml"), StandardCharsets.UTF_8))) {
            if (doc instanceof Map<?, ?> m && at((Map<String, Object>) m, "spring", "cloud", "gateway", "server", "webflux") != null) {
                gw = at((Map<String, Object>) m, "spring", "cloud", "gateway", "server", "webflux");
            }
        }
        assertThat(gw).as("게이트웨이 설정 spring.cloud.gateway.server.webflux").isNotNull();
        // 꺼져 있으면 spring_cloud_gateway_requests_seconds 가 없어 SLO gateway 의 SLI 가 조용히 빈다(경보는 요청 하한에 걸려 울리지 않는다)
        // [JA] 無効だと spring_cloud_gateway_requests_seconds がなく、SLO gateway の SLI が黙って空になる(アラートはリクエスト下限に引っかかって鳴らない)
        assertThat(at(gw, "metrics")).as("spring.cloud.gateway.server.webflux.metrics").isNotNull()
                .containsEntry("enabled", true).doesNotContainKey("path-tags");

        Map<String, String> pathById = new java.util.LinkedHashMap<>();
        for (Map<String, Object> route : (List<Map<String, Object>>) gw.get("routes")) {
            String path = ((List<Object>) route.get("predicates")).stream().map(String::valueOf)
                    .filter(p -> p.startsWith("Path=")).findFirst().orElse("");
            pathById.put((String) route.get("id"), path);
        }
        List<Map<String, Object>> rules = group("slo");
        Set<String> excluded = new TreeSet<>();
        for (Map<String, Object> r : rules) {
            if (!"gateway".equals(label(r, "slo")) || !String.valueOf(r.get("expr")).contains("spring_cloud_gateway_requests_seconds")) {
                continue;
            }
            String expr = String.valueOf(r.get("expr"));
            assertThat(expr).as(r.get("record") + " — 게이트웨이 서비스의 라우트 타이머만").contains("service=\"gateway-server\"");
            Matcher m = Pattern.compile("routeId!=\"([^\"]+)\"").matcher(expr);
            while (m.find()) {
                excluded.add(m.group(1));
            }
        }
        // 라우트 이름을 바꾸면 빼던 라우트가 조용히 SLO 에 들어온다(SockJS 스트리밍은 연결이 끝날 때까지 한 요청 — 지연 예산을 다 쓴다)
        // [JA] ルート名を変えると、除外していたルートが黙って SLO に入る(SockJS ストリーミングは接続が終わるまで 1 リクエスト — 遅延予算を使い切る)
        assertThat(excluded).as("규칙이 빼는 라우트").isNotEmpty();
        assertThat(pathById).as("빼는 라우트는 게이트웨이에 있다").containsKeys(excluded.toArray(String[]::new));
        assertThat(excluded).as("빼는 것은 SockJS · WebSocket(/chat-service/chat/**) 라우트만 — 나머지는 모두 SLO 안")
                .allMatch(id -> pathById.get(id).contains("/chat-service/chat/"));
        assertThat(pathById.entrySet().stream().filter(e -> e.getValue().contains("/chat-service/chat/")).map(Map.Entry::getKey))
                .as("SockJS · WebSocket 라우트는 모두 뺀다").allMatch(excluded::contains);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("🔴 SLO 대시보드 — 패널이 읽는 slo:* 기록 · 경보 이름은 alert-rules.yml 에 있고, 데이터소스는 프로비저닝된 uid(prometheus)다")
    void dashboardReadsExistingRules() throws IOException {
        String rulesText = Files.readString(repoRoot().resolve("observability/alert-rules.yml"), StandardCharsets.UTF_8);
        Set<String> records = new TreeSet<>();
        Set<String> alertNames = new TreeSet<>();
        Map<String, Object> all = new org.yaml.snakeyaml.Yaml().load(rulesText);
        for (Map<String, Object> g : (List<Map<String, Object>>) all.get("groups")) {
            for (Map<String, Object> r : (List<Map<String, Object>>) g.get("rules")) {
                if (r.containsKey("record")) {
                    records.add((String) r.get("record"));
                } else {
                    alertNames.add((String) r.get("alert"));
                }
            }
        }
        // JSON 은 YAML 의 부분집합 — snakeyaml 로 읽는다
        // [JA] JSON は YAML の部分集合 — snakeyaml で読む
        Map<String, Object> dash = new org.yaml.snakeyaml.Yaml().load(Files.readString(
                repoRoot().resolve("observability/grafana/provisioning/dashboards/slo.json"), StandardCharsets.UTF_8));
        assertThat(dash).containsEntry("uid", "slo");
        List<Map<String, Object>> panels = (List<Map<String, Object>>) dash.get("panels");
        List<String> exprs = new java.util.ArrayList<>();
        for (Map<String, Object> p : panels) {
            if ("row".equals(p.get("type"))) {
                continue;
            }
            assertThat(String.valueOf(p.get("datasource"))).as("패널 " + p.get("title")).contains("uid=prometheus");
            for (Map<String, Object> t : (List<Map<String, Object>>) p.get("targets")) {
                exprs.add((String) t.get("expr"));
            }
        }
        assertThat(exprs).as("대시보드 쿼리").hasSizeGreaterThan(10);
        Set<String> usedRecords = new TreeSet<>();
        Set<String> usedAlerts = new TreeSet<>();
        for (String e : exprs) {
            Matcher m = Pattern.compile("slo:[a-z_0-9]+:[a-z_0-9]+").matcher(e);
            while (m.find()) {
                usedRecords.add(m.group());
            }
            Matcher a = Pattern.compile("alertname=~\"([^\"]+)\"").matcher(e);
            while (a.find()) {
                for (String alt : a.group(1).split("\\|")) {
                    usedAlerts.add(alt);
                }
            }
        }
        assertThat(records).as("대시보드가 읽는 기록 규칙 — 이름을 바꾸면 패널이 빈다").containsAll(usedRecords);
        assertThat(usedRecords).contains("slo:budget_used:ratio14d", "slo:sli_error:ratio_rate1h", "slo:sli_slow:ratio_rate1h", "slo:objective:availability");
        for (String a : usedAlerts) {
            assertThat(alertNames.stream().anyMatch(n -> n.matches(a))).as("대시보드의 경보 이름 " + a).isTrue();
        }
        // 변수 slo 는 목표 기록에서 — SLO 를 더하면 저절로 나온다
        // [JA] 変数 slo は目標の記録から — SLO を足せば自動的に出てくる
        assertThat(String.valueOf(dash.get("templating"))).contains("label_values(slo:objective:availability, slo)");
    }

    /** 손님 요청 지표 — 합성 요청 태그(docs/118 2단계)가 붙는 두 타이머. */
    // [JA] 顧客リクエストの指標 — 合成リクエストのタグ(docs/118 2段階)が付く二つのタイマー。
    private static final Pattern REQUEST_SELECTOR = Pattern.compile(
            "(?:http_server_requests_seconds|spring_cloud_gateway_requests_seconds)_(?:count|bucket)(\\{[^}]*\\})?");

    @Test
    @DisplayName("🔴 손님 SLI 만(docs/118 4단계) — slo 그룹의 서비스 · 게이트웨이 지표 선택자는 모두 traffic!=\"synthetic\", 서비스 상태 경보(High5xxRate · HighP99Latency)는 합성 요청도 센다")
    void sliSelectorsExcludeSyntheticTraffic() throws IOException {
        // 태그 이름 · 값은 앱이 붙이는 것과 같아야 한다 — 다르면 선택자가 아무것도 빼지 못한 채 조용히 통과한다.
        // [JA] タグ名 · 値はアプリが付けるものと同じ — 違えば何も除外せず黙って通る。
        String exclude = com.project.common.observability.SyntheticTraffic.TAG + "!=\""
                + com.project.common.observability.SyntheticTraffic.SYNTHETIC + "\"";
        List<String> missing = new java.util.ArrayList<>();
        int seen = 0;
        for (Map<String, Object> r : group("slo")) {
            Matcher m = REQUEST_SELECTOR.matcher(String.valueOf(r.get("expr")));
            while (m.find()) {
                seen++;
                if (m.group(1) == null || !m.group(1).contains(exclude)) {
                    missing.add(r.getOrDefault("record", r.get("alert")) + " " + r.get("labels") + ": " + m.group());
                }
            }
        }
        assertThat(seen).as("slo 그룹이 서비스 · 게이트웨이 지표를 읽는다").isGreaterThan(50);
        assertThat(missing).as("합성 요청(시험 · 탐침)이 손님 SLI · 예산에 섞인다 — 12-06 HPA 실험 74만 건이 catalog-search 의 99.7%").isEmpty();

        // 반대 방향: 서비스 상태 경보는 합성 요청의 5xx 도 진짜 고장이라 그대로 센다.
        // [JA] 逆方向: サービス状態のアラートは合成リクエストの 5xx も本当の故障なので数える。
        String health = Files.readString(repoRoot().resolve("observability/alert-rules.yml"), StandardCharsets.UTF_8);
        String outsideSlo = health.substring(0, health.indexOf("  - name: slo\n"));
        assertThat(outsideSlo).contains("http_server_requests_seconds_count").doesNotContain(exclude);
    }

    @Test
    @DisplayName("🔴 promtool 시험이 slo · slo-budget · kafka-consumer · jvm-health 그룹의 모든 경보를 다룬다")
    void promtoolTestCoversEveryAlert() throws IOException {
        String test = Files.readString(repoRoot().resolve("observability/tests/slo-rules.test.yml"), StandardCharsets.UTF_8)
                + Files.readString(repoRoot().resolve("observability/tests/slo-budget.test.yml"), StandardCharsets.UTF_8)
                + Files.readString(repoRoot().resolve("observability/tests/jvm-rules.test.yml"), StandardCharsets.UTF_8);
        assertThat(test).contains("../alert-rules.yml");
        for (String g : List.of("slo", "slo-budget", "kafka-consumer", "jvm-health")) {
            group(g).stream().filter(r -> r.containsKey("alert")).map(r -> (String) r.get("alert"))
                    .forEach(a -> assertThat(test).as("promtool 시험의 " + a).contains("alertname: " + a));
        }
    }
    /**
     * 🔴 critical 경보는 모두 ① promtool 단위 시험이 있고 ② 런북(docs/124)으로 가는 `runbook_url` 이 있으며 그 앵커가 실제로 있다.
     *
     * <p>🐛 2026-12-16 전에는 경보 71개에 `runbook_url` 이 하나도 없었다 — docs/99 §1-5 가 "경보마다 '울리면 무엇을 하나' 를 적는다" 를
     * 원칙으로 선언해 두고 산출물이 없었고, critical 22개 중 13개는 promtool 시험도 없었다(울려야 할 때 우는지 고정돼 있지 않았다).
     * promtool 시험은 {@code @Tag("containers")} 라 단위 단계에서 돌지 않으므로, '시험이 있다' 자체는 여기(컨테이너 없이)에서 지킨다.
     *
     * <p>[JA] critical 警報はすべて promtool の単体テストとランブックへの runbook_url を持ち、そのアンカーが実在する。
     */
    @Test
    @DisplayName("🔴 critical 경보는 모두 promtool 시험과 런북 앵커가 있다 (docs/124)")
    @SuppressWarnings("unchecked")
    void everyCriticalAlertHasATestAndARunbook() throws IOException {
        Map<String, Object> doc = new org.yaml.snakeyaml.Yaml().load(
                Files.readString(repoRoot().resolve("observability/alert-rules.yml"), StandardCharsets.UTF_8));
        Map<String, String> criticals = new java.util.LinkedHashMap<>();
        for (Map<String, Object> g : (List<Map<String, Object>>) doc.get("groups")) {
            for (Map<String, Object> r : (List<Map<String, Object>>) g.get("rules")) {
                Object name = r.get("alert");
                Map<String, Object> labels = (Map<String, Object>) r.get("labels");
                if (name != null && labels != null && "critical".equals(labels.get("severity"))) {
                    Map<String, Object> ann = (Map<String, Object>) r.get("annotations");
                    criticals.put((String) name, ann == null ? null : (String) ann.get("runbook_url"));
                }
            }
        }
        assertThat(criticals).as("critical 경보").isNotEmpty();

        StringBuilder tests = new StringBuilder();
        try (java.util.stream.Stream<Path> files = Files.list(repoRoot().resolve("observability/tests"))) {
            for (Path f : files.filter(f -> f.getFileName().toString().endsWith(".test.yml")).toList()) {
                tests.append(Files.readString(f, StandardCharsets.UTF_8)).append('\n');
            }
        }
        // 한국어판이 없는 저장소(포트폴리오)에서도 돈다 — 있는 판은 모두 본다
        // [JA] 韓国語版のないリポジトリ(ポートフォリオ)でも動く — ある版はすべて確かめる
        List<String> runbooks = new ArrayList<>(List.of(
                Files.readString(repoRoot().resolve("docs/124-alert-runbook.md"), StandardCharsets.UTF_8)));
        Path korean = repoRoot().resolve("docs/124-alert-runbook.ko.md");
        if (Files.exists(korean)) {
            runbooks.add(Files.readString(korean, StandardCharsets.UTF_8));
        }

        for (Map.Entry<String, String> e : criticals.entrySet()) {
            String alert = e.getKey();
            assertThat(tests.toString())
                    .as("critical " + alert + " — observability/tests/*.test.yml 에 'alertname: " + alert + "' 가 있어야 한다"
                            + "(울려야 할 때만 우는지는 런북보다 앞선다, docs/124 §8)")
                    .contains("alertname: " + alert);
            String url = e.getValue();
            assertThat(url).as("critical " + alert + " 의 runbook_url — 울린 사람이 열 곳이 있어야 한다").isNotNull();
            String anchor = url.substring(url.indexOf('#') + 1);
            assertThat(runbooks).as("docs/124 에 " + alert + " 의 자리(앵커 #" + anchor + ")가 있어야 한다")
                    .allSatisfy(runbook -> assertThat(runbook).satisfiesAnyOf(
                            r -> assertThat(r).contains("#### " + alert),
                            r -> assertThat(r).contains("<a id=\"" + anchor + "\">")));
        }
    }

    /**
     * 🔴 게이트웨이의 로그인 해제 확인이 fail-open 한 결과(확인하지 못해 통과 — revoked 밖 전부)는 모두 경보 식에 있다(보안 감사 A4).
     *
     * <p>🐛 2026-12-25 전에는 계수기 {@code gateway_session_cutoff_total} 만 있고 규칙 파일에 그 이름이 없었다 — Redis 가 죽으면 해제된
     * 액세스 토큰이 만료까지 통하는데 알리는 것은 분마다 한 줄 WARN 뿐이었다. 게이트웨이가 통과 결과를 하나 더하면(예: 새 예외 갈래)
     * 이 시험이 식에도 넣으라고 운다. promtool 시험은 컨테이너 태그라, '시험이 있다' 도 여기서 지킨다.
     *
     * <p>[JA] ゲートウェイのログイン解除確認が fail-open した結果(revoked 以外すべて)は警報の式にある。
     * 以前はカウンターだけで規則が無かった — Redis が落ちると解除済みトークンが期限まで通るのに、知らせは 1 分に 1 行の WARN だけだった。
     */
    @Test
    @DisplayName("🔴 로그인 해제 확인의 fail-open 결과는 모두 경보 GatewaySessionCutoffSkipped 의 식에 있다 (B-101 의 계수기 = 식의 result)")
    void sessionCutoffFailOpenIsAlerted() throws IOException {
        String filter = Files.readString(repoRoot().resolve(
                "gateway-server/src/main/java/com/project/gatewayserver/filter/JwtAuthorizationGatewayFilterFactory.java"),
                StandardCharsets.UTF_8);
        assertThat(filter).as("계수기 이름").contains("CUTOFF_METRIC = \"gateway.session.cutoff\"");
        java.util.regex.Matcher registered = java.util.regex.Pattern
                .compile("for \\(String result : new String\\[\\] \\{([^}]+)\\}\\)").matcher(filter);
        assertThat(registered.find()).as("registerAlertCounters 의 result 목록").isTrue();
        List<String> passed = java.util.Arrays.stream(registered.group(1).split(","))
                .map(r -> r.trim().replace("\"", "")).filter(r -> !r.equals("revoked")).toList();
        assertThat(passed).as("확인하지 못해 통과한 결과").isNotEmpty();

        Map<String, Object> rule = group("auth-security").stream()
                .filter(r -> "GatewaySessionCutoffSkipped".equals(r.get("alert"))).findFirst()
                .orElseThrow(() -> new AssertionError("auth-security 에 GatewaySessionCutoffSkipped 경보가 없다"));
        String expr = (String) rule.get("expr");
        assertThat(expr).contains("increase(gateway_session_cutoff_total{");
        java.util.regex.Matcher results = java.util.regex.Pattern.compile("result=~\"([^\"]+)\"").matcher(expr);
        assertThat(results.find()).as("식의 result 거르개: " + expr).isTrue();
        assertThat(List.of(results.group(1).split("\\|"))).as("식의 result = 게이트웨이의 통과 결과(revoked 는 확인이 된 것 — 넣지 않는다)")
                .containsExactlyInAnyOrderElementsOf(passed);

        assertThat(Files.readString(repoRoot().resolve("observability/tests/auth-rules.test.yml"), StandardCharsets.UTF_8))
                .as("promtool 시험").contains("alertname: GatewaySessionCutoffSkipped");
    }

}
