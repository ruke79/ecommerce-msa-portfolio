package com.project.order_service.ledger;

import com.project.common.constants.PaymentProvider;

/**
 * 계정 코드(V31 의 {@code orders.ledger_account}, docs/127 §4-1).
 *
 * <p>[JA] 勘定コード(V31、docs/127 §4-1)。
 */
public final class LedgerAccounts {

    /** 무통장 입금 계좌 — 관리자가 확인한 돈. [JA] 銀行振込の口座。 */
    public static final String BANK_TRANSFER_CASH = "1110";
    /** 선수금 — 결제됐지만 배송 완료 전. [JA] 前受金。 */
    public static final String DEFERRED_REVENUE = "2100";
    public static final String MERCHANDISE_REVENUE = "4100";
    public static final String SHIPPING_REVENUE = "4200";
    /** 매출 할인(쿠폰). [JA] 売上割引。 */
    public static final String SALES_DISCOUNT = "4900";
    /** 매출 환입 — 배송 완료 뒤 환불. [JA] 売上戻り。 */
    public static final String SALES_RETURNS = "4950";

    private LedgerAccounts() {
    }

    /** 돈이 들어온 곳 — PG 는 제공자마다 미수금, 무통장 입금은 우리 계좌. [JA] お金の入った所 — PG は提供者ごとの未収金、振込は口座。 */
    public static String cash(PaymentProvider provider) {
        if (provider == null) {
            throw new IllegalArgumentException("결제 제공자가 없는 주문은 분개할 수 없다");
        }
        return provider == PaymentProvider.BANK_TRANSFER ? BANK_TRANSFER_CASH : "1100-" + provider.name();
    }
}
