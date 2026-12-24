package com.project.order_service.stock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import com.project.common.dto.stock.StockReservationRequest;
import com.project.common.dto.stock.StockReservationResult;
import com.project.order_service.client.CatalogServiceClient;
import com.project.order_service.model.Order;
import com.project.order_service.model.OrderProduct;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * 결제 전 재고 예약 — order 쪽 (docs/59).
 *
 * <p>[JA] 決済前の在庫予約 — order 側(docs/59)。
 */
@DisplayName("OrderStockHold — 결제 전 재고 예약")
class OrderStockHoldTest {

    CatalogServiceClient catalog = mock(CatalogServiceClient.class);
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    OrderStockHold hold = new OrderStockHold(new FeignStockReservationPort(catalog), meters, true, 30);

    @AfterEach
    void clear() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static Order order() {
        Order o = Order.builder().orderId(77L).build();
        o.setOrderedProducts(List.of(
                OrderProduct.builder().productId(10L).colorId(5L).size("M").qty(2).name("티셔츠").build(),
                OrderProduct.builder().productId(11L).colorId(6L).size("L").qty(1).name("바지").build()));
        return o;
    }

    private double count(String result) {
        var c = meters.find(OrderStockHold.METRIC).tag("result", result).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    @DisplayName("주문의 모든 줄을 주문 id 로 잡는다 — 결제 확정 차감의 order-<id> 와 같은 키")
    void sendsAllLines() {
        when(catalog.reserveStock(any())).thenReturn(StockReservationResult.builder().held(true)
                .expiresAt(Instant.parse("2026-09-25T01:30:00Z")).build());

        OrderStockHold.Outcome out = hold.hold(order(), Duration.ofMinutes(30));

        ArgumentCaptor<StockReservationRequest> req = ArgumentCaptor.forClass(StockReservationRequest.class);
        verify(catalog).reserveStock(req.capture());
        assertThat(req.getValue().getOrderId()).isEqualTo(77L);
        assertThat(req.getValue().getTtlSeconds()).isEqualTo(1800);
        assertThat(req.getValue().getLines()).extracting(StockReservationRequest.Line::getProductId).containsExactly(10L, 11L);
        assertThat(out.isHeld()).isTrue();
        assertThat(out.holdUntil()).isNotNull();
        assertThat(count("held")).isEqualTo(1);
    }

    @Test
    @DisplayName("모자라면 SHORT 와 모자란 줄")
    void short_() {
        var shortage = StockReservationResult.Shortage.builder().productId(10L).colorId(5L).size("M").requested(2).available(1).build();
        when(catalog.reserveStock(any())).thenReturn(StockReservationResult.builder().held(false).shortages(List.of(shortage)).build());

        OrderStockHold.Outcome out = hold.hold(order(), Duration.ofMinutes(30));

        assertThat(out.isShort()).isTrue();
        assertThat(out.shortages()).containsExactly(shortage);
        assertThat(count("short")).isEqualTo(1);
    }

    @Test
    @DisplayName("🔴 catalog 에 닿지 못하면 막지 않는다(fail-open) — 세고, 예약 없이 간다")
    void failOpen() {
        when(catalog.reserveStock(any())).thenThrow(new RuntimeException("connect timed out"));

        OrderStockHold.Outcome out = hold.hold(order(), Duration.ofMinutes(30));

        assertThat(out.kind()).isEqualTo(OrderStockHold.Kind.UNAVAILABLE);
        assertThat(out.isShort()).isFalse();
        assertThat(count("unavailable")).isEqualTo(1);
    }

    @Test
    @DisplayName("꺼져 있으면 catalog 를 부르지 않는다")
    void disabled() {
        OrderStockHold off = new OrderStockHold(new FeignStockReservationPort(catalog), meters, false, 30);

        assertThat(off.hold(order(), Duration.ofMinutes(30)).kind()).isEqualTo(OrderStockHold.Kind.DISABLED);
        off.release(77L);
        verify(catalog, never()).reserveStock(any());
        verify(catalog, never()).releaseStock(any());
    }

    @Test
    @DisplayName("풀기 실패는 던지지 않는다 — catalog 의 만료가 푼다")
    void releaseSwallows() {
        doThrow(new RuntimeException("down")).when(catalog).releaseStock(77L);

        hold.release(77L);   // 예외 없음 [JA] 例外なし
        verify(catalog).releaseStock(77L);
    }

    @Test
    @DisplayName("🔴 트랜잭션 안에서는 커밋된 뒤에 푼다 — 롤백된 취소로 재고를 풀지 않는다")
    void releaseAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();

        hold.releaseAfterCommit(77L);
        verify(catalog, never()).releaseStock(any());

        TransactionSynchronizationUtils.triggerAfterCommit();
        verify(catalog).releaseStock(77L);
    }

