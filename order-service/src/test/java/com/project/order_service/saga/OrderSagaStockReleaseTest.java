package com.project.order_service.saga;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.constants.OrderStatus;
import com.project.common.message.dto.response.PaymentResponse;
import com.project.order_service.model.Order;
import com.project.order_service.ports.output.message.publisher.CartRollbackKafkaPublisher;
import com.project.order_service.ports.output.message.publisher.CouponRollbackKafkaPublisher;
import com.project.order_service.repository.jpa.OrderProductRepository;
import com.project.order_service.repository.jpa.OrderRepository;
import com.project.order_service.stock.OrderStockHold;

/**
 * 결제가 실패해 주문을 접으면 잡아 둔 재고를 푼다 (docs/59).
 *
 * <p>접는 상태는 {@link OrderSaga#AWAITING_PAYMENT} — 카드(NOT_PROCESSED)와 무통장입금(UNPAID) 둘 다다.
 * 결제된 주문에 취소가 오면 세기만 한다.
 *
 * <p>[JA] 決済が失敗して注文を畳むと、確保していた在庫を解く(docs/59)。畳む状態は {@link OrderSaga#AWAITING_PAYMENT} —
 * カード(NOT_PROCESSED)と銀行振込(UNPAID)の両方。決済済みの注文にキャンセルが来たら数えるだけ。
 */
@DisplayName("OrderSaga.rollback — 결제 실패 시 보상과 재고 예약 해제")
class OrderSagaStockReleaseTest {

    OrderRepository orders = mock(OrderRepository.class);
    OrderStockHold stockHold = mock(OrderStockHold.class);
    CouponRollbackKafkaPublisher couponRollback = mock(CouponRollbackKafkaPublisher.class);
    OrderSaga saga = new OrderSaga(orders, mock(OrderProductRepository.class), mock(com.project.order_service.outbox.PaymentOutboxHelper.class), couponRollback, mock(CartRollbackKafkaPublisher.class));

    {
        saga.setStockHold(stockHold);
        when(orders.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));
    }

    @Test
    @DisplayName("결제 전 주문이 결제 실패로 접히면 예약을 푼다(커밋 뒤)")
    void releasesOnRollback() {
        Order order = Order.builder().orderId(1L).customerId(7L).orderStatus(OrderStatus.NOT_PROCESSED).build();
        when(orders.findByOrderIdAndOrderStatusIn(1L, OrderSaga.AWAITING_PAYMENT)).thenReturn(Optional.of(order));

        saga.rollback(PaymentResponse.builder().orderId(1L).build());

        verify(stockHold).releaseAfterCommit(1L);
    }

    @Test
    @DisplayName("접을 주문이 없으면(이미 결제됨 등) 풀지 않는다")
    void noReleaseWhenNothingRolledBack() {
        when(orders.findByOrderIdAndOrderStatusIn(any(), any())).thenReturn(Optional.empty());

        saga.rollback(PaymentResponse.builder().orderId(1L).build());

        verify(stockHold, never()).releaseAfterCommit(any());
    }

    @Test
    @DisplayName("🔴 쿠폰 보상에 주문 id 를 싣는다 — coupon 은 이 주문이 쓴 쿠폰일 때만 되돌린다")
    void couponRollbackCarriesTheOrder() {
        Order order = Order.builder().orderId(1L).customerId(7L).couponApplied("WELCOME").orderStatus(OrderStatus.NOT_PROCESSED).build();
        when(orders.findByOrderIdAndOrderStatusIn(1L, OrderSaga.AWAITING_PAYMENT)).thenReturn(Optional.of(order));

        saga.rollback(PaymentResponse.builder().orderId(1L).build());

        org.mockito.ArgumentCaptor<com.project.common.message.dto.request.CouponRollbackRequest> sent =
                org.mockito.ArgumentCaptor.forClass(com.project.common.message.dto.request.CouponRollbackRequest.class);
        verify(couponRollback).publish(sent.capture());
        org.assertj.core.api.Assertions.assertThat(sent.getValue().getOrderId()).isEqualTo(1L);
        org.assertj.core.api.Assertions.assertThat(sent.getValue().getUserId()).isEqualTo(7L);
    }

    private double cancelForPaidCount() {
        var c = ((io.micrometer.core.instrument.MeterRegistry) org.springframework.test.util.ReflectionTestUtils.getField(saga, "meters"))
                .find(OrderSaga.CANCEL_FOR_PAID_METRIC).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    @DisplayName("🔴 입금 대기(UNPAID) 주문도 결제 취소로 접히고 쿠폰 · 재고 예약이 돌아간다 — 예전에는 아무 보상도 하지 않았다")
    void unpaidIsRolledBackToo() {
        Order order = Order.builder().orderId(1L).customerId(7L).couponApplied("WELCOME")
                .orderStatus(OrderStatus.UNPAID).build();
        when(orders.findByOrderIdAndOrderStatusIn(1L, OrderSaga.AWAITING_PAYMENT)).thenReturn(Optional.of(order));

        saga.rollback(PaymentResponse.builder().orderId(1L).build());

        org.assertj.core.api.Assertions.assertThat(order.getOrderStatus()).isEqualTo(OrderStatus.CANCELED);
        verify(couponRollback).publish(any());
        verify(stockHold).releaseAfterCommit(1L);
    }

    @Test
    @DisplayName("🔴 결제 취소가 이미 결제된 주문에 오면 세고(경보) 주문 · 쿠폰 · 예약은 건드리지 않는다 — 이미 취소된 주문의 재전달은 세지 않는다")
    void cancelForPaidOrderIsCounted() {
        when(orders.findByOrderIdAndOrderStatusIn(any(), any())).thenReturn(Optional.empty());
        PaymentResponse canceled = PaymentResponse.builder().orderId(1L).paymentId(9L).build();

        Order paid = Order.builder().orderId(1L).customerId(7L).orderStatus(OrderStatus.DISPATCHED).build();
        when(orders.findById(1L)).thenReturn(Optional.of(paid));
        saga.rollback(canceled);
        org.assertj.core.api.Assertions.assertThat(cancelForPaidCount()).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(paid.getOrderStatus())
                .as("결제된 주문을 접지 않는다 — 접으면 매출에서 조용히 빠진다").isEqualTo(OrderStatus.DISPATCHED);

        when(orders.findById(1L)).thenReturn(Optional.of(
                Order.builder().orderId(1L).customerId(7L).orderStatus(OrderStatus.CANCELED).build()));
        saga.rollback(canceled);
        org.assertj.core.api.Assertions.assertThat(cancelForPaidCount()).as("이미 접힌 주문의 재전달은 정상").isEqualTo(1);

        when(orders.findById(1L)).thenReturn(Optional.empty());
        saga.rollback(canceled);
        org.assertj.core.api.Assertions.assertThat(cancelForPaidCount()).as("없는 주문").isEqualTo(1);

        verify(couponRollback, never()).publish(any());
        verify(stockHold, never()).releaseAfterCommit(any());
    }
}
