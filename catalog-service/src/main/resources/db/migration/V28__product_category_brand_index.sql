-- 카테고리 + 브랜드(소문자) 인덱스 — 브랜드 필터를 그 브랜드의 상품만 읽게 한다(docs/106 §9).
-- 🐛 2026-12-02 실습 전수 점검(상품 1,000만): 하위 카테고리 안에 몇 개뿐인 브랜드를 메뉴에서 고르면 503 · 2 ~ 4초(0.7%) — 검색이
--   최신 상품부터 거꾸로 하위 카테고리 · 브랜드(ILIKE '%값%')를 하나씩 보며 21개를 채울 때까지 수만 줄을 훑었다(남성 의류 + Arcor & Sons
--   8.2초). 이제 브랜드는 대소문자 없는 **앞부분 일치**(lower(brand) LIKE '값%' — 메뉴의 값은 정확한 이름, 화면도 '^값' 으로 보낸다) +
--   이 인덱스로 그 브랜드의 상품만 읽는다(같은 조합 20ms · 다른 셋 136 · 401ms · 없는 브랜드 0.3ms). text_pattern_ops — DB 정렬이
--   en_US 라 보통 btree 는 LIKE 앞부분을 쓰지 못한다.
-- [JA] カテゴリ + ブランド(小文字)のインデックス — ブランドの前方一致でそのブランドの商品だけを読む(実習: 8.2 秒 → 20ms)。
--
-- 보통의 CREATE INDEX(V27 과 같은 까닭 — CONCURRENTLY 는 Flyway 의 다른 연결을 기다려 기동이 멈춘다). 실습 1,000만 16초 · 운영 200만은
-- 몇 초, 그동안 상품 표 쓰기만 기다린다(읽기는 막지 않는다).
-- ROLLBACK-SAFE: 인덱스만 — 옛 이미지는 쓰지 않을 뿐.
CREATE INDEX IF NOT EXISTS idx_product_category_brand_lower
    ON product.product (category_id, lower(brand) text_pattern_ops)
    WHERE status <> 'DELETED';
