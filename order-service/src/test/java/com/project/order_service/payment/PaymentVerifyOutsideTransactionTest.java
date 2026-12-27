package com.project.order_service.payment;

import static org.assertj.core.api.Assertions.assertThat;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;

import tools.jackson.databind.json.JsonMapper;
import com.project.common.constants.OrderStatus;
import com.project.common.constants.PaymentProvider;
import com.project.common.outbox.OutboxStatus;
import com.project.order_service.model.Order;
import com.project.order_service.outbox.PaymentOutboxHelper;
import com.project.order_service.repository.jpa.OrderAddressRepository;
import com.project.order_service.repository.jpa.OrderRepository;
import com.project.order_service.service.OrderCacheService;
import com.project.order_service.service.OrderDataService;

/**
 * 결제사 조회(verify — HTTP)는 트랜잭션 밖, 기록만 짧은 트랜잭션 — 2026-12-07 실습 결제 부하(docs/109 §6).
 *
 * <p>예전에는 recordPayment 전체가 트랜잭션이라 주문 행을 잠근 채 결제사를 불렀다. 모의 PG 가 조회의 25% 를 1 ~ 7초로 늦추자
 * order 의 풀 5 가 그 대기로 모두 묶여(대기 22 ~ 24) 결제와 무관한 주문 생성 44% 가 실패했다.
 * [JA] 決済会社への照会はトランザクション外、記録だけ短いトランザクション。以前は行をロックしたまま照会し、PG 遅延でプールが埋まった。
 */
class PaymentVerifyOutsideTransactionTest {

    private static final String TRACKING_ID = "track-1";
    private static final String REF = "cs_mock_1";

    /** 트랜잭션이 열려 있는지 기록하는 가짜 관리자 — TransactionTemplate 이 부른다. */
    // [JA] トランザクションが開いているかを記録する偽のマネージャー — TransactionTemplate が呼ぶ。
    static final class RecordingTxManager implements PlatformTransactionManager {
        boolean active;
        int begun;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            active = true;
            begun++;
            return new SimpleTransactionStatus(true);
        }

        @Override
        public void commit(TransactionStatus status) {
            active = false;
        }

