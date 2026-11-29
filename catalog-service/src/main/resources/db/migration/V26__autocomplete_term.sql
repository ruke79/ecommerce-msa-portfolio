-- 자동완성 사전의 원본(docs/105 §15) — 콜드 스타트 사전(카탈로그 낱말)과 바깥 데이터(Amazon ESCI 의 실제 검색어)를
-- ops/68 이 넣는다. autocomplete-service 는 이 표와 검색 기록의 제안 후보(SearchSuggestionCandidates)를 내부 경로
-- /api/internal/autocomplete/terms 로 읽어 Trie · ES 사전을 만든다 — 이 서비스가 사전의 진실을 갖고, 자동완성은 파생물만.
--
-- term 은 common SearchTerms.normalize 를 거친 모양(넣는 쪽 ops/tools/esci-data.py 가 같은 규칙). weight 는 순서용 점수 —
-- 빈도가 아니다(ESCI 에는 빈도가 없어 판정 수를, 카탈로그 낱말은 그 낱말이 든 상품 수를 쓴다, docs/105 §15-2).
-- source: catalog(카탈로그 낱말) · esci(ESCI 검색어) · manual(관리자).
--
-- ROLLBACK-SAFE: 새 표만 더한다 — 옛 이미지는 읽지도 쓰지도 않는다.
-- [JA] 自動補完辞書の元(docs/105 §15) — カタログの語と ESCI の実際の検索語を ops/68 が入れる。autocomplete-service は
--      この表と検索ログの提案候補を内部経路で読み Trie · ES の辞書を作る。新しい表を足すだけ。

CREATE TABLE IF NOT EXISTS product.autocomplete_term (
    term       varchar(100) NOT NULL,
    locale     varchar(8)   NOT NULL DEFAULT 'en',
    weight     integer      NOT NULL DEFAULT 1 CHECK (weight > 0),
    source     varchar(16)  NOT NULL CHECK (source IN ('catalog', 'esci', 'manual')),
    updated_at timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (term, locale)
);
