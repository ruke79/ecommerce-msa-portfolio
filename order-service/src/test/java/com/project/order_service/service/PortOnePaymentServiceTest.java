package com.project.order_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;
import com.project.common.constants.OrderStatus;
import com.project.common.constants.PaymentProvider;
import com.project.order_service.model.Order;
import com.project.order_service.payment.PaymentVerificationException;
import com.project.order_service.payment.VerifiedPayment;
import com.project.order_service.payment.portone.PortOneGateway;
import com.project.order_service.payment.portone.PortOneV2WebhookVerifier;
import com.project.order_service.payment.portone.VirtualAccount;

/**
 * 포트원 웹훅·복귀 — 결제 완료와 <b>가상계좌 발급</b>을 가른다 (docs/49 §11).
 *
 * <p>어느 쪽인지는 본문이 아니라 <b>포트원 조회</b>가 말한다. 발급이면 계좌를 주문에 붙이고
 * (입금 대기), 완료면 결제를 붙인다 — 가상계좌 입금의 완료 웹훅이 곧 "입금 확인" 이다.
 *
 * <p>[JA] PortOne の Webhook・復帰 — 決済完了と<b>仮想口座発行</b>を分ける(docs/49 §11)。
 *
 * <p>どちらかは本文ではなく<b>PortOne 照会</b>が言う。発行なら口座を注文に付け(入金待ち)、完了なら決済を付ける —
 * 仮想口座入金の完了 Webhook がそのまま「入金確認」である。
 */
@DisplayName("포트원 가상계좌")
class PortOnePaymentServiceTest {

    private OrderCacheService cached;
    private OrderDataService data;
    private PortOneGateway gateway;
    private BankTransferService bankTransfer;
    private PortOneV2WebhookVerifier verifier;
    private PortOnePaymentService service;

    private static final VirtualAccount VA = new VirtualAccount("KOOKMIN", "123-45-6789", "예시상점",
            LocalDateTime.now().plusDays(2), new BigDecimal("80973"), "KRW");

    @BeforeEach
    void setUp() {
        cached = mock(OrderCacheService.class);
        data = mock(OrderDataService.class);
        gateway = mock(PortOneGateway.class);
        bankTransfer = mock(BankTransferService.class);
        verifier = mock(PortOneV2WebhookVerifier.class);
        service = new PortOnePaymentService(cached, data, gateway, verifier, com.project.common.json.PlainJson.MAPPER, bankTransfer);

        Order order = Order.builder().orderId(1L).trackingId("track-1").customerId(7L)
                .orderStatus(OrderStatus.NOT_PROCESSED).paymentMethod("portone").build();
        when(data.getOrderByTrackingId("track-1")).thenReturn(order);
        when(gateway.trackingIdOf("pay-1")).thenReturn("track-1");
    }

    private void portOneSays(String status, boolean completed, Optional<VirtualAccount> va) {
        when(gateway.verify("pay-1")).thenReturn(new VerifiedPayment(PaymentProvider.PORTONE, "pay-1",
                completed, status, new BigDecimal("80973"), "KRW"));
        when(gateway.virtualAccountOf("pay-1")).thenReturn(va);
    }

    // ---------------------------------------------------------------- 웹훅
    // [JA] Webhook

    @Test
    @DisplayName("발급 웹훅: 포트원이 '발급됨' 이라고 하면 계좌를 주문에 붙인다 — 결제는 붙이지 않는다")
    void issuedWebhookRegistersAccount() {
        when(gateway.paidPaymentRefOf(any())).thenReturn(Optional.empty());
        when(gateway.issuedPaymentRefOf(any())).thenReturn(Optional.of("pay-1"));
        portOneSays("VIRTUAL_ACCOUNT_ISSUED", false, Optional.of(VA));

        service.handleWebhook("{\"type\":\"Transaction.VirtualAccountIssued\",\"data\":{\"paymentId\":\"pay-1\"}}",
                null, null, null);

        verify(bankTransfer).registerVirtualAccount(eq("track-1"), eq("pay-1"), eq(VA), isNull());
        verify(cached, never()).recordPayment(any(), any(), any(), any());
    }

    /** 🔴 가상계좌 입금의 완료 웹훅이 곧 입금 확인이다 — 관리자 손을 거치지 않는다. */
    // [JA] 🔴 仮想口座入金の完了 Webhook がそのまま入金確認である — 管理者の手を経ない。
    @Test
    @DisplayName("🔴 완료 웹훅: 결제를 붙인다 — 가상계좌 입금이면 이것이 입금 확인이다")
    void paidWebhookRecordsPayment() {
        when(gateway.paidPaymentRefOf(any())).thenReturn(Optional.of("pay-1"));
        portOneSays("PAID", true, Optional.empty());

        service.handleWebhook("{\"type\":\"Transaction.Paid\",\"data\":{\"paymentId\":\"pay-1\"}}", null, null, null);

        verify(cached).recordPayment("track-1", PaymentProvider.PORTONE, "pay-1", 7L);
        verify(bankTransfer, never()).registerVirtualAccount(any(), any(), any(), any());
    }

