-- 쓰이지 않는 인덱스를 지운다 — cart.idx_cart_product (_uid, name, size, style). (docs/38 §2.5 의 contract 릴리스)
--
-- 이 열들로 찾는 질의가 없다: 장바구니 줄은 늘 장바구니(cart_id — V8 의 idx_cart_product_cart)로 읽고, '같은 줄인가' 는 읽어 온 줄을
-- 메모리에서 견준다. 줄 하나는 기본 키(cartproduct_id)로 읽는다. 그런데 이 인덱스는 줄을 담고 · 고치고 · 지울 때마다 함께 고쳐졌다
-- (name 은 상품 이름이라 항목도 크다) — 읽기에는 쓰이지 않고 쓰기에만 값을 치렀다.
--
-- V8(cart_id 인덱스)이 운영에 들어간 뒤의 릴리스에서 지운다(2026-12-17 운영판에 V8 있음).
-- 운영 줄 수가 작아 그냥 DROP INDEX — 잠깐의 표 잠금. 큰 표라면 CONCURRENTLY + .sql.conf(docs/85 §8-1).
-- ROLLBACK-SAFE: 인덱스만 지운다. 되돌린 옛 이미지도 같은 질의를 내고(이 인덱스를 쓰는 질의가 없었다), ddl-auto 는 validate 라
--                엔티티의 @Index 선언을 DB 와 견주지 않는다.
-- [JA] 使われていないインデックスを消す — この列で探すクエリがない(カート行は cart_id で読み、「同じ行か」はメモリで比べる)。
--      読み取りには使われず、書き込みのたびに更新だけされていた。インデックスを消すだけなので、戻した旧イメージも同じクエリを出す。

DROP INDEX IF EXISTS cart.idx_cart_product;
