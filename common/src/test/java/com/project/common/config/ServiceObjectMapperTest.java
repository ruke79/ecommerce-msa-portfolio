package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.common.dto.order.OrderDto;
import com.project.common.dto.order.request.OrderRequest;

/**
 * cart · order · chat 의 기본 ObjectMapper({@link RedisConfig#objectMapper}) — Boot 의 기본값으로 HTTP 응답을 쓰는가.
 *
 * <p>예전 맨 {@code new ObjectMapper()} 는 Boot 의 자동 설정 매퍼를 밀어내고 HTTP 변환기에 들어가, 날짜를 배열 · 초 단위 숫자로
 * 냈다. 화면(frontend/src/util/datetime.js 의 parseServerDate)은 ISO 문자열을 기대해 입금 기한 · 환불 · 구매 확정 · 재고 예약 ·
 * 상담 목록의 시각이 깨졌다. 여기서는 Boot 의 실제 자동 설정과 함께 띄워 HTTP 변환기가 받는 매퍼를 본다.
 *
 * <p>[JA] cart・order・chat の既定の ObjectMapper — Boot の既定値で HTTP 応答を書くか。以前の素の {@code new ObjectMapper()} は
 * 日付を配列・秒の数値で出し、画面の時刻が壊れていた。Boot の実際の自動設定と一緒に起動し、HTTP 変換器が受けるマッパーを見る。
 */
@DisplayName("서비스 기본 매퍼 — HTTP 응답(Jackson 3) · 주입 ObjectMapper(Jackson 2) 모두 ISO 날짜 · 모르는 필드 무시")
class ServiceObjectMapperTest {

