-- 원장 거래의 자기 참조 외래 키(ledger_transaction.reverses → transaction_id)의 인덱스 — V31 이 외래 키만 두고 인덱스를 빠뜨렸다.
--
-- 2026-12-24 ForeignKeyIndexMigrationTest 가 잡았다("인덱스 없는 외래 키: orders.ledger_transaction(reverses)").
--   ① 정정(REVERSAL)이 가리키는 원 거래를 찾거나 "이 거래가 이미 뒤집혔나" 를 물을 때 표 전체를 훑는다 — 원장은 지우지 않으니 줄 수는 늘기만 한다.
--   ② 외래 키 검사(가리키는 쪽 확인)도 같은 열을 묻는다(V28 · catalog V22 와 같은 결함).
-- 부분 인덱스(WHERE reverses IS NOT NULL)로 하지 않는다 — 외래 키 검사의 일반 계획이 쓰지 못할 수 있고, 가드도 부분 인덱스는 치지 않는다.
-- 대부분의 행은 reverses 가 NULL 이라 인덱스는 작다. 원장 행은 건드리지 않는다(B-125 — 고치기 · 지우기 · 트리거 끄기 없음).
--
-- ROLLBACK-SAFE: 인덱스만 더한다. 옛 코드도 그대로 돈다. 쓰기는 인덱스를 만드는 동안만 기다린다(운영 원장 행 수에서는 1초 안).
-- [JA] 元帳取引の自己参照外部キー(ledger_transaction.reverses)のインデックス — V31 が外部キーだけを置き、インデックスを付け忘れた。
--      訂正(REVERSAL)の元取引の検索と外部キー検査が全件走査になる。元帳は削除しないので行数は増える一方。インデックスの追加のみ。

CREATE INDEX IF NOT EXISTS idx_ledger_transaction_reverses ON orders.ledger_transaction (reverses);
