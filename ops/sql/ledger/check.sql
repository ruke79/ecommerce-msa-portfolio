-- 決済元帳の点検(読むだけ) — ずれ · 元帳なし · 均衡が崩れた取引の数。docs/129 §1 · §2。
-- 前の二つの質疑は order-service LedgerReconciliation.MISMATCHES · BALANCE と同じ(LedgerRunbookSqlTest が突き合わせる)。
-- 使い方: kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -X -At -U postgres -d orderdb < ops/sql/ledger/check.sql
--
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
      FROM orders.ledger_balance_by_order GROUP BY order_id),
m AS (
    SELECT p.order_id, p.expected, b.cash, b.deferred, p.delivered
      FROM paid p LEFT JOIN bal b ON b.order_id = p.order_id
     WHERE (b.order_id IS NULL AND p.total > 0)
        OR (b.order_id IS NOT NULL AND (coalesce(b.cash, 0) <> p.expected
            OR coalesce(b.deferred, 0) <> CASE WHEN p.delivered THEN 0 ELSE p.expected END)))
SELECT 'mismatch' AS what, count(*) FILTER (WHERE cash IS NOT NULL OR deferred IS NOT NULL) AS n FROM m
UNION ALL
SELECT 'missing', count(*) FILTER (WHERE cash IS NULL AND deferred IS NULL) FROM m
UNION ALL
SELECT 'unbalanced_tx', count(*) FROM (
    SELECT tx.transaction_id,
           coalesce(sum(e.amount) FILTER (WHERE e.side = 'D'), 0) AS d,
           coalesce(sum(e.amount) FILTER (WHERE e.side = 'C'), 0) AS c, count(e.entry_id) AS n
      FROM orders.ledger_transaction tx LEFT JOIN orders.ledger_entry e ON e.transaction_id = tx.transaction_id
     GROUP BY tx.transaction_id) t WHERE n = 0 OR d <> c;
