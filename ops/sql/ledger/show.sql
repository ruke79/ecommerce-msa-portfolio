-- 決済元帳 — 注文一つの取引 · 行(時間順)。反対仕訳する transaction_id をここで選ぶ。docs/129 §3。
-- 使い方: … psql -X -U postgres -d orderdb -v order=<注文 id> < ops/sql/ledger/show.sql
--
SELECT t.transaction_id, t.source_key, t.kind, t.reverses, t.currency, t.occurred_at, e.account_code, e.side, e.amount
  FROM orders.ledger_transaction t JOIN orders.ledger_entry e ON e.transaction_id = t.transaction_id
 WHERE t.order_id = :order
 ORDER BY t.occurred_at, t.transaction_id, e.entry_id;
-- その注文の勘定ごとの残高(正常側が正)
SELECT account_code, balance FROM orders.ledger_balance_by_order WHERE order_id = :order ORDER BY account_code;
