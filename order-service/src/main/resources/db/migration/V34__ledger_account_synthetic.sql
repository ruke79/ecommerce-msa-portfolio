-- 합성 고객 여정의 결제(docs/133 §5-2) — PG 미수금 계정을 제공자마다 두므로(docs/127 §4-1) SYNTHETIC 것을 더한다.
-- 합성 주문도 진짜 주문과 똑같이 분개한다(균형 · 멱등을 매일 운영에서 확인하는 셈). 돈이 들어온 곳만 이 계정이라, 정산 대사에서는 이 계정을 빼면 된다.
-- 매출 계정(4100 · 4200)은 제공자 구분이 없다 — 보고에서는 주문의 synthetic(V32)으로 가른다(LedgerReconciliation.accountBalances).
-- [JA] 合成顧客の旅の決済 — PG 未収金の勘定は提供者ごとなので SYNTHETIC のものを足す。合成注文も本物と同じく仕訳する。
--      売上勘定は提供者の区別がない — 報告では注文の synthetic(V32)で分ける。
-- ROLLBACK-SAFE: 계정 행 하나를 더할 뿐이다. 옛 코드는 이 계정에 분개하지 않는다(SYNTHETIC 제공자를 모른다).

INSERT INTO orders.ledger_account (code, name, kind, normal_side) VALUES
    ('1100-SYNTHETIC', 'PG 미수금 · SYNTHETIC(합성 여정)', 'ASSET', 'D')
ON CONFLICT (code) DO NOTHING;
