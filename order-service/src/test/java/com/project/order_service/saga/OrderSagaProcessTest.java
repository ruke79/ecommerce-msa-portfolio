package com.project.order_service.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.constants.OrderStatus;
import com.project.common.message.dto.response.PaymentResponse;
import com.project.order_service.model.Order;
import com.project.order_service.model.OrderProduct;
import com.project.order_service.ports.output.message.publisher.CartRollbackKafkaPublisher;
import com.project.order_service.ports.output.message.publisher.CouponRollbackKafkaPublisher;
import com.project.order_service.repository.jpa.OrderProductRepository;
import com.project.order_service.repository.jpa.OrderRepository;

/**
 * 결제 응답 → PAID. 카드는 NOT_PROCESSED 에서, 무통장입금은 UNPAID(입금 대기)에서 —
 * 둘 다 같은 길로 재고가 나가고 장바구니가 비워진다(docs/49 §11).
 *
 * <p>[JA] 決済応答 → PAID。カードは NOT_PROCESSED から、銀行振込は UNPAID(入金待ち)から —
 * どちらも同じ道で在庫が出ていき、カートが空になる(docs/49 §11)。
 */
@DisplayName("결제 응답 처리")
class OrderSagaProcessTest {

    private OrderRepository orderRepository;
    private com.project.order_service.outbox.PaymentOutboxHelper outbox;
    private OrderSaga saga;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        OrderProductRepository orderProductRepository = mock(OrderProductRepository.class);
        outbox = mock(com.project.order_service.outbox.PaymentOutboxHelper.class);
        saga = new OrderSaga(orderRepository, orderProductRepository, outbox, mock(CouponRollbackKafkaPublisher.class), mock(CartRollbackKafkaPublisher.class));
        when(orderRepository.save(any(Order.class))).thenAnswer(i -> i.getArgument(0));
        when(orderProductRepository.findByOrder_OrderId(1L)).thenReturn(Optional.of(List.of(
                OrderProduct.builder().orderProductId(101L).productId(10L).qty(2).size("M").colorId(5L).build())));
    }

    private PaymentResponse response() {
        return PaymentResponse.builder().orderId(1L).build();
    }

    @Test
    @DisplayName("입금 대기(UNPAID) 주문도 결제 응답으로 PAID 가 되고 재고가 나간다")
    void unpaidBecomesPaid() {
        Order order = Order.builder().orderId(1L).customerId(7L).orderStatus(OrderStatus.UNPAID).build();
        when(orderRepository.findByOrderIdAndOrderStatusIn(eq(1L), eq(OrderSaga.AWAITING_PAYMENT)))
                .thenReturn(Optional.of(order));

        saga.process(response());

        assertThat(order.getOrderStatus()).isEqualTo(OrderStatus.PAID);
        // 🔴 결제 시각도 남는다 — 예전에는 무통장입금 수동 확인에서만 채워졌다.
        // [JA] 🔴 決済時刻も残る — 以前は銀行振込の手動確認でしか埋まらなかった。
        assertThat(order.getPaidCreatedAt()).isNotNull();
        // 키는 메시지 키 — CDC 릴레이(EventRouter)가 aggregate_id 를 키로 쓴다: 재고는 eventId, 장바구니는 사용자 id
        // [JA] キーはメッセージキー — CDC リレー(EventRouter)が aggregate_id をキーに使う: 在庫は eventId、
        //      カートはユーザー id
        verify(outbox).saveEventOutbox(eq(com.project.order_service.outbox.PaymentOutboxHelper.PRODUCT_UPDATE_EVENT), eq("order-1"), any());
        org.mockito.ArgumentCaptor<Object> cart = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(outbox).saveEventOutbox(eq(com.project.order_service.outbox.PaymentOutboxHelper.CART_EMPTY_EVENT), eq("7"), cart.capture());
        // 🔴 주문 id 를 싣는다 — cart 가 같은 주문의 재전달을 거른다(cart-empty-<orderId>)
        // [JA] 🔴 注文 id を載せる — cart が同じ注文の再配信を除外する(cart-empty-<orderId>)
        assertThat(((com.project.common.message.dto.request.CartEmptyRequest) cart.getValue()).getOrderId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("이미 결제된 주문에 응답이 또 오면 아무것도 하지 않는다")
    void alreadyPaidIsIgnored() {
        when(orderRepository.findByOrderIdAndOrderStatusIn(eq(1L), any())).thenReturn(Optional.empty());

        saga.process(response());

        verify(outbox, never()).saveEventOutbox(any(), any(), any());
        
    }

    @Test
    @DisplayName("🔴 결제됐다가 환불 · 취소된 주문에 결제 완료가 또 오면 재전달이다 — 세지 않는다(거짓 critical 경보)")
    void redeliveredCompletedAfterRefundIsNotCounted() {
        when(orderRepository.findByOrderIdAndOrderStatusIn(eq(1L), any())).thenReturn(Optional.empty());
        PaymentResponse completed = PaymentResponse.builder().orderId(1L).paymentId(9L)
                .paymentStatus(com.project.common.constants.PaymentStatus.COMPLETED).build();

        for (OrderStatus after : List.of(OrderStatus.REFUNDED, OrderStatus.CANCELED)) {
            // 이 결제를 이미 받았다(결제 시각이 있다) — 그 뒤 환불 · 취소됐다
            // [JA] この決済は既に受けている(決済時刻がある) — その後に返金 · 取消された
            Order paidThenGone = Order.builder().orderId(1L).customerId(7L).orderStatus(after)
                    .paidCreatedAt(java.time.LocalDateTime.now().minusDays(1)).build();
            when(orderRepository.findById(1L)).thenReturn(Optional.of(paidThenGone));

            saga.process(completed);

            assertThat(inactiveCount()).as("결제를 받은 적이 있는 주문(" + after + ")의 재전달").isZero();
            assertThat(paidThenGone.getOrderStatus()).isEqualTo(after);
        }
        // 대조 — 결제를 받은 적이 없는 취소 주문은 여전히 센다(돈만 나갔다)
        // [JA] 対照 — 決済を受けたことのない取消注文は今も数える(お金だけが出た)
        when(orderRepository.findById(1L)).thenReturn(Optional.of(
                Order.builder().orderId(1L).customerId(7L).orderStatus(OrderStatus.CANCELED).build()));
        saga.process(completed);
        assertThat(inactiveCount()).isEqualTo(1);
        verify(outbox, never()).saveEventOutbox(any(), any(), any());
    }

    @Test
    @DisplayName("결제 응답을 기다리는 상태는 둘뿐이다")
    void awaitingStatuses() {
        assertThat(OrderSaga.AWAITING_PAYMENT).containsExactly(OrderStatus.NOT_PROCESSED, OrderStatus.UNPAID);
    }

    private double inactiveCount() {
        var c = ((io.micrometer.core.instrument.MeterRegistry) org.springframework.test.util.ReflectionTestUtils.getField(saga, "meters"))
                .find(OrderSaga.PAYMENT_FOR_INACTIVE_METRIC).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    @DisplayName("🔴 결제 완료가 취소된 주문 · 없는 주문에 도착하면 세고(경보) 주문은 건드리지 않는다 — 이미 결제된 주문의 재전달은 세지 않는다(5단계 12)")
    void completedForInactiveOrderIsCounted() {
        when(orderRepository.findByOrderIdAndOrderStatusIn(eq(1L), any())).thenReturn(Optional.empty());
        PaymentResponse completed = PaymentResponse.builder().orderId(1L).paymentId(9L)
                .paymentStatus(com.project.common.constants.PaymentStatus.COMPLETED).build();

        Order canceled = Order.builder().orderId(1L).customerId(7L).orderStatus(OrderStatus.CANCELED).build();
        when(orderRepository.findById(1L)).thenReturn(Optional.of(canceled));
        saga.process(completed);
        assertThat(inactiveCount()).isEqualTo(1);
        assertThat(canceled.getOrderStatus()).as("취소된 주문을 되살리지 않는다").isEqualTo(OrderStatus.CANCELED);

        when(orderRepository.findById(1L)).thenReturn(Optional.empty());
        saga.process(completed);
        assertThat(inactiveCount()).as("없는 주문").isEqualTo(2);

        when(orderRepository.findById(1L)).thenReturn(Optional.of(
                Order.builder().orderId(1L).customerId(7L).orderStatus(OrderStatus.PAID).build()));
        saga.process(completed);
        assertThat(inactiveCount()).as("이미 결제된 주문의 재전달은 정상").isEqualTo(2);
        verify(outbox, never()).saveEventOutbox(any(), any(), any());
    }
}
