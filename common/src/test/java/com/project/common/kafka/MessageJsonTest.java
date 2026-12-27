package com.project.common.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.kafka.support.serializer.JacksonJsonDeserializer;
import org.springframework.kafka.support.serializer.JacksonJsonSerializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;

import com.project.common.constants.OrderStatus;
import com.project.common.constants.PaymentProvider;
import com.project.common.constants.PaymentStatus;
import com.project.common.message.dto.request.CartEmptyItem;
import com.project.common.message.dto.request.CartEmptyRequest;
import com.project.common.message.dto.request.CartRollbackRequest;
import com.project.common.message.dto.request.CouponRollbackRequest;
import com.project.common.message.dto.request.CouponUseRequest;
import com.project.common.message.dto.request.OrderProductRequest;
import com.project.common.message.dto.request.OutgoingMailRequest;
import com.project.common.message.dto.request.PaymentRequest;
import com.project.common.message.dto.request.ProductUpdateRequest;
import com.project.common.message.dto.request.UserCreatedRequest;
import com.project.common.message.dto.response.PaymentResponse;

/**
 * Kafka 메시지 JSON 을 Jackson 3 으로 옮겨도 토픽 · DLT 에 남은 것과 옛 파드가 쓰는 것이 그대로 통한다(docs/104 §2-3-4).
 *
 * <p>{@link #messages()} 의 글자는 <b>옮기기 전 Jackson 2 판이 실제로 쓴 것</b>을 옮겨 적었다 — 다르면 글자가 아니라 직렬화기를 고친다.
 * Jackson 2 직렬화기와 서로 읽는 시험은 의존성을 뺄 때(5단계) 함께 지운다.
 *
 * <p>[JA] Kafka メッセージ JSON を Jackson 3 へ移しても、トピック · DLT に残る分と古い Pod が書く分がそのまま通じる。期待値の文字列は
 * <b>移行前の Jackson 2 版が実際に書いたもの</b> — 違えば文字列ではなくシリアライザを直す。相互読み取りの試験は第 5 段階で消す。
 */
@DisplayName("Kafka 메시지 JSON — Jackson 2 때와 같은 바이트 · 같은 읽기")
class MessageJsonTest {