    /** 🔒 본문이 "발급됐다" 고 해도 포트원이 아니라고 하면 아무것도 붙지 않는다. */
    // [JA] 🔒 本文が「発行された」と言っても PortOne が違うと言えば何も付かない。
    @Test
    @DisplayName("🔒 본문은 단서일 뿐 — 포트원 조회가 발급도 완료도 아니라면 무시")
    void bodyIsOnlyAHint() {
        when(gateway.paidPaymentRefOf(any())).thenReturn(Optional.empty());
        when(gateway.issuedPaymentRefOf(any())).thenReturn(Optional.of("pay-1"));
        portOneSays("FAILED", false, Optional.empty());

        service.handleWebhook("{\"type\":\"Transaction.VirtualAccountIssued\",\"data\":{\"paymentId\":\"pay-1\"}}",
                null, null, null);

        verify(bankTransfer, never()).registerVirtualAccount(any(), any(), any(), any());
        verify(cached, never()).recordPayment(any(), any(), any(), any());
    }

    @Test
    @DisplayName("관계없는 알림(취소·실패)은 200 으로 끝난다")
    void unrelatedIsIgnored() {
        when(gateway.paidPaymentRefOf(any())).thenReturn(Optional.empty());
        when(gateway.issuedPaymentRefOf(any())).thenReturn(Optional.empty());

        service.handleWebhook("{\"type\":\"Transaction.Cancelled\",\"data\":{\"paymentId\":\"pay-1\"}}", null, null, null);

        verify(gateway, never()).verify(any());
    }

    /** 🔒 웹훅은 인증 없이 열린 경로다 — 서명이 틀리면 포트원에 묻지도, 주문을 찾지도 않는다(보안 감사 D9). */
    // [JA] 🔒 Webhook は認証なしで開いた経路である — 署名が違えば PortOne に問い合わせも注文の検索もしない。
    @Test
    @DisplayName("🔒 서명이 틀리면 본문을 읽지 않고 끝난다")
    void badSignatureStopsBeforeTheBody() {
        String body = "{\"type\":\"Transaction.Paid\",\"data\":{\"paymentId\":\"pay-1\"}}";
        org.mockito.Mockito.doThrow(new PaymentVerificationException("서명 불일치"))
                .when(verifier).verify(body, "id", "1", "v1,x");

        assertThatThrownBy(() -> service.handleWebhook(body, "id", "1", "v1,x"))
                .isInstanceOf(PaymentVerificationException.class);

        org.mockito.Mockito.verifyNoInteractions(gateway, cached, data, bankTransfer);
    }

    // ---------------------------------------------------------------- 브라우저 복귀
    // [JA] ブラウザ復帰

    @Test
    @DisplayName("복귀: 가상계좌가 발급된 것이면 계좌를 붙이고 VIRTUAL_ACCOUNT_ISSUED 를 돌려준다")
    void returnWithVirtualAccount() {
        portOneSays("VIRTUAL_ACCOUNT_ISSUED", false, Optional.of(VA));

        PortOnePaymentService.Outcome outcome = service.confirmReturn("track-1", "pay-1", 7L);

        assertThat(outcome).isEqualTo(PortOnePaymentService.Outcome.VIRTUAL_ACCOUNT_ISSUED);
        verify(bankTransfer).registerVirtualAccount("track-1", "pay-1", VA, 7L);
        verify(cached, never()).recordPayment(any(), any(), any(), any());
    }

    @Test
    @DisplayName("복귀: 결제가 끝났으면 예전처럼 결제를 붙이고 PAID")
    void returnWithPayment() {
        portOneSays("PAID", true, Optional.empty());

        PortOnePaymentService.Outcome outcome = service.confirmReturn("track-1", "pay-1", 7L);

        assertThat(outcome).isEqualTo(PortOnePaymentService.Outcome.PAID);
        verify(cached).recordPayment("track-1", PaymentProvider.PORTONE, "pay-1", 7L);
    }

    /** 🔒 다른 주문의 가상계좌를 내 주문에 붙일 수 없다 — 포트원이 말하는 주문 참조로 대조. */
    // [JA] 🔒 別の注文の仮想口座を自分の注文に付けることはできない — PortOne が言う注文参照で照合。
    @Test
    @DisplayName("🔒 복귀: 가상계좌가 다른 주문의 것이면 거절")
    void returnWithSomeoneElsesAccount() {
        portOneSays("VIRTUAL_ACCOUNT_ISSUED", false, Optional.of(VA));
        when(gateway.trackingIdOf("pay-1")).thenReturn("track-OTHER");

        assertThatThrownBy(() -> service.confirmReturn("track-1", "pay-1", 7L))
                .isInstanceOf(PaymentVerificationException.class)
                .hasMessageContaining("다른 주문");
        verify(bankTransfer, never()).registerVirtualAccount(any(), any(), any(), any());
    }
}