        @Override
        public void rollback(TransactionStatus status) {
            active = false;
        }
    }

    private OrderRepository orderRepository;
    private PaymentOutboxHelper outboxHelper;
    private RecordingTxManager tx;
    private final List<Boolean> verifyInTx = new ArrayList<>();
    private final List<Boolean> outboxInTx = new ArrayList<>();
    private Runnable duringVerify = () -> { };
    private Order order;
    private OrderDataService service;

    @BeforeEach
    void setUp() {
        orderRepository = mock(OrderRepository.class);
        outboxHelper = mock(PaymentOutboxHelper.class);
        tx = new RecordingTxManager();
        order = Order.builder().orderId(1L).trackingId(TRACKING_ID).customerId(7L)
                .total(new BigDecimal("10.00")).orderStatus(OrderStatus.NOT_PROCESSED).build();
        // 대조 기준은 주문에 저장된 청구(통화 · 금액) — Stripe 는 JPY 로 청구했다
        // [JA] 照合の基準は注文に保存された請求(通貨 · 金額) — Stripe は JPY で請求した
        order.setCurrency("JPY");
        order.setChargedAmount(new BigDecimal("1500"));
        when(orderRepository.findByTrackingId(TRACKING_ID)).thenReturn(Optional.of(order));
        when(orderRepository.saveAndFlush(any(Order.class))).thenAnswer(i -> i.getArgument(0));
        org.mockito.Mockito.doAnswer(i -> {
            outboxInTx.add(tx.active);
            return null;
        }).when(outboxHelper).savePaymentOutbox(any(), any(OutboxStatus.class));

        PaymentGateway stripe = new PaymentGateway() {
            @Override
            public PaymentProvider provider() {
                return PaymentProvider.STRIPE;
            }

            @Override
            public VerifiedPayment verify(String providerPaymentId) {
                verifyInTx.add(tx.active);
                duringVerify.run();
                return new VerifiedPayment(PaymentProvider.STRIPE, providerPaymentId, true, "paid",
                        new BigDecimal("1500"), "JPY", TRACKING_ID);
            }
        };
        service = new OrderDataService(orderRepository, com.project.common.json.PlainJson.MAPPER, mock(OrderAddressRepository.class), outboxHelper,
                new PaymentGateways(List.of(stripe)), PaypalPaymentVerificationTest.testPolicy());
        service.setTransactionManager(tx);
    }

    @Test
    @DisplayName("🔴 결제사 조회는 트랜잭션 밖 · 아웃박스 기록은 트랜잭션 안 — 조회가 느려도 DB 커넥션을 쥐지 않는다")
    void verifyRunsOutsideTheTransaction() {
        service.recordPayment(TRACKING_ID, PaymentProvider.STRIPE, REF, 7L);

        assertThat(verifyInTx).containsExactly(false);
        assertThat(outboxInTx).containsExactly(true);
        assertThat(tx.begun).as("짧은 읽기 하나 + 기록 하나").isEqualTo(2);
        assertThat(order.getProviderPaymentId()).isEqualTo(REF);
    }

    @Test
    @DisplayName("이미 붙은 결제의 재전송(복귀 · 웹훅 겹침)은 결제사를 부르지 않고 기록 트랜잭션도 열지 않는다")
    void alreadyRecordedSkipsTheProvider() {
        order.setPaymentProvider(PaymentProvider.STRIPE);
        order.setProviderPaymentId(REF);

        service.recordPayment(TRACKING_ID, PaymentProvider.STRIPE, REF, 7L);

        assertThat(verifyInTx).isEmpty();
        assertThat(tx.begun).as("짧은 읽기 하나뿐 — 기록 트랜잭션은 열지 않는다").isEqualTo(1);
        verify(outboxHelper, never()).savePaymentOutbox(any(), any());
    }

    @Test
    @DisplayName("🔴 조회하는 사이 다른 요청이 같은 결제를 붙였으면 트랜잭션 안에서 다시 보고 멱등하게 끝낸다 — 아웃박스 한 번도 없음")
    void recordedWhileVerifyingIsIdempotent() {
        duringVerify = () -> {
            order.setPaymentProvider(PaymentProvider.STRIPE);
            order.setProviderPaymentId(REF);
        };

        service.recordPayment(TRACKING_ID, PaymentProvider.STRIPE, REF, 7L);

        verify(outboxHelper, never()).savePaymentOutbox(any(), any());
    }

    @Test
    @DisplayName("🔴 조회하는 사이 주문이 취소됐으면 트랜잭션 안에서 다시 보고 거절한다(수동 환불) — 아웃박스 없음")
    void canceledWhileVerifyingIsRejected() {
        duringVerify = () -> order.setOrderStatus(OrderStatus.CANCELED);

        assertThatThrownBy(() -> service.recordPayment(TRACKING_ID, PaymentProvider.STRIPE, REF, 7L))
                .isInstanceOf(PaymentVerificationException.class).hasMessageContaining("취소된 주문");
        verify(outboxHelper, never()).savePaymentOutbox(any(), any());
    }

    @Test
    @DisplayName("🔴 바깥 두 층(OrderCacheService · OrderDataService)의 recordPayment 는 트랜잭션을 열지 않는다(NOT_SUPPORTED)")
    void outerLayersDoNotOpenATransaction() throws NoSuchMethodException {
        for (Class<?> c : List.of(OrderCacheService.class, OrderDataService.class)) {
            Transactional t = c.getMethod("recordPayment", String.class, PaymentProvider.class, String.class, Long.class)
                    .getAnnotation(Transactional.class);
            assertThat(t).as(c.getSimpleName()).isNotNull();
            assertThat(t.propagation()).as(c.getSimpleName()).isEqualTo(Propagation.NOT_SUPPORTED);
        }
    }
}
