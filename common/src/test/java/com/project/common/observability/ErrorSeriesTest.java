package com.project.common.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.web.servlet.WebMvcObservationAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.filter.ServerHttpObservationFilter;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * docs/118 5단계 — SLO 경로의 5xx 시리즈를 기동 때 0 으로. 핵심은 <b>미리 만든 시리즈 = 실제 요청이 만드는 시리즈</b>다.
 *
 * <p>태그 하나라도 다르면(특히 2단계의 {@code traffic}) 타이머가 둘로 갈라진다 — 미리 만든 것은 영원히 0, 실제 것은 사고 중에
 * 태어나 첫 값을 잃는다. 규칙({@code traffic!="synthetic"})은 둘 다 고르니 과소 집계가 <b>조용히</b> 남는다. 그래서 Boot 의
 * 실제 자동 설정(DispatcherServlet · 관측 필터 · traffic 규칙)을 띄우고 요청을 흘려 타이머가 하나인지 본다.
 *
 * <p>[JA] 前もって作った系列 = 実際のリクエストが作る系列であること。タグが一つでも違えばタイマーが二つに分かれ、過少集計が黙って残る。
 *      Boot の実際の自動設定でリクエストを流し、タイマーが一本かを見る。
 */
@DisplayName("SLO 경로 5xx 시리즈 미리 만들기 (docs/118 5단계)")
class ErrorSeriesTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class,
                    HttpMessageConvertersAutoConfiguration.class, ObservationAutoConfiguration.class, MetricsAutoConfiguration.class,
                    SimpleMetricsExportAutoConfiguration.class, WebMvcObservationAutoConfiguration.class,
                    TrafficTagAutoConfiguration.class, ErrorSeriesAutoConfiguration.class))
            .withUserConfiguration(Controllers.class);

    /** 실제 검색 · 주문 컨트롤러와 같은 모양 — 클래스 매핑 "api/"(끝 슬래시) + 메서드 "/search", 격벽은 {@code @ExceptionHandler}. */
    // [JA] 実際の検索 · 注文コントローラーと同じ形 — クラスのマッピング "api/"(末尾スラッシュ) + メソッド "/search"、隔壁は @ExceptionHandler。
    @RestController
    @RequestMapping("api/")
    static class SearchLike {
        static class Busy extends RuntimeException {
        }

        @GetMapping("/search")
        @PrecreateErrorSeries(statuses = 503)
        ResponseEntity<String> search(@RequestParam(defaultValue = "ok") String m) {
            if ("busy".equals(m)) {
                throw new Busy();
            }
            return "direct".equals(m) ? ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body("x") : ResponseEntity.ok("ok");
        }

        @ExceptionHandler(Busy.class)
        ResponseEntity<String> busy(Busy e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body("busy");
        }
    }

    @RestController
    @RequestMapping("/api/order")
    static class OrderLike {
        @PostMapping("/create")
        @PrecreateErrorSeries(statuses = { 500, 503 })
        ResponseEntity<String> create(@RequestParam int s) {
            return ResponseEntity.status(s).body("x");
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Controllers {
        @Bean
        SearchLike searchLike() {
            return new SearchLike();
        }

        @Bean
        OrderLike orderLike() {
            return new OrderLike();
        }
    }

    private static MockMvc mvc(WebApplicationContext ctx) {
        @SuppressWarnings("unchecked")
        FilterRegistrationBean<ServerHttpObservationFilter> reg = ctx.getBean(FilterRegistrationBean.class);
        return MockMvcBuilders.webAppContextSetup(ctx).addFilters(reg.getFilter()).build();
    }

    /** 이름 · 상태로 고른 요청 타이머 — 태그 전부와 횟수. [JA] 状態で選んだタイマー — タグ全部と回数 */
    private static List<String> timers(MeterRegistry meters, String status) {
        return meters.find("http.server.requests").tag("status", status).timers().stream()
                .map(t -> t.getId().getTags() + " x" + t.count()).sorted().collect(Collectors.toList());
    }

    @Test
    @DisplayName("🔴 기동 직후 503 · 500 시리즈가 0 으로 있다 — uri 는 매핑의 실제 패턴, traffic=customer")
    void seriesExistAtZeroBeforeAnyRequest() {
        runner.run(ctx -> {
            MeterRegistry meters = ctx.getBean(MeterRegistry.class);
            List<Timer> search = List.copyOf(meters.find("http.server.requests").tag("status", "503").tag("method", "GET").timers());
            assertThat(search).hasSize(1);
            assertThat(search.get(0).count()).isZero();
            assertThat(search.get(0).getId().getTag(SyntheticTraffic.TAG)).isEqualTo(SyntheticTraffic.CUSTOMER);
            assertThat(search.get(0).getId().getTag("uri")).as("SLO 규칙 /?api/search.* 에 맞는다").matches("/?api/search.*");
            assertThat(timers(meters, "500")).hasSize(1).allMatch(s -> s.contains("uri=/api/order/create") && s.endsWith(" x0"));
            assertThat(meters.find("http.server.requests").tag("status", "200").timers()).as("5xx 만 — 200 은 만들지 않는다").isEmpty();
        });
    }

    @Test
    @DisplayName("🔴 실제 503(@ExceptionHandler · 직접) · 500 요청이 미리 만든 타이머와 같은 하나로 합쳐진다 — 태그가 하나라도 다르면 둘로 갈라진다")
    void realRequestsLandOnThePrecreatedSeries() {
        runner.run(ctx -> {
            MeterRegistry meters = ctx.getBean(MeterRegistry.class);
            MockMvc mvc = mvc(ctx);
            mvc.perform(get("/api/search").param("m", "busy"));
            mvc.perform(get("/api/search").param("m", "direct"));
            mvc.perform(post("/api/order/create").param("s", "503"));
            mvc.perform(post("/api/order/create").param("s", "500"));

            List<String> s503 = timers(meters, "503");
            assertThat(s503).as("검색 하나 · 주문 하나 — 미리 만든 것과 실제 것이 갈라지지 않았다").hasSize(2);
            assertThat(s503).anyMatch(s -> s.contains("uri=api/search") || s.contains("uri=/api/search"));
            assertThat(s503).allMatch(s -> s.endsWith(" x2") || s.endsWith(" x1"));
            assertThat(s503.stream().filter(s -> s.contains("search")).findFirst().orElseThrow()).endsWith(" x2");
            assertThat(timers(meters, "500")).hasSize(1).allMatch(s -> s.endsWith(" x1"));
        });
    }

    @Test
    @DisplayName("🔴 SLO 경로의 실제 핸들러에 붙어 있다 — 검색 GET /search 503 · 주문 생성 POST /create 500 · 503 (빠지면 조용히 과소 집계로 돌아간다)")
    void sloHandlersAreMarked() throws java.io.IOException {
        assertMarked("catalog-service/src/main/java/com/project/catalog_service/controller/SearchController.java",
                "@GetMapping(\"/search\")", "statuses = 503");
        assertMarked("order-service/src/main/java/com/project/order_service/controller/OrderController.java",
                "@PostMapping(\"/create\")", "statuses = { 500, 503 }");
    }

    /** 매핑 줄과 다음 메서드 선언 사이에 표시가 있다. [JA] マッピング行とメソッド宣言の間に印がある */
    private static void assertMarked(String file, String mapping, String statuses) throws java.io.IOException {
        java.nio.file.Path cwd = java.nio.file.Paths.get("").toAbsolutePath();
        java.nio.file.Path root = cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
        String src = java.nio.file.Files.readString(root.resolve(file));
        int at = src.indexOf(mapping);
        assertThat(at).as(file + " 에 " + mapping).isNotNegative();
        String head = src.substring(at, src.indexOf('(', src.indexOf("ResponseEntity<?>", at)));
        assertThat(head).as(file + " " + mapping + " 의 표시").contains("PrecreateErrorSeries(" + statuses + ")");
    }

    @Test
    @DisplayName("5xx 가 아닌 상태 · 메서드를 정하지 않은 매핑에는 붙일 수 없다 — 기동이 멈춘다")
    void rejectsMisuse() {
        runner.withUserConfiguration(NotAnError.class).run(ctx -> assertThat(ctx).hasFailed());
        runner.withUserConfiguration(AnyMethod.class).run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("ecommerce.metrics.precreate-error-series.enabled=false")
                .run(ctx -> assertThat(ctx.getBean(MeterRegistry.class).find("http.server.requests").timers()).isEmpty());
    }

    @Configuration(proxyBeanMethods = false)
    static class NotAnError {
        @RestController
        static class C {
            @GetMapping("/bad")
            @PrecreateErrorSeries(statuses = 404)
            String bad() {
                return "x";
            }
        }

        @Bean
        C c() {
            return new C();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class AnyMethod {
        @RestController
        static class C {
            @RequestMapping("/any")
            @PrecreateErrorSeries(statuses = 503)
            String any() {
                return "x";
            }
        }

        @Bean
        C c() {
            return new C();
        }
    }
}
