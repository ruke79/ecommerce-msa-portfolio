package com.project.order_service.ledger;

import java.math.BigDecimal;
import java.util.List;

/**
 * 분개 거래 하나 — 멱등 키 · 종류 · 주문 · 상점 통화 · 줄들. 만들 때 차변 합 = 대변 합을 확인한다(DB 트리거가 커밋 때 다시 본다).
 *
 * <p>[JA] 仕訳取引一つ — 冪等キー · 種類 · 注文 · 店舗通貨 · 行。作る時に借方合計 = 貸方合計を確かめる(DB トリガーがコミット時に再確認)。
 */
public record LedgerTransaction(String sourceKey, String kind, Long orderId, String currency, List<LedgerLine> lines) {

    public LedgerTransaction {
        if (sourceKey == null || sourceKey.isBlank()) {
            throw new IllegalArgumentException("멱등 키가 없다");
        }
        if (currency == null || currency.length() != 3) {
            throw new IllegalArgumentException("상점 통화가 세 글자가 아니다: " + currency);
        }
        lines = List.copyOf(lines);
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("줄이 없는 거래: " + sourceKey);
        }
        BigDecimal debit = sum(lines, 'D');
        BigDecimal credit = sum(lines, 'C');
        if (debit.compareTo(credit) != 0) {
            throw new IllegalArgumentException("차변 " + debit + " ≠ 대변 " + credit + ": " + sourceKey);
        }
    }

    public BigDecimal debitTotal() {
        return sum(lines, 'D');
    }

    private static BigDecimal sum(List<LedgerLine> lines, char side) {
        return lines.stream().filter(l -> l.side() == side).map(LedgerLine::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
