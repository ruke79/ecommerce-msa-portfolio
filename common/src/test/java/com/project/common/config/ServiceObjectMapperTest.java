package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.boot.http.converter.autoconfigure.ServerHttpMessageConvertersCustomizer;

import com.project.common.dto.order.OrderDto;
import com.project.common.dto.order.request.OrderRequest;

/**
 * 서비스의 JSON 매퍼 — Boot 가 만드는 Jackson 3 의 {@code JsonMapper} 하나에 {@link Jackson3Defaults} 가 기본값을 준다. HTTP 응답 · Feign ·
 * 아웃박스가 함께 쓴다.
 *
 * <p>화면(frontend/src/util/datetime.js 의 parseServerDate)은 ISO 문자열을 기대한다 — 날짜가 배열 · 초 단위 숫자로 나가면 입금 기한 ·
 * 환불 · 구매 확정 · 재고 예약 · 상담 목록의 시각이 깨진다. Boot 의 실제 자동 설정으로 띄워 변환기가 받는 매퍼를 본다.
 *
 * <p>Jackson 2 의 자동 설정(spring-boot-jackson2)은 Eureka 클라이언트가 끌고 와 운영 클래스패스에 남는다 — 그래서 여기서도 함께 띄우고,
 * 그래도 변환기와 주입되는 매퍼가 Jackson 3 하나인지 본다(docs/104 §2-3-5).
 *
 * <p>[JA] Jackson 2 の自動設定は Eureka クライアントが連れてくるので本番のクラスパスに残る — ここでも一緒に起動し、それでも変換器がJackson 3 一つかを見る。
 *
 * <p>[JA] サービスの JSON マッパー — Boot が作る Jackson 3 の JsonMapper 一つに Jackson3Defaults が既定値を与える。HTTP 応答 · Feign ·
 * アウトボックスが共に使う。画面は ISO 文字列を期待する — 日付が配列 · 秒の数値で出ると時刻が壊れる。
 */
@DisplayName("서비스 기본 매퍼 — JsonMapper 하나 · ISO 날짜 · 모르는 필드 무시")
class ServiceObjectMapperTest {

    private static final LocalDateTime DEADLINE = LocalDateTime.of(2026, 9, 21, 10, 0);
    private static final Instant AT = Instant.parse("2026-10-14T09:30:00.123Z");

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, Jackson2AutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class))
            .withInitializer(c -> c.getEnvironment().getPropertySources()
                    .addLast(new MapPropertySource("jackson3Defaults", Jackson3Defaults.PROPERTIES)));
    // 러너는 EnvironmentPostProcessor 를 돌리지 않는다 — Jackson3Defaults 가 서비스에 주는 값을 직접 ／ [JA] ランナーは EPP を回さない — Jackson3Defaults が与える値を直接

    /** Jackson 2 매퍼가 내던 응답 그대로(2026-12-27, 걷어내기 직전에 견준 것) — 고치지 않는다. [JA] Jackson 2 のマッパーが出していた応答そのまま — 直さない。 */
    private static final String ORDER_BY_JACKSON2 = "{\"id\":null,\"trackingId\":null,\"products\":null,\"shippingAddress\":null,\"paymentMethod\":null,\"paymentStatus\":null,\"total\":null,\"shippingPrice\":null,"
            + "\"totalBeforeDiscount\":null,\"couponApplied\":null,\"orderStatus\":null,\"paidCreatedAt\":null,\"deliveredCreatedAt\":null,\"completedAt\":null,"
            + "\"autoCompleted\":false,\"currency\":null,\"chargedAmount\":null,\"depositDeadline\":\"2026-09-21T10:00:00\",\"stockHoldUntil\":\"2026-09-21T10:00:00\","
            + "\"depositorName\":null,\"refundedAmount\":null,\"awaitingReturn\":false,\"returnReceivedAt\":null,\"paid\":false}";

    @Test
    @DisplayName("🔴 매퍼 빈은 JsonMapper 하나 — 하나 더 있으면 Boot 의 매퍼가 물러나 기본값을 잃는다")
    void singleMapperBean() {
        runner.run(ctx -> assertThat(ctx).hasSingleBean(tools.jackson.databind.ObjectMapper.class).hasSingleBean(JsonMapper.class));
        // Jackson 2 의 매퍼 빈은 Boot 가 만든 것 하나뿐(Eureka 용) — 우리 것은 없다 [JA] Jackson 2 のマッパー Bean は Boot のもの一つだけ
        runner.run(ctx -> assertThat(ctx.getBeanNamesForType(com.fasterxml.jackson.databind.ObjectMapper.class)).containsExactly("jackson2ObjectMapper"));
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
            Object order = OrderDto.builder().depositDeadline(DEADLINE).stockHoldUntil(DEADLINE).build();
            assertThat(http.writeValueAsString(order)).isEqualTo(ORDER_BY_JACKSON2);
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

    /** Lombok 의 {@code @Builder} 만 있는 형과 같은 모양 — 어노테이션 없는 패키지 전용 생성자. [JA] Lombok の {@code @Builder} だけの型と同じ形。 */
    static class BuilderOnly {
        private final String b;
        private final int a;

        BuilderOnly(String b, int a) {
            this.b = b;
            this.a = a;
        }

        public int getA() {
            return a;
        }

        public String getB() {
            return b;
        }
    }

    @Test
    @DisplayName("🔴 어노테이션 없는 생성자로 읽고 원시값 자리의 null 은 0 이다 — Jackson3Defaults 를 빼면 실패한다")
    void readsConstructorOnlyTypes() {
        runner.run(ctx -> {
            JsonMapper mapper = ctx.getBean(JsonMapper.class);
            BuilderOnly read = mapper.readValue("{\"b\":\"x\",\"a\":null}", BuilderOnly.class);
            assertThat(read.getB()).isEqualTo("x");
            assertThat(read.getA()).isZero();
        });
    }
}
