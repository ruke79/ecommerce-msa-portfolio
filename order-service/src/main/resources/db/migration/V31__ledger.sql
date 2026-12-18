-- 복식부기 원장(docs/127) — 돈이 움직이는 트랜잭션 안에서 분개를 쌓는다. 쌓기만 하고(고치기 · 지우기는 트리거가 거절), 거래마다 차변 합 = 대변 합.
-- [JA] 複式簿記の元帳(docs/127) — お金が動くトランザクションの中で仕訳を積む。積むだけ(更新 · 削除はトリガーが拒否)、取引ごとに借方合計 = 貸方合計。
--
-- 스키마는 orders 그대로(ledger_ 접두사) — 새 스키마는 운영 DB 계정의 CREATE 권한에 기대야 한다.
-- 정리하지 않는다(원장은 지우지 않는다).
-- ROLLBACK-SAFE: 표 · 함수 · 트리거 추가뿐이다. 옛 코드는 이 표를 읽지 않는다.

CREATE TABLE IF NOT EXISTS orders.ledger_account (
    code        varchar(20)  PRIMARY KEY,
    name        varchar(60)  NOT NULL,
    kind        varchar(10)  NOT NULL CHECK (kind IN ('ASSET', 'LIABILITY', 'REVENUE', 'CONTRA', 'EXPENSE')),
    normal_side char(1)      NOT NULL CHECK (normal_side IN ('D', 'C'))
);

INSERT INTO orders.ledger_account (code, name, kind, normal_side) VALUES
    ('1100-PAYPAL',  'PG 미수금 · PAYPAL',  'ASSET',     'D'),
    ('1100-STRIPE',  'PG 미수금 · STRIPE',  'ASSET',     'D'),
    ('1100-PORTONE', 'PG 미수금 · PORTONE', 'ASSET',     'D'),
    ('1110',         '무통장 입금 계좌',     'ASSET',     'D'),
    ('1200',         '은행(정산 입금)',      'ASSET',     'D'),
    ('2100',         '선수금',              'LIABILITY', 'C'),
    ('4100',         '상품 매출',            'REVENUE',   'C'),
    ('4200',         '배송비 수익',          'REVENUE',   'C'),
    ('4900',         '매출 할인(쿠폰)',      'CONTRA',    'D'),
    ('4950',         '매출 환입',            'CONTRA',    'D'),
    ('5100',         'PG 수수료',            'EXPENSE',   'D'),
    ('5200',         '환차손익',             'EXPENSE',   'D')
ON CONFLICT (code) DO NOTHING;

CREATE TABLE IF NOT EXISTS orders.ledger_transaction (
    transaction_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- 멱등 키 — pay:<orderId> · refund:<orderRefundId> · deliver:<orderId> …  [JA] 冪等キー
    source_key     varchar(120) NOT NULL UNIQUE,
    kind           varchar(20)  NOT NULL CHECK (kind IN ('PAYMENT', 'REFUND', 'RECOGNIZE', 'SETTLEMENT', 'REVERSAL', 'BACKFILL')),
    order_id       bigint,
    currency       char(3)      NOT NULL,
    occurred_at    timestamptz  NOT NULL,
    recorded_at    timestamptz  NOT NULL DEFAULT now(),
    reverses       bigint REFERENCES orders.ledger_transaction (transaction_id)
);

CREATE INDEX IF NOT EXISTS idx_ledger_transaction_order ON orders.ledger_transaction (order_id);

CREATE TABLE IF NOT EXISTS orders.ledger_entry (
    entry_id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id   bigint        NOT NULL REFERENCES orders.ledger_transaction (transaction_id),
    account_code     varchar(20)   NOT NULL REFERENCES orders.ledger_account (code),
    side             char(1)       NOT NULL CHECK (side IN ('D', 'C')),
    -- 늘 양수 — 방향은 side 가 정한다.  [JA] 常に正 — 向きは side が決める。
    amount           numeric(19,2) NOT NULL CHECK (amount > 0),
    charged_amount   numeric(19,2),
    charged_currency char(3),
    fx_rate          numeric(19,8)
);

CREATE INDEX IF NOT EXISTS idx_ledger_entry_transaction ON orders.ledger_entry (transaction_id);
CREATE INDEX IF NOT EXISTS idx_ledger_entry_account ON orders.ledger_entry (account_code);

-- 쌓기만 — 고치기 · 지우기는 거절한다. 정정은 반대 분개(REVERSAL)를 하나 더 쌓는다.
-- [JA] 積むだけ — 更新 · 削除は拒否する。訂正は反対仕訳(REVERSAL)をもう一つ積む。
CREATE OR REPLACE FUNCTION orders.ledger_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'ledger is append-only: % on % is not allowed', TG_OP, TG_TABLE_NAME;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS ledger_transaction_append_only ON orders.ledger_transaction;
CREATE TRIGGER ledger_transaction_append_only BEFORE UPDATE OR DELETE ON orders.ledger_transaction
    FOR EACH ROW EXECUTE FUNCTION orders.ledger_append_only();

DROP TRIGGER IF EXISTS ledger_entry_append_only ON orders.ledger_entry;
CREATE TRIGGER ledger_entry_append_only BEFORE UPDATE OR DELETE ON orders.ledger_entry
    FOR EACH ROW EXECUTE FUNCTION orders.ledger_append_only();

-- 차변 합 = 대변 합 — 커밋 때 거래마다 본다(지연 제약 트리거). 앱이 쓰기 전에 확인하지만, 그 확인을 빠뜨린 코드도 여기서 막힌다.
-- 줄이 하나도 없는 거래도 거절한다(돈이 움직이지 않은 거래는 쌓지 않는다).
-- [JA] 借方合計 = 貸方合計 — コミット時に取引ごとに確かめる(遅延制約トリガー)。行のない取引も拒否する。
CREATE OR REPLACE FUNCTION orders.ledger_balanced() RETURNS trigger AS $$
DECLARE
    debit  numeric;
    credit numeric;
BEGIN
    SELECT coalesce(sum(amount) FILTER (WHERE side = 'D'), 0), coalesce(sum(amount) FILTER (WHERE side = 'C'), 0)
      INTO debit, credit
      FROM orders.ledger_entry WHERE transaction_id = NEW.transaction_id;
    IF debit = 0 OR debit <> credit THEN
        RAISE EXCEPTION 'ledger transaction % is not balanced: debit % credit %', NEW.transaction_id, debit, credit;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS ledger_entry_balanced ON orders.ledger_entry;
CREATE CONSTRAINT TRIGGER ledger_entry_balanced AFTER INSERT ON orders.ledger_entry
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION orders.ledger_balanced();

DROP TRIGGER IF EXISTS ledger_transaction_has_entries ON orders.ledger_transaction;
CREATE CONSTRAINT TRIGGER ledger_transaction_has_entries AFTER INSERT ON orders.ledger_transaction
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION orders.ledger_balanced();

-- 잔액 — 저장하지 않고 뷰로. 차변이 늘어나는 계정은 차변 − 대변, 대변 계정은 대변 − 차변.
-- [JA] 残高 — 保存せずビューで。
CREATE OR REPLACE VIEW orders.ledger_balance_by_order AS
SELECT t.order_id, e.account_code,
       sum(CASE WHEN e.side = a.normal_side THEN e.amount ELSE -e.amount END) AS balance
  FROM orders.ledger_entry e
  JOIN orders.ledger_transaction t ON t.transaction_id = e.transaction_id
  JOIN orders.ledger_account a ON a.code = e.account_code
 GROUP BY t.order_id, e.account_code;
