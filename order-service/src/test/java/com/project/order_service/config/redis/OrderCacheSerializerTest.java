package com.project.order_service.config.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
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

    /** 전환 전의 파드가 쓰던 직렬화기 그대로 — Jackson 2 를 걷어낼 때(5단계) 이것을 쓰는 시험과 함께 지운다. [JA] 移行前の Pod のシリアライザそのまま — 第 5 段階で消す。 */
    private static GenericJackson2JsonRedisSerializer jackson2Pod() {
        return new GenericJackson2JsonRedisSerializer().configure(mapper -> {
            mapper.registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule());
            mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
            mapper.disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        });
    }

    @Test
    @DisplayName("🔴 Jackson 2 파드와 같은 바이트를 쓰고, 서로의 값을 읽는다 — 배포 · 되돌림 중에도 같은 값(docs/104 §2-3-3)")
    void sameShapeAsTheJackson2Pod() {
        LocalDateTime hold = LocalDateTime.of(2026, 9, 26, 15, 30, 5);
        OrderDto dto = OrderDto.builder().id("891579158660068589").orderStatus("NOT_PROCESSED")
                .stockHoldUntil(hold).total(new BigDecimal("37.38")).products(new java.util.ArrayList<>()).build();
        GenericJackson2JsonRedisSerializer oldPod = jackson2Pod();
        GenericJacksonJsonRedisSerializer now = RedisCacheConfig.cacheValueSerializer();

        String byOld = new String(oldPod.serialize(dto), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(new String(now.serialize(dto), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(byOld);
        assertThat(byOld).contains("\"stockHoldUntil\":\"2026-09-26T15:30:05\"");

        assertThat(now.deserialize(oldPod.serialize(dto))).isInstanceOfSatisfying(OrderDto.class,
                read -> assertThat(read.getStockHoldUntil()).isEqualTo(hold));
        assertThat(oldPod.deserialize(now.serialize(dto))).isInstanceOfSatisfying(OrderDto.class,
                read -> assertThat(read.getTotal()).isEqualByComparingTo("37.38"));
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
