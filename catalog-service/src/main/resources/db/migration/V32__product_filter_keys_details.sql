-- 필터 키에 상세 메뉴(스타일 · 소재 · 성별)를 더한다 — 'd:<항목 소문자>=<값 소문자>'(V31 의 색상 · 사이즈와 같은 칸 · 같은 GIN, docs/106 §9).
-- 🐛 2026-12-04 실습 배포(1,000만): 카테고리 + 성별 Men 이 503(5초) — 브랜드가 없으면 상세 줄(성별 13.9만 · Men 3만)에서 출발해 상품을
--   하나씩 확인했다(차가운 캐시 11초 · 따뜻해도 0.7초). 카테고리 + 성별은 손님이 가장 흔히 쓰는 조합이다. 키에 넣으면 카테고리 인덱스와
--   GIN 의 교집합이다.
-- [JA] フィルターキーに詳細メニュー(スタイル · 素材 · 性別)を足す。カテゴリ + 性別 Men が 503(5 秒)だった — 詳細行から出発して商品を
--      一つずつ確かめていた。キーに入れればカテゴリのインデックスと GIN の積集合になる。
--
-- V31 은 실습에 적용됐다 — 고치지 않고(체크섬) 함수를 바꾸고 상세 표 트리거를 더한다. 이미 채운 칸에는 d: 키가 없다 — 스위치를 켜기 전에
-- ops/69 filterkeys 를 FILTERKEYS_ALL=1 로(빈 칸만이 아니라 모두). 상세를 대량으로 넣는 ops/69 details 는 트리거를 끄고 묶음마다 키를 다시 셈한다.
-- [JA] V31 は実習に適用済み — 直さず関数を替えて詳細テーブルのトリガーを足す。埋めた列には d: キーがない — FILTERKEYS_ALL=1 で埋め直す。
-- ROLLBACK-SAFE: 함수 교체 · 트리거 더하기만 — 옛 이미지는 칸을 읽지 않는다.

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
              WHERE s.product_id = pid
              UNION ALL
              SELECT 'd:' || lower(d.name) || '=' || lower(d.value)
              FROM product.product_details d
              WHERE d.product_id = pid AND d.name IN ('Style', 'Material', 'Gender') AND coalesce(d.value, '') <> '') k $$;

CREATE OR REPLACE FUNCTION product.refresh_filter_keys() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    pid bigint;
    old_pid bigint;
BEGIN
    IF current_setting('product.filter_keys_trigger', true) = 'off' THEN
        RETURN NULL;
    END IF;
    IF TG_TABLE_NAME IN ('product_sku', 'product_details') THEN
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

DROP TRIGGER IF EXISTS trg_product_details_filter_keys ON product.product_details;
CREATE TRIGGER trg_product_details_filter_keys
    AFTER INSERT OR UPDATE OF name, value, product_id OR DELETE ON product.product_details
    FOR EACH ROW EXECUTE FUNCTION product.refresh_filter_keys();
