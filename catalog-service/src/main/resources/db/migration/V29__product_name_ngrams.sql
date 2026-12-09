-- 상품 이름의 2글자 조각(2-gram) 배열 — 이름 · 한국어 · 일본어 별칭을 한 칸 · 한 GIN 인덱스로 찾는다(docs/105 §16-1).
-- 🐛 2026-12-02 운영(상품 200만): 이름 검색이 trigram 인덱스 셋(이름 · name_ko · name_ja)을 두고도 드문 말은 표를 끝까지 읽어 20초 넘음 ·
--   매일 시험 503 86% — 우선 '먼저 순서 없이 읽기'(SearchService.probeNameMatches)로 막았다. 남은 것: trigram 은 3글자 조각이라 2글자 말
--   (가방 · 財布 · tv)에는 인덱스를 못 써 '짧은 검색어' 상한(→ 더 길게 입력)으로 넘겼다.
--   200만 줄 비교(2026-12-03 — trgm GIN · GiST · 2-gram 배열 · pg_bigm · RUM · btree_gin 복합): 2-gram 배열 GIN 이 2글자 말 최악 0.04초 ·
--   3글자 이상 0.76초 · 인덱스 266MB(trgm 셋 533MB) — pg_bigm 은 PostgreSQL 이미지를 바꿔야 하고 2글자 최악 2.1초, RUM 은 쓰기 4배.
-- [JA] 商品名の 2 文字断片(2-gram)配列 — 名前 · 韓国語 · 日本語の別名を 1 列 · 1 つの GIN で探す。2 文字の語(가방 · 財布 · tv)も索引で引ける。
--
-- 채우기: 트리거가 INSERT · 이름 · 별칭 UPDATE 마다(앱 · 일괄 등록 · ops/69 names 모두). 있는 상품은 ops/69 ngrams(묶음 · 디스크 점검 · VACUUM).
-- 검색은 catalog.search.name-ngrams(CATALOG_SEARCH_NAME_NGRAMS, 기본 false)를 켤 때만 이 칸을 쓴다 — 채우기 전에 켜면 빈 칸(NULL) 상품이 빠진다.
-- [JA] 既存商品は ops/69 ngrams で埋める。検索は catalog.search.name-ngrams を有効にしたときだけこの列を使う(埋める前に有効にすると NULL の商品が漏れる)。
--
-- 보통의 CREATE INDEX(V27 · V28 과 같은 까닭 — CONCURRENTLY 는 Flyway 의 다른 연결을 기다려 기동이 멈춘다). 새 칸은 모두 NULL 이라
-- 인덱스는 거의 비어 있다 — 운영 200만에서 표를 한 번 읽는 몇 초, 그동안 상품 쓰기만 기다린다.
-- ROLLBACK-SAFE: 칸 · 함수 · 트리거 · 인덱스를 더하기만 — 옛 이미지는 칸을 읽지 않고, 트리거는 옛 이미지의 쓰기에도 칸을 채운다.

-- 2글자씩(공백 포함) 겹쳐 자른 조각의 중복 없는 배열. 한 글자면 빈 배열(@> '{}' 는 늘 참 — 거르지 못한다, 검색 쪽이 한 글자를 막는다).
-- [JA] 2 文字ずつ重ねて切った断片の重複なし配列。1 文字なら空配列。
CREATE OR REPLACE FUNCTION product.name_bigrams(value text) RETURNS text[]
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
    AS $$ SELECT coalesce(array_agg(DISTINCT substr(value, i, 2)), '{}')
          FROM generate_series(1, greatest(char_length(value) - 1, 0)) AS i $$;

-- 상품 한 줄의 조각 — 이름 · 별칭을 search_key(NFKC + 소문자, V23)로 맞춘 뒤 공백으로 이어 자른다.
CREATE OR REPLACE FUNCTION product.product_name_ngrams(name text, name_ko text, name_ja text) RETURNS text[]
    LANGUAGE sql IMMUTABLE PARALLEL SAFE
    AS $$ SELECT product.name_bigrams(product.search_key(concat_ws(' ', name, name_ko, name_ja))) $$;

ALTER TABLE product.product ADD COLUMN IF NOT EXISTS name_ngrams text[];

CREATE OR REPLACE FUNCTION product.fill_name_ngrams() RETURNS trigger
    LANGUAGE plpgsql AS $$
BEGIN
    NEW.name_ngrams := product.product_name_ngrams(NEW.name, NEW.name_ko, NEW.name_ja);
    RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS trg_product_name_ngrams ON product.product;
CREATE TRIGGER trg_product_name_ngrams
    BEFORE INSERT OR UPDATE OF name, name_ko, name_ja ON product.product
    FOR EACH ROW EXECUTE FUNCTION product.fill_name_ngrams();

CREATE INDEX IF NOT EXISTS idx_product_name_ngrams
    ON product.product USING gin (name_ngrams)
    WHERE status <> 'DELETED';
