-- 상품의 화면 가격 범위 — 사이즈 줄마다 '정가 × (100 − 상시 할인) / 100'(소수 2자리 반올림)의 최저 · 최고(docs/85 §8-1 · docs/111 v2c).
-- 🐛 2026-12-09 운영 v2a: SLO(95% ≤ 1초) 밖은 좁은 가격 띠(P1 — 중앙 1.03 · 최대 3.7초)였다 — 목록 질의가 카테고리의 상품마다
--   SKU · 사이즈 EXISTS 로 할인가를 셈하며 읽었다. 이 두 칸이면 '최저 ≤ 상한 · 최고 ≥ 하한' 으로 먼저 좁히고 EXISTS 는 그 안에서만 돈다.
-- [JA] 商品の表示価格の範囲 — サイズ行ごとの「定価 × (100 − 常時割引) / 100」の最低 · 最高。狭い価格帯(P1)が商品ごとの EXISTS で
--      遅かった。この 2 列で先に絞り、EXISTS はその中だけで回る。
--
-- 기획전 할인은 칸에 넣지 않는다 — 기획전은 시작 · 끝 · 카테고리 전체가 수시로 바뀌는 메모리의 규칙(EventPricing)이라 칸으로 따라가면
-- 카테고리 하나에 수만 줄을 고쳐 써야 한다. 기획전은 값을 내리기만 하므로: 최고(max_price)는 기획전이 있어도 그대로 위 경계,
-- 최저(min_price)는 기획전이 걸린 상품에서는 더 낮을 수 있다 — 검색이 그 상품(상품 지정 · 카테고리 지정)을 최저 조건에서 뺀다(SearchService).
-- 칸은 좁히기만 한다 — 정확한 판정은 그대로 EXISTS(사이즈 100 · 300 인 상품은 범위로는 200 띠에 걸리지만 맞는 사이즈가 없다).
-- [JA] 企画展の割引は列に入れない(規則が頻繁に変わる)。企画展は値を下げるだけなので最高はそのまま上限、最低は企画展の商品だけ
--      条件から外す。列は絞るだけ — 正確な判定は EXISTS のまま。
--
-- 채우기: SKU 할인 · 사이즈 가격이 바뀌면 트리거가 그 상품의 두 칸을 다시 셈한다(앱 · 일괄 등록 · ops 스크립트 모두). 대량 적재(데모 생성기)는
-- 세션에서 product.price_range_trigger = off 로 끄고 묶음마다 한 번에 채운다. 있는 상품은 ops/69 pricerange(묶음 · 디스크 · 슬롯 점검 · VACUUM).
-- 검색은 catalog.search.price-range(CATALOG_SEARCH_PRICE_RANGE, 기본 false)를 켤 때만 이 칸을 쓴다 — 채우기 전에 켜면 빈 칸 상품이 빠진다.
-- 사이즈가 없거나 가격이 모두 NULL 인 상품은 두 칸이 NULL 이다 — 가격 필터의 EXISTS 에도 맞지 않으니 빠져도 같다.
-- [JA] SKU 割引 · サイズ価格が変わるとトリガーがその商品の 2 列を計算し直す。大量投入はセッションで切り束ごとに埋める。既存商品は
--      ops/69 pricerange。検索は catalog.search.price-range を有効にしたときだけ使う。
--
-- 인덱스는 보통의 CREATE INDEX(V31 과 같은 까닭) — 채운 칸만 담는 부분 인덱스라 지금은 비어 있다(표는 한 번 읽는다).
-- ROLLBACK-SAFE: 칸 · 함수 · 트리거 · 인덱스를 더하기만 — 옛 이미지는 칸을 읽지 않고, 트리거는 옛 이미지의 쓰기에도 칸을 채운다.

-- 한 사이즈 줄의 화면 가격(기획전 없음) — SearchService.shownPrice 에 기획전 0 을 넣은 것과 같은 식.
CREATE OR REPLACE FUNCTION product.shown_price(price numeric, discount integer) RETURNS numeric
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
    AS $$ SELECT round(price * (100 - least(greatest(coalesce(discount, 0), 0), 100)) / 100, 2) $$;

ALTER TABLE product.product ADD COLUMN IF NOT EXISTS min_price numeric(38,2);
ALTER TABLE product.product ADD COLUMN IF NOT EXISTS max_price numeric(38,2);

-- 한 상품의 두 칸을 다시 셈한다(가격 있는 사이즈가 없으면 둘 다 NULL).
CREATE OR REPLACE FUNCTION product.refresh_price_range(pid bigint) RETURNS void
    LANGUAGE sql AS $$
    UPDATE product.product p SET min_price = r.lo, max_price = r.hi
      FROM (SELECT min(product.shown_price(z.price, s.discount)) AS lo, max(product.shown_price(z.price, s.discount)) AS hi
              FROM product.product_sku s JOIN product.product_size z ON z.skuproduct_id = s.skuproduct_id
             WHERE s.product_id = pid AND z.price IS NOT NULL) r
     WHERE p.product_id = pid AND (p.min_price, p.max_price) IS DISTINCT FROM (r.lo, r.hi) $$;

CREATE OR REPLACE FUNCTION product.price_range_trigger() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    pid bigint;
    old_pid bigint;
BEGIN
    IF current_setting('product.price_range_trigger', true) = 'off' THEN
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
        PERFORM product.refresh_price_range(pid);
    END IF;
    IF old_pid IS NOT NULL AND old_pid IS DISTINCT FROM pid THEN
        PERFORM product.refresh_price_range(old_pid);
    END IF;
    RETURN NULL;
END $$;

DROP TRIGGER IF EXISTS trg_product_sku_price_range ON product.product_sku;
CREATE TRIGGER trg_product_sku_price_range
    AFTER INSERT OR UPDATE OF discount, product_id OR DELETE ON product.product_sku
    FOR EACH ROW EXECUTE FUNCTION product.price_range_trigger();

DROP TRIGGER IF EXISTS trg_product_size_price_range ON product.product_size;
CREATE TRIGGER trg_product_size_price_range
    AFTER INSERT OR UPDATE OF price, skuproduct_id OR DELETE ON product.product_size
    FOR EACH ROW EXECUTE FUNCTION product.price_range_trigger();

-- 상한이 있는 가격 검색('최저 ≤ 상한')을 카테고리 안에서 — 하한만이면 최고 칸은 인덱스 없이 거르기만(하한만은 넓은 띠라 드물지 않다).
CREATE INDEX IF NOT EXISTS idx_product_category_min_price
    ON product.product (category_id, min_price)
    WHERE status <> 'DELETED' AND min_price IS NOT NULL;
