package com.project.common.observability;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.web.servlet.WebMvcObservationAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationConvention;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.ServerHttpObservationFilter;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * docs/118 2단계 — 서블릿 서비스의 {@code http.server.requests} 에 태그 {@code traffic}.
 *
 * <p>SLI 규칙(4단계)이 {@code traffic!="synthetic"} 으로 시험 · 탐침을 뺀다. 태그가 없거나 늘 {@code customer} 면 4단계는 아무것도
 * 빼지 못하고, 늘 {@code synthetic} 이면 손님 요청까지 빠져 SLI 가 빈다 — 둘 다 조용하다. 그래서 Boot 의 실제 자동 설정을 띄워
 * 필터에 요청을 흘리고 지표의 태그를 본다.
 *
 * <p>[JA] サーブレットのサービスの http.server.requests にタグ traffic。Boot の実際の自動設定でフィルターにリクエストを流し、
 *      指標のタグを見る(タグがない · 常に同じ値だと SLI 規則が黙って壊れる)。
 */
@DisplayName("traffic 태그 — 서블릿 http.server.requests (docs/118 2단계)")
class TrafficTagTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ObservationAutoConfiguration.class, MetricsAutoConfiguration.class,
                    SimpleMetricsExportAutoConfiguration.class, WebMvcObservationAutoConfiguration.class,
                    TrafficTagAutoConfiguration.class));

    /** 자동 설정이 만든 관측 필터에 요청 하나를 흘리고, 그 요청의 타이머가 가진 traffic 값. [JA] フィルターに一つ流しタグを読む */
    private static String send(org.springframework.context.ApplicationContext ctx, String uri, String header) throws Exception {
        @SuppressWarnings("unchecked")
        FilterRegistrationBean<ServerHttpObservationFilter> reg = ctx.getBean(FilterRegistrationBean.class);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
        if (header != null) {
            req.addHeader(SyntheticTraffic.HEADER, header);
        }
        reg.getFilter().doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
        MeterRegistry meters = ctx.getBean(MeterRegistry.class);
        List<String> values = new ArrayList<>();
        for (Timer t : meters.find("http.server.requests").timers()) {
            values.add(t.getId().getTag(SyntheticTraffic.TAG) + ":" + t.count());
        }
        meters.clear();
        assertThat(values).as("요청 하나 → 타이머 하나").hasSize(1);
        return values.get(0).split(":")[0];
    }

    @Test
    @DisplayName("🔴 허용 목록의 머리 값은 synthetic · 머리 없음 · 모르는 값은 customer — 실제 Boot 필터를 지난 타이머에서")
    void servletRequestTimerCarriesTrafficTag() {
        runner.run(ctx -> {
            assertThat(ctx).hasSingleBean(ServerRequestObservationConvention.class);
            assertThat(send(ctx, "/api/search", "k6")).isEqualTo("synthetic");
            assertThat(send(ctx, "/api/search", "site-probe")).isEqualTo("synthetic");
            assertThat(send(ctx, "/api/search", " Search-Canary ")).as("공백 · 대소문자 무시").isEqualTo("synthetic");
            assertThat(send(ctx, "/api/search", null)).isEqualTo("customer");
            assertThat(send(ctx, "/api/search", "my-own-tool")).as("모르는 값은 손님 — SLI 에서 보인다").isEqualTo("customer");
        });
    }

    @Test
    @DisplayName("기본 태그(method · uri · status · outcome)는 그대로 — SLO 규칙이 읽는다")
    void defaultTagsAreKept() {
        runner.run(ctx -> {
            @SuppressWarnings("unchecked")
            FilterRegistrationBean<ServerHttpObservationFilter> reg = ctx.getBean(FilterRegistrationBean.class);
            reg.getFilter().doFilter(new MockHttpServletRequest("GET", "/x"), new MockHttpServletResponse(), new MockFilterChain());
            Timer t = ctx.getBean(MeterRegistry.class).find("http.server.requests").timer();
            assertThat(t).isNotNull();
            assertThat(t.getId().getTags()).extracting(tag -> tag.getKey())
                    .contains("method", "uri", "status", "outcome", "exception", "error", SyntheticTraffic.TAG);
        });
    }

    @Test
    @DisplayName("끌 수 있고 · 서비스가 자기 규칙을 두면 물러난다")
    void canBeDisabledAndBacksOff() {
        runner.withPropertyValues("ecommerce.metrics.traffic-tag.enabled=false")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(TrafficTagAutoConfiguration.TrafficServerRequestObservationConvention.class));
        runner.withUserConfiguration(OwnConvention.class)
                .run(ctx -> assertThat(ctx).doesNotHaveBean(TrafficTagAutoConfiguration.TrafficServerRequestObservationConvention.class));
    }

    @Configuration(proxyBeanMethods = false)
    static class OwnConvention {
        @Bean
        ServerRequestObservationConvention own() {
            return new DefaultServerRequestObservationConvention();
        }
    }

    @Test
    @DisplayName("🔴 자동 설정 목록에 있다 · 어느 서비스도 자기 서블릿 관측 규칙을 두지 않는다(두면 traffic 이 조용히 빠진다)")
    void registeredAndNotOverridden() throws IOException {
        String imports = new ClassPathResource("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports")
                .getContentAsString(StandardCharsets.UTF_8);
        assertThat(imports.lines()).contains(TrafficTagAutoConfiguration.class.getName());

        Path root = repoRoot();
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.filter(f -> f.toString().endsWith(".java"))
                    .filter(f -> f.toString().contains("/src/main/"))
                    .filter(f -> !f.toString().contains("/build/") && !f.toString().contains("/bin/") && !f.toString().contains("/node_modules/"))
                    .toList()) {
                if (p.endsWith("TrafficTagAutoConfiguration.java")) {
                    continue;
                }
                String s = Files.readString(p);
                if (s.contains("org.springframework.http.server.observation.ServerRequestObservationConvention")
                        || s.contains("org.springframework.http.server.observation.DefaultServerRequestObservationConvention")) {
                    offenders.add(root.relativize(p).toString());
                }
            }
        }
        assertThat(offenders).as("서블릿 관측 규칙을 따로 두면 TrafficTagAutoConfiguration 이 물러난다 — 그 규칙에 traffic 을 더한다").isEmpty();
    }

    @Test
    @DisplayName("허용 목록은 docs/118 §2-2 와 같다 — 일본어판은 늘 · 한국어판은 있을 때(포트폴리오 사본에는 없다)")
    void allowlistMatchesDesignDoc() throws IOException {
        assertThat(allowlistIn("docs/118-synthetic-traffic-separation.md", "許可リスト(", ")に")).as("docs/118 §2-2(일본어판)")
                .isEqualTo(SyntheticTraffic.ALLOWED);
        Path ko = repoRoot().resolve("docs/118-synthetic-traffic-separation.ko.md");
        if (Files.exists(ko)) {
            assertThat(allowlistIn("docs/118-synthetic-traffic-separation.ko.md", "허용 목록(", ")에")).as("docs/118 §2-2(한국어판)")
                    .isEqualTo(SyntheticTraffic.ALLOWED);
        }
    }

    /** 문서의 허용 목록 괄호 안의 `값` 들. [JA] 文書の許可リストの括弧内の値 */
    private static java.util.Set<String> allowlistIn(String doc, String open, String close) throws IOException {
        String line = Files.readString(repoRoot().resolve(doc)).lines().filter(l -> l.contains(open)).findFirst().orElseThrow();
        String list = line.substring(line.indexOf(open) + open.length(), line.indexOf(close, line.indexOf(open)));
        java.util.Set<String> inDoc = new java.util.HashSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("`([^`]+)`").matcher(list);
        while (m.find()) {
            inDoc.add(m.group(1));
        }
        return inDoc;
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }
}