    @Test
    @DisplayName("🔴 catalog 가 요청을 거절하면(HTTP 400 · gRPC INVALID_ARGUMENT) REJECTED — '닿지 못함' 으로 읽어 예약 없이 가지 않는다")
    void rejectionIsNotFailOpen() {
        feign.Request req = feign.Request.create(feign.Request.HttpMethod.POST, "/api/internal/stock/reservations",
                java.util.Map.of(), null, java.nio.charset.StandardCharsets.UTF_8, null);
        when(catalog.reserveStock(any())).thenThrow(new feign.FeignException.BadRequest("bad", req, null, java.util.Map.of()));

        OrderStockHold.Outcome out = hold.hold(order(), Duration.ofMinutes(30));

        assertThat(out.isRejected()).isTrue();
        assertThat(count("rejected")).isEqualTo(1);
        assertThat(count("unavailable")).isZero();
        assertThat(OrderStockHold.isRejection(io.grpc.Status.INVALID_ARGUMENT.asRuntimeException())).isTrue();
        assertThat(OrderStockHold.isRejection(io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException())).isFalse();
        assertThat(OrderStockHold.isRejection(io.grpc.Status.UNAVAILABLE.asRuntimeException())).isFalse();
    }

    @Test
    @DisplayName("🔴 경보 계수기는 기동 때 0 으로 있다(B-101) — 첫 fail-open 도 increase() 가 본다, 내보내는 이름은 order_stock_hold_total")
    void alertCountersExistAtZero() {
        hold.registerAlertCounters();
        var c = meters.find(OrderStockHold.METRIC).tag("result", "unavailable").counter();
        assertThat(c).as("첫 사고에 생기면 Prometheus 가 처음 보는 값이 1 — increase() 가 0").isNotNull();
        assertThat(c.count()).isZero();
        assertThat(c.getId().getConventionName(io.micrometer.core.instrument.config.NamingConvention.snakeCase))
                .as("경보식 이름의 바탕").isEqualTo("order_stock_hold");
    }

    // ── 합성 고객 여정(docs/133 §5-4) ──────────────────────────────────────────
    // [JA] 合成顧客の旅(docs/133 §5-4)

    private static Order syntheticOrder() {
        Order o = order();
        o.setSynthetic(true);
        return o;
    }

    @Test
    @DisplayName("예약 요청은 주문의 합성 표지를 싣는다 — 진짜 주문은 false, 합성 주문은 true")
    void requestCarriesTheOrderMarker() {
        when(catalog.reserveStock(any())).thenReturn(StockReservationResult.builder().held(true).build());

        hold.hold(order(), Duration.ofMinutes(30));
        hold.hold(syntheticOrder(), Duration.ofMinutes(30));

        ArgumentCaptor<StockReservationRequest> req = ArgumentCaptor.forClass(StockReservationRequest.class);
        verify(catalog, org.mockito.Mockito.times(2)).reserveStock(req.capture());
        assertThat(req.getAllValues()).extracting(StockReservationRequest::isSynthetic).containsExactly(false, true);
    }

    @Test
    @DisplayName("🔴 합성 주문은 catalog 에 닿지 못하면 가지 않는다(REJECTED) — 진짜 상품인지 가를 곳이 예약뿐이다")
    void syntheticOrderNeverProceedsUnverified() {
        when(catalog.reserveStock(any())).thenThrow(new RuntimeException("connect timed out"));

        OrderStockHold.Outcome out = hold.hold(syntheticOrder(), Duration.ofMinutes(30));

        assertThat(out.isRejected()).isTrue();
        assertThat(count("synthetic-unverified")).isEqualTo(1);
        // 진짜 주문은 예전 그대로 — 닿지 못하면 예약 없이 간다
        // [JA] 本物の注文は従来どおり — 到達できなければ予約なしで進む
        assertThat(hold.hold(order(), Duration.ofMinutes(30)).kind()).isEqualTo(OrderStockHold.Kind.UNAVAILABLE);
    }

    @Test
    @DisplayName("🔴 예약 기능이 꺼져 있어도 합성 주문은 가지 않는다 — 진짜 주문은 DISABLED 그대로")
    void syntheticOrderRejectedWhenHoldDisabled() {
        OrderStockHold off = new OrderStockHold(new FeignStockReservationPort(catalog), meters, false, 30);

        assertThat(off.hold(syntheticOrder(), Duration.ofMinutes(30)).isRejected()).isTrue();
        assertThat(off.hold(order(), Duration.ofMinutes(30)).kind()).isEqualTo(OrderStockHold.Kind.DISABLED);
    }

    @Test
    @DisplayName("합성 주문도 잡히면 HELD · 모자라면 SHORT — 닿은 결과는 바꾸지 않는다")
    void syntheticOrderKeepsRealOutcomes() {
        when(catalog.reserveStock(any())).thenReturn(StockReservationResult.builder().held(true).build());
        assertThat(hold.hold(syntheticOrder(), Duration.ofMinutes(30)).isHeld()).isTrue();

        when(catalog.reserveStock(any())).thenReturn(StockReservationResult.builder().held(false).shortages(List.of()).build());
        assertThat(hold.hold(syntheticOrder(), Duration.ofMinutes(30)).isShort()).isTrue();
    }
}
