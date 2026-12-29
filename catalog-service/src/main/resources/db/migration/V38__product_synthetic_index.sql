-- 합성 상품만 담는 부분 인덱스 + synthetic 열의 통계(docs/133 §7-3).
--
-- 합성 상품 재고 채우기(ProductRepository.restockSynthetic — 매일 20:45 UTC · 관리자 손으로)는 상품 몇 개를 찾으려고 상품 표 전체를
-- 읽는다. V36 은 열만 더해 통계도 없어, 플래너가 상품의 절반이 합성이라고 보고 SKU · 사이즈 표까지 통째로 읽는다
-- (상품 50만 · 사이즈 300만 실험: 1.2초 → 통계만 0.15초 → 인덱스까지 1ms 아래). 둘 다 있어야 한다(시험 ProductSyntheticIndexMigrationTest).
-- 인덱스에는 합성 상품만 들어가 크기 · 상품 쓰기 비용이 거의 없다.
-- [JA] 合成商品だけの部分インデックス + synthetic 列の統計。在庫補充が商品 · SKU · サイズの表を丸ごと読むのを防ぐ — 両方が要る。
--
-- 통계를 먼저 모은다 — ANALYZE 는 쓰기를 막지 않고, 인덱스를 만드는 동안(표를 한 번 읽는다)만 상품 쓰기가 기다린다(읽기는 막지 않는다).
-- 보통의 CREATE INDEX(V30 과 같은 까닭 — CONCURRENTLY 는 Flyway 의 다른 연결을 기다려 기동이 멈춘다).
-- ROLLBACK-SAFE: 인덱스와 통계뿐 — 옛 이미지도 그대로 돈다.
ANALYZE product.product (synthetic);

CREATE INDEX IF NOT EXISTS idx_product_synthetic
    ON product.product (product_id)
    WHERE synthetic;
