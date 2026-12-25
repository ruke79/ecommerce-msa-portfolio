-- 합성 고객 여정의 배송 표지(docs/133 §5-5) — 주문의 표지(order V32 orders.synthetic)를 배송을 만들 때 복사한다.
--
-- 이 표지가 있는 배송에만 모의 택배사(SIMULATED)의 송장이 붙는다(delivery-service 가 스스로 붙인다 — 실행기에 관리자 권한을
-- 주지 않는다). 진짜 주문의 배송에는 운영에서 SIMULATED 를 고를 수 없고, 합성 배송에는 실제 택배사 송장을 달 수 없다
-- (17TRACK 한도를 쓰지 않는다).
-- [JA] 合成顧客の旅の配送の印 — 注文の印を配送を作るときに写す。この印がある配送にだけ模擬の宅配会社の送り状が付く。
--
-- ROLLBACK-SAFE: 열 하나를 더할 뿐이다(NOT NULL · 기본 false). 이 열을 모르는 옛 이미지가 만든 배송은 진짜 주문의 배송이다.
ALTER TABLE delivery.delivery ADD COLUMN IF NOT EXISTS synthetic boolean NOT NULL DEFAULT false;
