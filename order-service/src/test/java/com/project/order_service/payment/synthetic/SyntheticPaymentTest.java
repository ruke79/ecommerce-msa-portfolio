package com.project.order_service.payment.synthetic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import tools.jackson.databind.json.JsonMapper;
import com.project.common.constants.OrderStatus;
import com.project.common.constants.PaymentProvider;
import com.project.common.constants.PaymentType;
import com.project.common.message.dto.request.PaymentRequest;
import com.project.common.outbox.OutboxStatus;
import com.project.order_service.domain.exception.OrderDomainException;
import com.project.order_service.ledger.LedgerAccounts;
import com.project.order_service.ledger.RecordingLedger;
import com.project.order_service.model.Order;
import com.project.order_service.model.OrderProduct;
import com.project.order_service.outbox.PaymentOutboxHelper;
import com.project.order_service.payment.PaymentCurrencyPolicy;
import com.project.order_service.payment.PaymentGateway;
import com.project.order_service.payment.PaymentGateways;
import com.project.order_service.payment.PaymentVerificationException;
import com.project.order_service.payment.RefundResult;
import com.project.order_service.payment.VerifiedPayment;
import com.project.order_service.repository.jpa.OrderAddressRepository;
import com.project.order_service.repository.jpa.OrderRepository;
import com.project.order_service.service.OrderDataService;

/**
 * 합성 고객 여정의 결제(docs/133 §5-2) — 늘 성공하는 게이트웨이가 <b>합성 주문에만</b> 붙는다.
 * [JA] 合成顧客の旅の決済 — 常に成功するゲートウェイは<b>合成注文にだけ</b>付く。
 */
@DisplayName("합성 결제 SYNTHETIC — 합성 주문에만 · 합성 주문은 이것만")
class SyntheticPaymentTest {

    private static final String TRACKING_ID = "trk-syn-1";
    private static final String REF = "synthetic-" + TRACKING_ID;

