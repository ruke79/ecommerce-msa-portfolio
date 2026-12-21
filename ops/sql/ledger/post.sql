-- 決済元帳の修正仕訳一つ — 反対仕訳で消した後、正しい金額を積み直すとき。行は下の VALUES を書き換える(ストア通貨 · 常に正)。docs/129 §3。
-- 使い方: … psql -X -At -U postgres -d orderdb -v order=<注文 id> -v key=<新しい冪等キー — 例 fix:pay:<注文>:20261222> -v currency=USD [-v apply=on] < post.sql
--   借方 ≠ 貸方なら COMMIT でトリガー(ledger_entry_balanced)が拒否する。種類は BACKFILL(リアルタイム仕訳のキー pay: · refund: · deliver: と重ならないよう fix: で)。
--
--      借方 ≠ 貸方なら COMMIT でトリガーが拒否する。キーは fix: で始め、リアルタイムの pay: · refund: · deliver: と重ねない。
\set ON_ERROR_STOP on
BEGIN;
WITH r AS (
    INSERT INTO orders.ledger_transaction (source_key, kind, order_id, currency, occurred_at)
    VALUES (:'key', 'BACKFILL', :order, :'currency', now())
    RETURNING transaction_id)
INSERT INTO orders.ledger_entry (transaction_id, account_code, side, amount)
SELECT r.transaction_id, v.account_code, v.side, v.amount
  FROM r CROSS JOIN (VALUES
        ('1100-STRIPE', 'D', 100.00::numeric),   -- ← 書き換える
        ('2100',        'C', 100.00::numeric)    -- ← 書き換える
       ) AS v(account_code, side, amount);
SELECT t.transaction_id, t.source_key, e.account_code, e.side, e.amount
  FROM orders.ledger_transaction t JOIN orders.ledger_entry e USING (transaction_id) WHERE t.source_key = :'key';
\if :{?apply}
COMMIT;
\echo '修正仕訳をコミットした。'
\else
ROLLBACK;
\echo 'プレビュー — 戻した。書くには -v apply=on'
\endif
