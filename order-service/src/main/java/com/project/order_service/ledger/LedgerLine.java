package com.project.order_service.ledger;

import java.math.BigDecimal;

/**
 * 분개 한 줄 — 계정 · 차변(D) 또는 대변(C) · 상점 통화 금액(늘 양수). 청구 통화 · 청구액 · 환율은 참고 열이다(균형 검사에 쓰지 않는다).
 *
 * <p>[JA] 仕訳の一行 — 勘定 · 借方(D)か貸方(C) · 店舗通貨の金額(常に正)。請求通貨 · 請求額 · 為替レートは参考列(貸借一致の検査には使わない)。
 */
public record LedgerLine(String account, char side, BigDecimal amount,
        BigDecimal chargedAmount, String chargedCurrency, BigDecimal fxRate) {

    public LedgerLine {
        if (side != 'D' && side != 'C') {
            throw new IllegalArgumentException("side 는 D 또는 C: " + side);
        }
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("금액은 양수: " + account + " " + amount);
        }
    }

    public static LedgerLine debit(String account, BigDecimal amount) {
        return new LedgerLine(account, 'D', amount, null, null, null);
    }

    public static LedgerLine credit(String account, BigDecimal amount) {
        return new LedgerLine(account, 'C', amount, null, null, null);
    }

    /** 청구 통화의 참고 값을 붙인다. [JA] 請求通貨の参考値を付ける。 */
    public LedgerLine charged(BigDecimal chargedAmount, String chargedCurrency, BigDecimal fxRate) {
        return new LedgerLine(account, side, amount, chargedAmount, chargedCurrency, fxRate);
    }
}
