-- 상품 이름의 한국어 · 일본어 별칭(docs/105 §16) — 이름 검색 · 자동완성 사전만 쓴다(응답 · 화면에는 나가지 않는다).
-- 채우기는 ops/69 names(생성기 낱말 표 ops/tools/catalog-i18n.tsv 로 '브랜드 형용사 명사 모델' 을 옮긴다 — 읽지 못한 이름은 NULL).
-- 자동완성 사전의 reading 은 일본어 읽기(히라가나) — 한자가 든 말을 변환 전 입력(きゃ · そうじ)으로도 찾게 한다(autocomplete-service).
-- [JA] 商品名の韓国語 · 日本語の別名 — 名前検索 · 自動補完辞書だけが使う(応答 · 画面には出ない)。reading は日本語の読み(ひらがな)。
--
-- 열: 널 허용 추가만 — 표를 다시 쓰지 않는다(PostgreSQL 11+ 은 메타데이터만).
-- 인덱스: 이름 검색은 search_key(name) · search_key(name_ko) · search_key(name_ja) 셋 중 하나에 들면 맞는다(SearchService.nameMatchesAnyLocale)
--   — 셋 모두 인덱스가 있어야 BitmapOr 로 함께 쓴다(하나라도 없으면 모든 이름 검색이 표를 통째로 훑는다). 별칭이 있는 살아 있는 상품만 담는
--   부분 인덱스라 이 배포 때는 비어 있다 — 표를 한 번 훑고 끝난다(그동안 상품 표 쓰기만 기다리고 읽기는 막지 않는다 — SHARE 잠금). V21 · V23 과
--   같은 보통의 CREATE INDEX.
--   🐛 처음 판은 CONCURRENTLY(V28 · V29)였다 — Flyway 가 다른 연결을 트랜잭션을 연 채(idle in transaction) 두어 CREATE INDEX CONCURRENTLY 가
--   그 트랜잭션(virtualxid)을 기다리며 기동이 멈췄다(2026-12-02 시험 — 배포 전에 잡았다). DROP INDEX CONCURRENTLY(V24)는 그 표를 쓰는
--   트랜잭션만 기다려 걸리지 않는다.
-- [JA] 部分インデックスなのでこのデプロイ時は空 — 表を一度なめて終わる。CONCURRENTLY は Flyway の別接続(idle in transaction)を待って
--      起動が止まった(試験で発見)ので通常の CREATE INDEX。
-- ROLLBACK-SAFE: 옛 이미지는 이 열 · 인덱스를 모른다(엔티티에 없어도 기동한다).
ALTER TABLE product.product
    ADD COLUMN IF NOT EXISTS name_ko varchar(255),
    ADD COLUMN IF NOT EXISTS name_ja varchar(255);

ALTER TABLE product.autocomplete_term
    ADD COLUMN IF NOT EXISTS reading varchar(100);

CREATE INDEX IF NOT EXISTS idx_product_name_ko_search_key_trgm
    ON product.product USING gin (product.search_key(name_ko) public.gin_trgm_ops)
    WHERE status <> 'DELETED' AND name_ko IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_product_name_ja_search_key_trgm
    ON product.product USING gin (product.search_key(name_ja) public.gin_trgm_ops)
    WHERE status <> 'DELETED' AND name_ja IS NOT NULL;
