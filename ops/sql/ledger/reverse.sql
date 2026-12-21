-- 決済元帳の反対仕訳一つ(REVERSAL) — 取引 :tx の行を借方 ↔ 貸方に裏返して新しい取引として積む。元の取引はそのまま残る。docs/129 §3。
-- 使い方: … psql -X -At -U postgres -d orderdb -v tx=<transaction_id> [-v apply=on] < ops/sql/ledger/reverse.sql
--   apply がなければ入れてみて戻す(プレビュー)。冪等キーは reversal:<tx> 一つ — 同じ取引を二度裏返せない。
--   REVERSAL をさらに裏返さない(検査が拒否)。理由は作業記録に残す(表にメモ列がない)。
--
--      冪等キーは reversal:<tx> 一つ — 同じ取引を二度反転できない。REVERSAL の反転は検査が拒否。理由は作業記録に残す。
\set ON_ERROR_STOP on
BEGIN;
SELECT transaction_id, source_key, kind, order_id, currency, occurred_at, reverses
  FROM orders.ledger_transaction WHERE transaction_id = :tx;
WITH o AS (SELECT * FROM orders.ledger_transaction WHERE transaction_id = :tx AND kind <> 'REVERSAL'),
r AS (
    INSERT INTO orders.ledger_transaction (source_key, kind, order_id, currency, occurred_at, reverses)
    SELECT 'reversal:' || o.transaction_id, 'REVERSAL', o.order_id, o.currency, now(), o.transaction_id
      FROM o
    RETURNING transaction_id)
INSERT INTO orders.ledger_entry (transaction_id, account_code, side, amount, charged_amount, charged_currency, fx_rate)
SELECT r.transaction_id, e.account_code, CASE e.side WHEN 'D' THEN 'C' ELSE 'D' END, e.amount,
       e.charged_amount, e.charged_currency, e.fx_rate
  FROM r CROSS JOIN orders.ledger_entry e WHERE e.transaction_id = :tx;
-- 入れたもの — 行数が元と同じで借方 = 貸方でなければならない(下の検査が確かめる)。
SELECT t.transaction_id, t.source_key, e.account_code, e.side, e.amount
  FROM orders.ledger_transaction t JOIN orders.ledger_entry e USING (transaction_id)
 WHERE t.reverses = :tx ORDER BY e.entry_id;
SELECT set_config('ledger_rb.tx', :'tx', true) \gset
DO $$
DECLARE tx bigint := current_setting('ledger_rb.tx')::bigint; orig int; rev int; d numeric; c numeric;
BEGIN
  SELECT count(*) INTO orig FROM orders.ledger_entry WHERE transaction_id = tx;
  SELECT count(*), coalesce(sum(amount) FILTER (WHERE side = 'D'), 0), coalesce(sum(amount) FILTER (WHERE side = 'C'), 0)
    INTO rev, d, c
    FROM orders.ledger_entry e JOIN orders.ledger_transaction t USING (transaction_id) WHERE t.reverses = tx;
  IF orig = 0 OR rev <> orig OR d <> c THEN
    RAISE EXCEPTION 'reverse check failed: original % lines, reversal % lines, D % C %', orig, rev, d, c;
  END IF;
END $$;
\if :{?apply}
COMMIT;
\echo '反対仕訳をコミットした。'
\else
ROLLBACK;
\echo 'プレビュー — 戻した。書くには -v apply=on'
\endif