    static Stream<Arguments> messages() {
        ProductUpdateRequest stock = new ProductUpdateRequest();
        stock.setEventId("e-1");
        stock.setRestock(true);
        stock.setOrderProducts(new ArrayList<>(List.of(new OrderProductRequest(5L, 2, "M", 891579158660068589L))));
        return Stream.of(
                Arguments.of(CouponUseRequest.builder().userId(7L).discount(10).totalAfterDiscount(new BigDecimal("12.50")).build(),
                        "{\"userId\":7,\"discount\":10,\"totalAfterDiscount\":12.50}"),
                Arguments.of(UserCreatedRequest.builder().userId(7L).username("u").nickname("n").build(),
                        "{\"userId\":7,\"image\":null,\"username\":\"u\",\"nickname\":\"n\",\"synthetic\":false}"),
                Arguments.of(OutgoingMailRequest.builder().sourceEventId("s").toEmail("a@example.invalid").kind("K")
                                .params(Map.of("a", "1")).locale("ko").build(),
                        "{\"sourceEventId\":\"s\",\"toEmail\":\"a@example.invalid\",\"recipientUserId\":null,\"kind\":\"K\","
                                + "\"params\":{\"a\":\"1\"},\"locale\":\"ko\"}"),
                Arguments.of(new CartRollbackRequest(7L, 2), "{\"userId\":7,\"qty\":2}"),
                Arguments.of(new CartEmptyRequest(7L, true, new ArrayList<>(List.of(new CartEmptyItem(5L, "M", 1L, 2))), 9L),
                        "{\"userId\":7,\"emptyCart\":true,\"items\":[{\"productId\":5,\"size\":\"M\",\"colorId\":1,\"qty\":2}],\"orderId\":9}"),
                Arguments.of(stock,
                        "{\"orderProducts\":[{\"productId\":5,\"qty\":2,\"size\":\"M\",\"colorId\":891579158660068589}],"
                                + "\"eventId\":\"e-1\",\"restock\":true}"),
                Arguments.of(new CouponRollbackRequest(7L, "C", 9L), "{\"userId\":7,\"couponName\":\"C\",\"orderId\":9}"),
                Arguments.of(PaymentRequest.builder().orderId(1L).customerId(7L).trackingId("t").paymentProvider(PaymentProvider.PAYPAL)
                                .amounts(new BigDecimal("37.380")).orderStatus(OrderStatus.NOT_PROCESSED)
                                .createdAt(LocalDateTime.of(2026, 12, 24, 1, 2, 3)).build(),
                        "{\"orderId\":1,\"customerId\":7,\"trackingId\":\"t\",\"paymentProvider\":\"PAYPAL\",\"providerPaymentId\":null,"
                                + "\"couponName\":null,\"amounts\":37.380,\"orderStatus\":\"NOT_PROCESSED\",\"paymentType\":null,"
                                + "\"paymentStatus\":null,\"createdAt\":[2026,12,24,1,2,3]}"),
                Arguments.of(PaymentResponse.builder().paymentId(3L).orderId(1L).amounts(new BigDecimal("1E+3"))
                                .paymentStatus(PaymentStatus.FAILED).build(),
                        "{\"paymentId\":3,\"orderId\":1,\"customerId\":null,\"couponName\":null,\"amounts\":1E+3,\"paymentStatus\":\"FAILED\"}"));
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String typeId(RecordHeaders headers) {
        return new String(headers.lastHeader("__TypeId__").value(), StandardCharsets.UTF_8);
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("messages")
    @DisplayName("🔴 옮기기 전과 같은 바이트 · 같은 타입 헤더를 쓴다 — 매퍼 없이 만들면 순서와 날짜가 바뀐다")
    void writesTheSameBytes(Object message, String jackson2Json) {
        RecordHeaders headers = new RecordHeaders();
        try (JacksonJsonSerializer<Object> serializer = new MessageJsonSerializer<>()) {
            assertThat(new String(serializer.serialize("t", headers, message), StandardCharsets.UTF_8)).isEqualTo(jackson2Json);
        }
        assertThat(typeId(headers)).isEqualTo(message.getClass().getName());
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("messages")
    @DisplayName("옛 파드 ↔ 새 파드 — 서로가 쓴 JSON 을 같은 값으로 읽는다(5단계에서 지운다)")
    @SuppressWarnings({"unchecked", "removal", "deprecation"})
    void readsAcrossVersions(Object message, String jackson2Json) {
        Class<Object> type = (Class<Object>) message.getClass();
        RecordHeaders oldHeaders = new RecordHeaders();
        RecordHeaders newHeaders = new RecordHeaders();
        try (JsonSerializer<Object> oldWriter = new JsonSerializer<>();
             JacksonJsonSerializer<Object> newWriter = new MessageJsonSerializer<>();
             JacksonJsonDeserializer<Object> newReader = MessageJson.deserializer(type);
             JsonDeserializer<Object> oldReader = new JsonDeserializer<>(type, true)) {
            oldReader.addTrustedPackages(KafkaTrustedPackages.MESSAGE_DTO);
            byte[] fromOld = oldWriter.serialize("t", oldHeaders, message);
            byte[] fromNew = newWriter.serialize("t", newHeaders, message);
            assertThat(fromOld).as("고정한 글자가 실제 Jackson 2 의 것인가").isEqualTo(utf8(jackson2Json));

            assertThat(newReader.deserialize("t", oldHeaders, fromOld)).usingRecursiveComparison().isEqualTo(message);
            assertThat(oldReader.deserialize("t", newHeaders, fromNew)).usingRecursiveComparison().isEqualTo(message);
        }
    }

    /**
     * 손 발행 · CDC · 옛 프로듀서의 JSON. 여기서 던지면 재시도 끝에 DLT 로 간다 — 예전에 읽던 레코드는 계속 읽어야 한다.
     * [JA] 手動発行 · CDC · 旧プロデューサーの JSON。ここで投げると再試行の末に DLT へ行く — 以前読めたレコードは読み続ける。
     */
    @Test
    @DisplayName("🔴 예전에 읽던 모양을 계속 읽는다 — null 원시값 · 모르는 필드 · 뒤에 붙은 글자 · ISO 날짜")
    void keepsReadingWhatItUsedToRead() {
        try (JacksonJsonDeserializer<CartRollbackRequest> carts = MessageJson.deserializer(CartRollbackRequest.class);
             JacksonJsonDeserializer<CouponRollbackRequest> coupons = MessageJson.deserializer(CouponRollbackRequest.class);
             JacksonJsonDeserializer<PaymentRequest> payments = MessageJson.deserializer(PaymentRequest.class)) {
            assertThat(carts.deserialize("t", utf8("{\"userId\":7,\"qty\":null}")).getQty()).isZero();
            assertThat(carts.deserialize("t", utf8("{\"userId\":7,\"qty\":2} x")).getQty()).isEqualTo(2);
            // 이 DTO 에는 @JsonIgnoreProperties 가 없다 — 매퍼 설정만이 지킨다. [JA] この DTO には注釈が無い — マッパーの設定だけが守る。
            assertThat(coupons.deserialize("t", utf8("{\"userId\":7,\"addedLater\":1}")).getUserId()).isEqualTo(7L);
            assertThat(payments.deserialize("t", utf8("{\"createdAt\":\"2026-12-24T01:02:03\"}")).getCreatedAt())
                    .isEqualTo(LocalDateTime.of(2026, 12, 24, 1, 2, 3));
        }
    }

    @Test
    @DisplayName("깨진 JSON 은 여전히 던진다 — ErrorHandlingDeserializer 가 원본 바이트를 DLT 로 보낸다")
    void brokenJsonStillFails() {
        try (JacksonJsonDeserializer<CartRollbackRequest> reader = MessageJson.deserializer(CartRollbackRequest.class)) {
            assertThatThrownBy(() -> reader.deserialize("t", utf8("{\"userId\":")))
                    .isInstanceOf(org.apache.kafka.common.errors.SerializationException.class);
        }
    }
}
