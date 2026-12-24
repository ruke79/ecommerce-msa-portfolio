-- 합성 고객 여정의 주문 표지(docs/133 §5-4).
--
-- 주문자가 합성 계정인지는 주문을 만들 때의 게이트웨이 헤더(User-Synthetic)에만 있다 — 결제 시작 · 무통장 전환처럼 나중에 재고를
-- 다시 잡는 길, 원장 · 구매 집계(P1-4)는 그 헤더를 보지 못한다. 그래서 주문에 적어 둔다. catalog 는 이 값으로
-- '합성 주문은 합성 상품만 · 합성 상품은 합성 주문만' 을 가른다(재고 예약 요청의 synthetic).
-- [JA] 合成顧客の旅の注文の印。注文作成時のゲートウェイヘッダーにしか無い値を注文に書き留め、後から在庫を押さえ直す経路でも使う。
--
-- DEFAULT false 를 남긴다 — 배포 중 옛 이미지의 INSERT 는 이 열을 모른다.
-- ROLLBACK-SAFE: 열을 더하기만 한다. 옛 이미지는 읽지도 쓰지도 않는다.
ALTER TABLE orders.orders ADD COLUMN IF NOT EXISTS synthetic boolean NOT NULL DEFAULT false;
