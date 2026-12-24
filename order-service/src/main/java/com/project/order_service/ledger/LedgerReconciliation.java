package com.project.order_service.ledger;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 내부 대사(docs/127 §7) — 결제된 주문마다 주문 표의 돈과 원장의 잔액이 맞는지. P1-1(채우기)의 끝 조건이고, P2 의 매일 대사가 이 질의를
 * 그대로 돈다.
 *
 * <ul>
 *   <li>돈이 들어온 곳(PG 미수금 {@code 1100-*} · 무통장 입금 {@code 1110})의 그 주문 잔액 = {@code total − refunded_amount}</li>
 *   <li>선수금({@code 2100}) — 배송 완료(또는 구매 확정)면 0, 아니면 위와 같은 값</li>
 *   <li>원장이 아예 없는 결제된 주문(돈 0 원 주문 밖) — 채우기가 빠뜨렸거나 결제 제공자가 비었다</li>
 * </ul>
 * 결제된 주문의 판정은 채우기({@link LedgerBackfillJob#CANDIDATES})와 같다.
 *
 * <p>[JA] 内部照合 — 決済済みの注文ごとに注文表のお金と元帳の残高が合うか。入金先の残高 = total − refunded_amount、前受金は配送完了なら 0、
 * そうでなければ同じ値。元帳がまったくない決済済み注文(0 円注文を除く)も出す。P1-1 の終了条件で、P2 の毎日の照合もこの質疑。
 */
@Component
public class LedgerReconciliation {

    /** 어긋난 주문 하나(금액만 — 개인정보 없음). [JA] ずれた注文一つ(金額だけ)。 */
    public record Mismatch(long orderId, BigDecimal expected, BigDecimal cash, BigDecimal deferred, boolean delivered) {
        public boolean missing() {
            return cash == null && deferred == null;
        }
    }

    static final String MISMATCHES = """
            WITH paid AS (
                SELECT o.order_id, o.total, o.total - o.refunded_amount AS expected,
                       (o.delivered_created_at IS NOT NULL OR o.completed_at IS NOT NULL
                        OR o.order_status IN ('DELIVERED', 'COMPLETED')) AS delivered
                  FROM orders.orders o
                 WHERE o.paid_created_at IS NOT NULL
                    OR o.order_status IN ('PAID', 'PROCESSING', 'DISPATCHED', 'DELIVERED', 'COMPLETED')
                    OR o.refunded_amount > 0),
            bal AS (
                SELECT order_id,
                       sum(balance) FILTER (WHERE account_code LIKE '1100-%' OR account_code = '1110') AS cash,
                       sum(balance) FILTER (WHERE account_code = '2100') AS deferred
                  FROM orders.ledger_balance_by_order GROUP BY order_id)
            SELECT p.order_id, p.expected, b.cash, b.deferred, p.delivered
              FROM paid p LEFT JOIN bal b ON b.order_id = p.order_id
             WHERE (b.order_id IS NULL AND p.total > 0)
                OR (b.order_id IS NOT NULL AND (coalesce(b.cash, 0) <> p.expected
                    OR coalesce(b.deferred, 0) <> CASE WHEN p.delivered THEN 0 ELSE p.expected END))
             ORDER BY p.order_id
             LIMIT ?""";

    private final JdbcTemplate jdbc;

    public LedgerReconciliation(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 균형 점검 결과 — 거래마다 차변 ≠ 대변 · 줄 없는 거래 · 전체 합. [JA] 均衡点検の結果。 */
    public record Balance(long unbalanced, long empty, BigDecimal debit, BigDecimal credit) {
        /** 틀린 것의 수 — 균형이 깨진 거래 + 줄 없는 거래 + (전체 합이 다르면 1). [JA] 誤りの数。 */
        public long problems() {
            return unbalanced + empty + (debit.compareTo(credit) != 0 ? 1 : 0);
        }
    }

    /**
     * 균형 — 트리거(V31 지연 제약, 거래 · 줄 모두)가 막지만, 트리거를 끄고(복제 역할 · DISABLE) 넣은 줄 없는 거래 · 한쪽 줄을 찾는다.
     * [JA] 均衡 — トリガー(取引 · 行の両方)が防ぐが、トリガーを切って入れた行のない取引 · 片側の行を探す。
     */
    static final String BALANCE = """
            WITH t AS (
                SELECT tx.transaction_id,
                       coalesce(sum(e.amount) FILTER (WHERE e.side = 'D'), 0) AS d,
                       coalesce(sum(e.amount) FILTER (WHERE e.side = 'C'), 0) AS c,
                       count(e.entry_id) AS n
                  FROM orders.ledger_transaction tx LEFT JOIN orders.ledger_entry e ON e.transaction_id = tx.transaction_id
                 GROUP BY tx.transaction_id)
            SELECT count(*) FILTER (WHERE n > 0 AND d <> c), count(*) FILTER (WHERE n = 0),
                   coalesce(sum(d), 0), coalesce(sum(c), 0)
              FROM t""";

    public Balance balance() {
        return jdbc.queryForObject(BALANCE, (rs, i) -> new Balance(rs.getLong(1), rs.getLong(2), rs.getBigDecimal(3), rs.getBigDecimal(4)));
    }

    /** 어긋남 · 원장 없음의 수(제한 없이). [JA] ずれ · 元帳なしの数。 */
    public record Counts(long mismatch, long missing) {
    }

    public Counts counts() {
        String q = "SELECT count(*) FILTER (WHERE cash IS NOT NULL OR deferred IS NOT NULL), count(*) FILTER (WHERE cash IS NULL AND deferred IS NULL)"
                + " FROM (" + MISMATCHES.replace("LIMIT ?", "") + ") m";
        return jdbc.queryForObject(q, (rs, i) -> new Counts(rs.getLong(1), rs.getLong(2)));
    }

    /**
     * 관리자 조회 — 계정마다 잔액(계정의 정상 쪽이 양수 — 자산 · 비용은 차변, 부채 · 수익은 대변).
     * {@code synthetic_balance} 는 그 가운데 합성 고객 여정 주문({@code orders.synthetic})의 몫이다 — 매출 · 선수금 계정은 제공자 구분이
     * 없어, 손님 매출은 {@code balance − synthetic_balance} 로 읽는다(docs/133 §5-2).
     * [JA] 管理者照会 — 勘定ごとの残高(正常側が正)。synthetic_balance はそのうち合成顧客の旅の注文の分 — 顧客の売上は balance − synthetic_balance。
     */
    public List<Map<String, Object>> accountBalances() {
        return jdbc.queryForList("""
                SELECT a.code, a.name, a.kind, a.normal_side,
                       coalesce(sum(CASE WHEN e.side = a.normal_side THEN e.amount ELSE -e.amount END), 0) AS balance,
                       coalesce(sum(CASE WHEN e.side = a.normal_side THEN e.amount ELSE -e.amount END)
                                FILTER (WHERE o.synthetic), 0) AS synthetic_balance,
                       count(e.entry_id) AS entries
                  FROM orders.ledger_account a
                  LEFT JOIN orders.ledger_entry e ON e.account_code = a.code
                  LEFT JOIN orders.ledger_transaction t ON t.transaction_id = e.transaction_id
                  LEFT JOIN orders.orders o ON o.order_id = t.order_id
                 GROUP BY a.code, a.name, a.kind, a.normal_side ORDER BY a.code""");
    }

    public List<Map<String, Object>> orderEntries(long orderId) {
        return jdbc.queryForList("""
                SELECT t.transaction_id, t.source_key, t.kind, t.currency, t.occurred_at, e.account_code, e.side, e.amount
                  FROM orders.ledger_transaction t JOIN orders.ledger_entry e ON e.transaction_id = t.transaction_id
                 WHERE t.order_id = ? ORDER BY t.occurred_at, t.transaction_id, e.entry_id""", orderId);
    }

    /** 어긋난 주문 — 앞에서부터 {@code limit} 개. [JA] ずれた注文 — 先頭から limit 件。 */
    public List<Mismatch> mismatches(int limit) {
        return jdbc.query(MISMATCHES, (rs, i) -> new Mismatch(rs.getLong(1), rs.getBigDecimal(2), rs.getBigDecimal(3),
                rs.getBigDecimal(4), rs.getBoolean(5)), limit);
    }
}