    private static final LocalDateTime DEADLINE = LocalDateTime.of(2026, 9, 21, 10, 0);
    private static final Instant AT = Instant.parse("2026-10-14T09:30:00.123Z");

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, Jackson2AutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class))
            .withUserConfiguration(RedisConfig.class)
            .withInitializer(c -> c.getEnvironment().getPropertySources()
                    .addLast(new MapPropertySource("jackson3Defaults", Jackson3Defaults.PROPERTIES)));
    // 러너는 EnvironmentPostProcessor 를 돌리지 않는다 — Jackson3Defaults 가 서비스에 주는 값을 직접 ／ [JA] ランナーは EPP を回さない — Jackson3Defaults が与える値を直接


    /** 입금 기한(LocalDateTime) · 시각(Instant)이 ISO 문자열이고, 모르는 필드가 있는 요청 본문을 읽는다. */
    // [JA] 入金期限(LocalDateTime)· 時刻(Instant)が ISO 文字列で、未知のフィールドのあるリクエスト本文を読む。
    private static void assertServiceDefaults(ObjectMapper m) throws Exception {
        JsonNode order = m.valueToTree(OrderDto.builder().depositDeadline(DEADLINE).stockHoldUntil(DEADLINE).build());
        assertThat(order.get("depositDeadline").isTextual()).as("배열이면 화면이 \"2026,9,21,10,0\" 을 보인다: %s",
                order.get("depositDeadline")).isTrue();
        assertThat(order.get("depositDeadline").asText()).isEqualTo("2026-09-21T10:00:00");
        assertThat(order.get("stockHoldUntil").asText()).isEqualTo("2026-09-21T10:00:00");

        JsonNode at = m.valueToTree(Map.of("lastMessageAt", AT));
        assertThat(at.get("lastMessageAt").asText()).as("초 단위 숫자면 화면이 1970-01-21 을 보인다")
                .isEqualTo("2026-10-14T09:30:00.123Z");

        OrderRequest read = m.readValue("{\"paymentMethod\":\"paypal\",\"addedByNewerFrontend\":1}", OrderRequest.class);
        assertThat(read.getPaymentMethod()).isEqualTo("paypal");
    }

    @Test
    @DisplayName("주입되는 ObjectMapper(코드 · Kafka · 아웃박스용 Jackson 2)는 objectMapper 하나 — ISO 날짜 · 모르는 필드 무시")
    void injectedMapperHasServiceDefaults() {
        runner.run(ctx -> {
            ObjectMapper injected = ctx.getBean(ObjectMapper.class);
            assertThat(injected).isSameAs(ctx.getBean("objectMapper"));
            // 캐시 매퍼는 빈이 아니다(RedisConfig.cacheJsonMapper) — JsonMapper 빈이 하나 더 있으면 Boot 의 매퍼가 물러난다
            // [JA] キャッシュマッパーは Bean ではない — JsonMapper の Bean がもう一つあると Boot のマッパーが引いてしまう
            assertThat(ctx.containsBean("cacheObjectMapper")).isFalse();
            assertThat(ctx.getBeansOfType(tools.jackson.databind.json.JsonMapper.class)).hasSize(1);
            assertServiceDefaults(injected);
        });
    }

    @Test
    @DisplayName("🔴 HTTP 변환기는 Jackson 3(Boot 의 JsonMapper) 하나 — Jackson 2 때와 같은 글자로 쓰고 모르는 필드를 무시한다")
    void httpConverterIsJackson3WithTheSameOutput() {
        runner.run(ctx -> {
            // Boot 4 — 변환기는 빈이 아니라 고객화기가 서버 변환기 목록에 넣는다. Boot 가 하는 대로 목록을 만들어 그 안의 매퍼를 본다.
            // [JA] Boot 4 では変換器は Bean ではなくカスタマイザーが一覧に入れる。Boot と同じく一覧を作り、その中のマッパーを見る
            HttpMessageConverters.ServerBuilder builder = HttpMessageConverters.forServer();
            ctx.getBeanProvider(ServerHttpMessageConvertersCustomizer.class).orderedStream().forEach(c -> c.customize(builder));
            JsonMapper http = null;
            for (HttpMessageConverter<?> c : builder.build()) {
                assertThat(c).as("Jackson 2 변환기가 남으면 어느 쪽이 쓰는지가 순서에 달린다").isNotInstanceOf(MappingJackson2HttpMessageConverter.class);
                if (c instanceof JacksonJsonHttpMessageConverter j) {
                    http = j.getMapper();
                }
            }
            assertThat(http).as("JSON 변환기가 없다").isSameAs(ctx.getBean(JsonMapper.class));

            // 화면이 받는 글자가 전환 전(Jackson 2 매퍼)과 같다 — 날짜는 ISO 문자열 [JA] 画面が受ける文字が移行前と同じ — 日付は ISO 文字列
            ObjectMapper before = ctx.getBean(ObjectMapper.class);
            Object order = OrderDto.builder().depositDeadline(DEADLINE).stockHoldUntil(DEADLINE).build();
            assertThat(http.writeValueAsString(order)).isEqualTo(before.writeValueAsString(order))
                    .contains("\"depositDeadline\":\"2026-09-21T10:00:00\"");
            assertThat(http.writeValueAsString(Map.of("lastMessageAt", AT))).isEqualTo("{\"lastMessageAt\":\"2026-10-14T09:30:00.123Z\"}");
            OrderRequest read = http.readValue("{\"paymentMethod\":\"paypal\",\"addedByNewerFrontend\":1}", OrderRequest.class);
            assertThat(read.getPaymentMethod()).isEqualTo("paypal");
        });
    }

    @Test
    @DisplayName("🔴 Feign 의 변환기도 같은 Jackson 3 매퍼 — 서비스 간 호출의 JSON 이 HTTP 응답과 같은 규칙")
    void feignUsesTheSameJackson3Mapper() {
        runner.run(ctx -> {
            var converters = new org.springframework.cloud.openfeign.support.FeignHttpMessageConverters(
                    ctx.getBeanProvider(org.springframework.boot.http.converter.autoconfigure.ClientHttpMessageConvertersCustomizer.class),
                    ctx.getBeanProvider(org.springframework.cloud.openfeign.support.HttpMessageConverterCustomizer.class)).getConverters();
            assertThat(converters).noneMatch(c -> c instanceof MappingJackson2HttpMessageConverter);
            assertThat(converters).filteredOn(c -> c instanceof JacksonJsonHttpMessageConverter)
                    .singleElement()
                    .satisfies(c -> assertThat(((JacksonJsonHttpMessageConverter) c).getMapper()).isSameAs(ctx.getBean(JsonMapper.class)));
        });
    }

    @Test
    @DisplayName("🔴 서비스가 뜰 때 Jackson3Defaults 가 실린다(spring.factories) — 가장 낮은 우선순위라 서비스 설정이 덮을 수 있다")
    void defaultsAreRegisteredAndOverridable() {
        try (var ctx = new org.springframework.boot.builder.SpringApplicationBuilder(JacksonAutoConfiguration.class)
                .web(org.springframework.boot.WebApplicationType.NONE)
                .properties("spring.main.banner-mode=off")
                .run("--spring.jackson.mapper.sort-creator-properties-first=true")) {
            Jackson3Defaults.PROPERTIES.forEach((key, value) -> {
                if (!key.endsWith("sort-creator-properties-first")) {
                    assertThat(ctx.getEnvironment().getProperty(key)).as(key).isEqualTo(value);
                }
            });
            assertThat(ctx.getEnvironment().getProperty("spring.jackson.mapper.sort-creator-properties-first")).isEqualTo("true");
            JsonMapper mapper = ctx.getBean(JsonMapper.class);
            assertThat(mapper.isEnabled(tools.jackson.databind.MapperFeature.DETECT_PARAMETER_NAMES)).isTrue();
            assertThat(mapper.isEnabled(tools.jackson.databind.MapperFeature.SORT_CREATOR_PROPERTIES_FIRST)).isTrue();
        }
    }

    @Test
    @DisplayName("spring.jackson2.* 설정이 먹는다(Boot 4 의 Jackson 2 접두사) — Boot 의 빌더로 만든다")
    void springJacksonPropertiesApply() {
        runner.withPropertyValues("spring.jackson2.serialization.indent-output=true")
                .run(ctx -> assertThat(ctx.getBean(ObjectMapper.class).writeValueAsString(Map.of("a", 1))).contains("\n"));
    }

    @Test
    @DisplayName("빌더가 없는 문맥에서도 같은 기본값")
    void sameDefaultsWithoutBootBuilder() throws Exception {
        ObjectMapper m = new RedisConfig().objectMapper(
                new StaticListableBeanFactory().getBeanProvider(Jackson2ObjectMapperBuilder.class));
        assertServiceDefaults(m);
    }
}
