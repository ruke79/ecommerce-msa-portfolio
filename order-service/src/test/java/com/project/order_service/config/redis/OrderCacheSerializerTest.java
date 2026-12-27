package com.project.order_service.config.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;

import com.project.common.dto.order.OrderDto;

/**
 * 주문 캐시는 날짜·시각이 있는 주문도 넣고 되읽는다.
 *
 * <p>🐛 기본 직렬화기는 {@code LocalDateTime} 에서 예외를 던져, 재고 예약 만료({@code stockHoldUntil})가 채워진 새 주문의 상세가 전부
 * 400 이었다.
 *
 * <p>[JA] 注文キャッシュは日付・時刻のある注文も入れて読み戻せる。
 *
 * <p>🐛 既定のシリアライザーは {@code LocalDateTime} で例外を投げ、在庫予約の期限({@code
 * stockHoldUntil})が埋まった新しい注文の詳細がすべて 400 だった。
 */
@DisplayName("주문 캐시 직렬화")
class OrderCacheSerializerTest {

    @Test
    @DisplayName("🔴 날짜·시각이 채워진 주문을 넣고 그대로 되읽는다")
    void roundTripsDates() {
        LocalDateTime hold = LocalDateTime.of(2026, 9, 26, 15, 30, 5);
        OrderDto dto = OrderDto.builder().id("891579158660068589").orderStatus("NOT_PROCESSED")
                .stockHoldUntil(hold).depositDeadline(hold.plusDays(2)).completedAt(hold.plusDays(7))
                .total(new BigDecimal("37.38")).products(List.of()).build();
        GenericJacksonJsonRedisSerializer serializer = RedisCacheConfig.cacheValueSerializer();

        Object back = serializer.deserialize(serializer.serialize(dto));

        assertThat(back).isInstanceOf(OrderDto.class);
        OrderDto read = (OrderDto) back;
        assertThat(read.getStockHoldUntil()).isEqualTo(hold);
        assertThat(read.getDepositDeadline()).isEqualTo(hold.plusDays(2));
        assertThat(read.getTotal()).isEqualByComparingTo("37.38");
    }

    @Test
    @DisplayName("옛 캐시 값에 지금은 없는 필드가 있어도 읽는다 — 배포 직후 400 을 내지 않는다")
    void ignoresUnknownFields() {
        String old = "{\"@class\":\"com.project.common.dto.order.OrderDto\",\"id\":\"1\",\"removedLater\":\"x\"}";

        Object back = RedisCacheConfig.cacheValueSerializer().deserialize(old.getBytes());

        assertThat(((OrderDto) back).getId()).isEqualTo("1");
    }

    /** Jackson 2 파드가 실제로 쓴 주문(2026-12-27, 걷어내기 직전의 직렬화기로 만든 것) — 고치지 않는다. [JA] Jackson 2 の Pod が実際に書いた注文 — 直さない。 */
    private static final String WRITTEN_BY_JACKSON2 = "{\"@class\":\"com.project.common.dto.order.OrderDto\",\"id\":\"891579158660068589\",\"trackingId\":null,\"products\":[\"java.util.ArrayList\",[]],\"shippingAddress\":null,\"paymentMethod\":null,"
            + "\"paymentStatus\":null,\"total\":[\"java.math.BigDecimal\",37.38],\"shippingPrice\":null,\"totalBeforeDiscount\":null,\"couponApplied\":null,"
            + "\"orderStatus\":\"NOT_PROCESSED\",\"paidCreatedAt\":null,\"deliveredCreatedAt\":null,\"completedAt\":null,\"autoCompleted\":false,"
            + "\"currency\":null,\"chargedAmount\":null,\"depositDeadline\":null,\"stockHoldUntil\":\"2026-09-26T15:30:05\",\"depositorName\":null,"
            + "\"refundedAmount\":null,\"awaitingReturn\":false,\"returnReceivedAt\":null,\"paid\":false}";

    @Test
    @DisplayName("🔴 Jackson 2 파드와 같은 바이트를 쓰고, 그 값을 읽는다 — 배포 · 되돌림 중에도 같은 값(docs/104 §2-3-3)")
    void sameShapeAsTheJackson2Pod() {
        LocalDateTime hold = LocalDateTime.of(2026, 9, 26, 15, 30, 5);
        OrderDto dto = OrderDto.builder().id("891579158660068589").orderStatus("NOT_PROCESSED")
                .stockHoldUntil(hold).total(new BigDecimal("37.38")).products(new java.util.ArrayList<>()).build();
        GenericJacksonJsonRedisSerializer now = RedisCacheConfig.cacheValueSerializer();

        assertThat(new String(now.serialize(dto), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(WRITTEN_BY_JACKSON2);

        assertThat(now.deserialize(WRITTEN_BY_JACKSON2.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .usingRecursiveComparison().isEqualTo(dto);
    }

    @Test
    @DisplayName("Jackson 2 파드가 쓴 값(원시값 자리에 null · 날짜는 글자)을 읽는다")
    void readsWhatJackson2Wrote() {
        String old = "{\"@class\":\"com.project.common.dto.order.OrderDto\",\"id\":\"1\",\"stockHoldUntil\":\"2026-09-26T15:30:05\","
                + "\"total\":[\"java.math.BigDecimal\",37.38],\"products\":[\"java.util.ArrayList\",[]]}";

        Object back = RedisCacheConfig.cacheValueSerializer().deserialize(old.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertThat(back).isInstanceOfSatisfying(OrderDto.class, read -> {
            assertThat(read.getStockHoldUntil()).isEqualTo(LocalDateTime.of(2026, 9, 26, 15, 30, 5));
            assertThat(read.getTotal()).isEqualByComparingTo("37.38");
        });
    }
}
