-- 브랜드(소문자) 인덱스 — 카테고리 없이 브랜드를 고른 검색도 그 브랜드의 상품만 읽는다(docs/106 §9).
-- 🐛 2026-12-04 운영(상품 200만): 카테고리 없이 브랜드 · 색상 · 성별을 고르는 동안 검색 질의 시간 초과 10건(503). V28 의
--   (category_id, lower(brand)) 는 첫 열 조건이 없으면 인덱스를 통째로 읽고, 목록 질의(ORDER BY product_id DESC LIMIT)는 플래너가
--   브랜드 Arbellu(87개)를 10,001개로 추정해 최신부터 거꾸로 읽었다 — 맞는 것이 0 ~ 6개라 표 전체(실습 1,000만: 30초 넘음).
--   이 인덱스 + 먼저 읽기(SearchService.probeFilterMatches): 브랜드만 0.6 ~ 3초 → 4 ~ 10ms, 색상 11 + 브랜드 0.06초(실습).
-- [JA] ブランド(小文字)のインデックス — カテゴリなしのブランド検索もそのブランドの商品だけを読む(実習 1,000 万: 30 秒超 → 0.06 秒)。
--
-- 보통의 CREATE INDEX(V27 · V28 과 같은 까닭 — CONCURRENTLY 는 Flyway 의 다른 연결을 기다려 기동이 멈춘다). 실습 1,000만 15초 ·
-- 운영 200만은 몇 초, 그동안 상품 표 쓰기만 기다린다(읽기는 막지 않는다).
-- ROLLBACK-SAFE: 인덱스만 — 옛 이미지는 쓰지 않을 뿐.
CREATE INDEX IF NOT EXISTS idx_product_brand_lower
    ON product.product (lower(brand) text_pattern_ops)
    WHERE status <> 'DELETED';