    private OrderRepository orderRepository;
    private PaymentOutboxHelper outboxHelper;
    private RecordingLedger ledger;
    private final List<String> stripeVerified = new ArrayList<>();
    private Order order;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        outboxHelper = mock(PaymentOutboxHelper.class);
        ledger = new RecordingLedger();
        order = Order.builder().orderId(1L).trackingId(TRACKING_ID).customerId(9001L)
                .total(new BigDecimal("95.00")).totalBeforeDiscount(new BigDecimal("95.00"))
                .orderStatus(OrderStatus.NOT_PROCESSED).paymentMethod("synthetic").build();
        order.setCurrency("USD");
        order.setChargedAmount(new BigDecimal("95.00"));
        order.setSynthetic(true);
        when(orderRepository.findByTrackingId(TRACKING_ID)).thenReturn(Optional.of(order));
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(i -> i.getArgument(0));
    }

    private OrderDataService service(boolean enabled) {
        PaymentGateway stripe = new PaymentGateway() {
            @Override
            public PaymentProvider provider() {
                return PaymentProvider.STRIPE;
            }

            @Override
            public VerifiedPayment verify(String providerPaymentId) {
                stripeVerified.add(providerPaymentId);
                return new VerifiedPayment(PaymentProvider.STRIPE, providerPaymentId, true, "paid",
                        new BigDecimal("95.00"), "USD", TRACKING_ID);
            }
        };
        PaymentCurrencyPolicy policy = new PaymentCurrencyPolicy();
        policy.setBaseCurrency("USD");
        OrderDataService s = new OrderDataService(orderRepository, com.project.common.json.PlainJson.MAPPER, mock(OrderAddressRepository.class),
                outboxHelper, new PaymentGateways(List.of(stripe, new SyntheticPaymentGateway(enabled))), policy);
        s.setLedger(ledger);
        return s;
    }

    @Test
    @DisplayName("🔴 합성 주문의 합성 결제는 진짜 결제와 같은 길로 기록된다 — 참조 · 원장 · pay-service 로 가는 요청(제공자 · 수단 SYNTHETIC)")
    void syntheticOrderIsPaidThroughTheCommonPath() {
        service(true).recordPayment(TRACKING_ID, PaymentProvider.SYNTHETIC, REF, 9001L);

        assertThat(order.getPaymentProvider()).isEqualTo(PaymentProvider.SYNTHETIC);
        assertThat(order.getProviderPaymentId()).isEqualTo(REF);
        assertThat(ledger.calls).containsExactly("paid:1");
        ArgumentCaptor<PaymentRequest> sent = ArgumentCaptor.forClass(PaymentRequest.class);
        verify(outboxHelper).savePaymentOutbox(sent.capture(), any(OutboxStatus.class));
        assertThat(sent.getValue().getPaymentProvider()).isEqualTo(PaymentProvider.SYNTHETIC);
        assertThat(sent.getValue().getPaymentType()).isEqualTo(PaymentType.SYNTHETIC);
        assertThat(sent.getValue().getAmounts()).isEqualByComparingTo("95.00");
    }

    @Test
    @DisplayName("🔴 진짜 주문에는 합성 결제가 붙지 않는다 — 붙으면 돈 없이 주문이 결제된다")
    void realOrderCannotBePaidWithTheSyntheticGateway() {
        order.setSynthetic(false);

        assertThatThrownBy(() -> service(true).recordPayment(TRACKING_ID, PaymentProvider.SYNTHETIC, REF, 9001L))
                .isInstanceOf(PaymentVerificationException.class)
                .hasMessage(SyntheticPayments.UNSUPPORTED_MESSAGE);

        assertThat(order.getProviderPaymentId()).isNull();
        assertThat(ledger.calls).isEmpty();
        verify(outboxHelper, never()).savePaymentOutbox(any(), any());
    }

    @Test
    @DisplayName("🔴 합성 주문에는 진짜 제공자의 결제가 붙지 않는다 — 제공자를 부르지도 않는다")
    void syntheticOrderCannotBePaidWithARealProvider() {
        assertThatThrownBy(() -> service(true).recordPayment(TRACKING_ID, PaymentProvider.STRIPE, "cs_1", 9001L))
                .isInstanceOf(PaymentVerificationException.class)
                .hasMessage(SyntheticPayments.UNSUPPORTED_MESSAGE);

        assertThat(stripeVerified).as("바깥 호출이 여정에 섞이지 않는다").isEmpty();
        assertThat(order.getProviderPaymentId()).isNull();
        verify(outboxHelper, never()).savePaymentOutbox(any(), any());
    }

    @Test
    @DisplayName("진짜 주문의 진짜 결제는 그대로다(반대 방향 — 규칙이 진짜 결제를 막지 않는다)")
    void realOrderWithARealProviderStillWorks() {
        order.setSynthetic(false);

        service(true).recordPayment(TRACKING_ID, PaymentProvider.STRIPE, "cs_1", 9001L);

        assertThat(order.getPaymentProvider()).isEqualTo(PaymentProvider.STRIPE);
        assertThat(stripeVerified).containsExactly("cs_1");
    }

    @Test
    @DisplayName("🔴 스위치(SYNTHETIC_JOURNEY_ENABLED)가 꺼져 있으면 합성 주문도 결제되지 않는다 — 꺼진 뒤에 남은 토큰으로 여정을 잇지 못한다")
    void switchOffRejectsTheSyntheticPayment() {
        assertThatThrownBy(() -> service(false).recordPayment(TRACKING_ID, PaymentProvider.SYNTHETIC, REF, 9001L))
                .isInstanceOf(PaymentVerificationException.class);

        assertThat(order.getProviderPaymentId()).isNull();
        verify(outboxHelper, never()).savePaymentOutbox(any(), any());
    }

    @Test
    @DisplayName("🔴 다른 주문의 합성 결제 참조는 붙지 않는다 · 합성 참조 모양이 아니면 확인을 거절한다")
    void referenceIsBoundToItsOrder() {
        assertThatThrownBy(() -> service(true).recordPayment(TRACKING_ID, PaymentProvider.SYNTHETIC, "synthetic-trk-other", 9001L))
                .isInstanceOf(PaymentVerificationException.class)
                .hasMessage(OrderDataService.FOREIGN_PAYMENT_MESSAGE);
        assertThat(order.getProviderPaymentId()).isNull();

        SyntheticPaymentGateway gateway = new SyntheticPaymentGateway(true);
        assertThat(gateway.verify(REF).orderReference()).isEqualTo(TRACKING_ID);
        assertThat(gateway.verify(REF).completed()).isTrue();
        assertThat(gateway.verify(REF).amount()).as("대조할 바깥 금액이 없다").isNull();
        for (String bad : new String[] { "cs_test_1", "synthetic-", "", null }) {
            assertThatThrownBy(() -> gateway.verify(bad)).as(String.valueOf(bad)).isInstanceOf(PaymentVerificationException.class);
        }
        assertThat(SyntheticPayments.referenceFor(TRACKING_ID)).isEqualTo(REF);
    }

    @Test
    @DisplayName("남의 합성 주문에는 결제를 붙일 수 없다 — 없는 주문과 같은 답")
    void anotherCustomersOrderIsNotFound() {
        assertThatThrownBy(() -> service(true).recordPayment(TRACKING_ID, PaymentProvider.SYNTHETIC, REF, 9002L))
                .isInstanceOf(PaymentVerificationException.class)
                .hasMessageContaining("주문을 찾을 수 없습니다");
        assertThat(order.getProviderPaymentId()).isNull();
    }

    @Test
    @DisplayName("🔴 합성 손님이 스스로 환불한다 — 카드 결제 손님과 같은 길(무통장처럼 막히지 않는다), 환불액은 서버가 정한 값 그대로")
    void customerRefundsASyntheticOrderLikeACardOrder() {
        order.setOrderStatus(OrderStatus.PAID);
        order.setPaymentProvider(PaymentProvider.SYNTHETIC);
        order.setProviderPaymentId(REF);
        order.setOrderedProducts(new ArrayList<>(List.of(OrderProduct.builder().orderProductId(11L).productId(10L).qty(1)
                .size("M").colorId(5L).price(new BigDecimal("95.00")).order(order).build())));

        Order refunded = service(true).refundOrder(TRACKING_ID, 9001L, false, "journey");

        assertThat(refunded.getOrderStatus()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(refunded.getRefundedAmount()).isEqualByComparingTo("95.00");
        assertThat(ledger.calls).containsExactly("refunded:1:95");

        RefundResult a = new SyntheticPaymentGateway(true).refund(REF, new BigDecimal("10"), "USD", "r", "key-a");
        RefundResult b = new SyntheticPaymentGateway(true).refund(REF, new BigDecimal("10"), "USD", "r", "key-b");
        assertThat(a.accepted()).isTrue();
        assertThat(a.amount()).isEqualByComparingTo("10");
        assertThat(a.currency()).isEqualTo("USD");
        assertThat(a.refundId()).as("부분 환불마다 참조가 다르다(환불 참조는 유니크)").isNotEqualTo(b.refundId());
    }

    @Test
    @DisplayName("🔴 합성 주문은 무통장 입금 안내 · 입금 확인을 받지 않는다 — 관리자의 확인이 여정에 섞이지 않는다")
    void syntheticOrderCannotUseBankTransfer() {
        order.setPaymentMethod("cash");

        assertThatThrownBy(() -> service(true).startBankTransfer(TRACKING_ID, 9001L, "홍길동", 24))
                .isInstanceOf(PaymentVerificationException.class).hasMessage(SyntheticPayments.UNSUPPORTED_MESSAGE);
        order.setOrderStatus(OrderStatus.UNPAID);
        assertThatThrownBy(() -> service(true).confirmDeposit(TRACKING_ID, "dep-1"))
                .isInstanceOf(PaymentVerificationException.class).hasMessage(SyntheticPayments.UNSUPPORTED_MESSAGE);

        assertThat(order.getProviderPaymentId()).isNull();
        assertThat(ledger.calls).isEmpty();

        // 반대 방향 — 진짜 주문의 무통장 입금은 그대로다 ／ [JA] 逆方向 — 本物の注文の銀行振込はそのまま
        order.setSynthetic(false);
        order.setOrderStatus(OrderStatus.NOT_PROCESSED);
        assertThatCode(() -> service(true).startBankTransfer(TRACKING_ID, 9001L, "홍길동", 24)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("🔴 주문을 만들 때 — 합성 손님은 합성 결제만 · 진짜 손님은 합성 결제를 고를 수 없다")
    void methodMustMatchTheCaller() {
        assertThatCode(() -> SyntheticPayments.requireMatchingMethod("synthetic", true)).doesNotThrowAnyException();
        assertThatCode(() -> SyntheticPayments.requireMatchingMethod("SYNTHETIC", true)).doesNotThrowAnyException();
        assertThatCode(() -> SyntheticPayments.requireMatchingMethod("paypal", false)).doesNotThrowAnyException();
        assertThatCode(() -> SyntheticPayments.requireMatchingMethod(null, false)).doesNotThrowAnyException();
        for (String real : new String[] { "paypal", "cash", "stripe", "portone", null, "" }) {
            assertThatThrownBy(() -> SyntheticPayments.requireMatchingMethod(real, true)).as("합성 손님 + " + real)
                    .isInstanceOf(OrderDomainException.class).hasMessage(SyntheticPayments.UNSUPPORTED_MESSAGE);
        }
        assertThatThrownBy(() -> SyntheticPayments.requireMatchingMethod("synthetic", false))
                .isInstanceOf(OrderDomainException.class).hasMessage(SyntheticPayments.UNSUPPORTED_MESSAGE);
    }

    @Test
    @DisplayName("원장의 돈 들어온 곳은 제공자별 PG 미수금 1100-SYNTHETIC — 정산 대사에서 이 계정만 빼면 된다")
    void ledgerCashAccount() {
        assertThat(LedgerAccounts.cash(PaymentProvider.SYNTHETIC)).isEqualTo("1100-SYNTHETIC");
        assertThat(PaymentProvider.from("synthetic")).isEqualTo(PaymentProvider.SYNTHETIC);
    }
}
