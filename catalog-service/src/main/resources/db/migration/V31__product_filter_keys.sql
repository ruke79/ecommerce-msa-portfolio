-- 상품의 필터 키 배열 — 색상 · 사이즈 · (같은 SKU 의) 색상|사이즈를 한 칸 · 한 GIN 인덱스로(docs/106 §9).
-- 🐛 2026-12-04 운영 · 실습: 카테고리 + 사이즈 + 색상처럼 인덱스로 좁힐 조건이 없는 드문 겹침은 목록 질의가 최신부터 거꾸로 상품마다
--   EXISTS(SKU · 사이즈 · 색상)를 보며 끝까지 읽었다 — 실습 1,000만 15초 · 먼저 읽기로도 3 ~ 7초(503). 이 칸이면 카테고리 인덱스와
--   GIN 의 교집합(BitmapAnd)이 된다.
-- 키: 'c:<색상 소문자>' · 's:<사이즈 소문자>' · 'cs:<색상>|<사이즈>'(같은 SKU 에 둘 다 — 색상 · 사이즈를 함께 고르면 이 키로 정확히).
--   값은 메뉴의 값과 '같음' 이다(검색은 예전에 앞부분 일치 — 메뉴 값이면 결과가 같다). 가격은 이 칸에 없다(그대로 EXISTS).
-- [JA] 商品のフィルターキー配列 — 色 · サイズ · 同じ SKU の色|サイズを 1 列 · 1 つの GIN で。まれな重なり(カテゴリ + サイズ + 色)が
--      表を最後まで読んでいた(実習 15 秒)。カテゴリのインデックスと GIN の積集合になる。
--
-- 채우기: SKU · 사이즈를 넣고 · 바꾸고 · 지울 때 트리거가 그 상품의 칸을 다시 셈한다(앱 · 일괄 등록). 대량 적재(데모 생성기 · ops/44 purge)는
-- 세션에서 product.filter_keys_trigger = off 로 끄고 묶음마다 한 번에 채운다. 있는 상품은 ops/69 filterkeys(묶음 · 디스크 점검 · VACUUM).
-- 검색은 catalog.search.filter-keys(CATALOG_SEARCH_FILTER_KEYS, 기본 false)를 켤 때만 이 칸을 쓴다 — 채우기 전에 켜면 빈 칸 상품이 빠진다.
-- 색상 이름(product_color.color)을 바꾸는 것은 이 칸을 고치지 않는다 — 색상은 시드 값이고 화면에서 바꾸는 길이 없다(바꾸면 ops/69 filterkeys
-- 를 FILTERKEYS_ALL=1 로).
-- [JA] SKU · サイズの追加 · 変更 · 削除でトリガーがその商品の列を計算し直す。大量投入はセッションで切り、束ごとに一度に埋める。既存商品は
--      ops/69 filterkeys。検索は catalog.search.filter-keys を有効にしたときだけ使う。
--
-- 보통의 CREATE INDEX(V27 · V28 과 같은 까닭). 새 칸은 모두 NULL 이라 인덱스는 거의 비어 있다.
-- ROLLBACK-SAFE: 칸 · 함수 · 트리거 · 인덱스를 더하기만 — 옛 이미지는 칸을 읽지 않고, 트리거는 옛 이미지의 쓰기에도 칸을 채운다.

-- 한 상품의 키(중복 없음 · 정렬). SKU 가 없으면 빈 배열.
CREATE OR REPLACE FUNCTION product.product_filter_keys(pid bigint) RETURNS text[]
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$ SELECT coalesce(array_agg(DISTINCT key ORDER BY key), '{}') FROM (
              SELECT unnest(array_remove(ARRAY[
                  CASE WHEN c.color IS NOT NULL THEN 'c:' || lower(c.color) END,
                  CASE WHEN coalesce(z.size, '') <> '' THEN 's:' || lower(z.size) END,
                  CASE WHEN c.color IS NOT NULL AND coalesce(z.size, '') <> '' THEN 'cs:' || lower(c.color) || '|' || lower(z.size) END],
                  NULL)) AS key
              FROM product.product_sku s
              LEFT JOIN product.product_color c ON c.color_id = s.color_id
              LEFT JOIN product.product_size z ON z.skuproduct_id = s.skuproduct_id
              WHERE s.product_id = pid) k $$;

ALTER TABLE product.product ADD COLUMN IF NOT EXISTS filter_keys text[];

CREATE OR REPLACE FUNCTION product.refresh_filter_keys() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    pid bigint;
    old_pid bigint;
BEGIN
    IF current_setting('product.filter_keys_trigger', true) = 'off' THEN
        RETURN NULL;
    END IF;
    IF TG_TABLE_NAME = 'product_sku' THEN
        IF TG_OP <> 'INSERT' THEN old_pid := OLD.product_id; END IF;
        IF TG_OP <> 'DELETE' THEN pid := NEW.product_id; END IF;
    ELSE
        IF TG_OP <> 'INSERT' THEN SELECT product_id INTO old_pid FROM product.product_sku WHERE skuproduct_id = OLD.skuproduct_id; END IF;
        IF TG_OP <> 'DELETE' THEN SELECT product_id INTO pid FROM product.product_sku WHERE skuproduct_id = NEW.skuproduct_id; END IF;
    END IF;
    IF pid IS NOT NULL THEN
        UPDATE product.product SET filter_keys = product.product_filter_keys(pid)
         WHERE product_id = pid AND filter_keys IS DISTINCT FROM product.product_filter_keys(pid);
    END IF;
    IF old_pid IS NOT NULL AND old_pid IS DISTINCT FROM pid THEN
        UPDATE product.product SET filter_keys = product.product_filter_keys(old_pid)
         WHERE product_id = old_pid AND filter_keys IS DISTINCT FROM product.product_filter_keys(old_pid);
    END IF;
    RETURN NULL;
END $$;

DROP TRIGGER IF EXISTS trg_product_sku_filter_keys ON product.product_sku;
CREATE TRIGGER trg_product_sku_filter_keys
    AFTER INSERT OR UPDATE OF color_id, product_id OR DELETE ON product.product_sku
    FOR EACH ROW EXECUTE FUNCTION product.refresh_filter_keys();

DROP TRIGGER IF EXISTS trg_product_size_filter_keys ON product.product_size;
CREATE TRIGGER trg_product_size_filter_keys
    AFTER INSERT OR UPDATE OF size, skuproduct_id OR DELETE ON product.product_size
    FOR EACH ROW EXECUTE FUNCTION product.refresh_filter_keys();

CREATE INDEX IF NOT EXISTS idx_product_filter_keys
    ON product.product USING gin (filter_keys)
    WHERE status <> 'DELETED';
