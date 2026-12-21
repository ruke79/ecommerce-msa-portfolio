-- 決済元帳 — ずれた注文の先頭 50 件(注文 id · 期待金額 · 元帳のお金 · 前受金 · 配送完了)。金額だけ、個人情報なし。docs/129 §2。
-- 使い方: kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -X -U postgres -d orderdb < ops/sql/ledger/list.sql
-- cash · deferred が両方空なら「元帳なし」(埋める前 · 決済プロバイダーが空の注文)。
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
      FROM orders.ledger_balance_by_order GROUP BY order_id)
SELECT p.order_id::text AS order_id, p.expected, b.cash, b.deferred, p.delivered
  FROM paid p LEFT JOIN bal b ON b.order_id = p.order_id
 WHERE (b.order_id IS NULL AND p.total > 0)
    OR (b.order_id IS NOT NULL AND (coalesce(b.cash, 0) <> p.expected
        OR coalesce(b.deferred, 0) <> CASE WHEN p.delivered THEN 0 ELSE p.expected END))
 ORDER BY p.order_id
 LIMIT 50;
