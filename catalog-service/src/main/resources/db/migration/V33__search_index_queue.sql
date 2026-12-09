-- 검색 색인 대기열(docs/112 §6-1) — 상품을 바꾼 트랜잭션이 같은 트랜잭션에 "이 상품을 다시 색인" 한 줄을 남기고, 릴레이
-- (SearchIndexRelay)가 ES 에 반영한 뒤 지운다. 예전에는 저장 직후 ES 에 바로 썼다 — ES 가 잠깐 닿지 않으면 경고 로그만 남고
-- 다음 전체 재색인까지 검색이 낡았다(재시도 · 대사 없음). 로드맵 브랜치의 V25 를 옮겼다 — 이 브랜치의
-- V25 는 search_log 라 번호가 V33 이다.
--
-- 상품마다 한 줄(product_id 기본 키) — 같은 상품을 여러 번 바꾸면 줄이 늘지 않고 enqueued_at 만 새로 쓴다. claimed_until 은 릴레이
-- 하나가 맡은 동안의 리스, attempts · next_attempt_at 은 실패 뒤의 물러서기, last_error 는 마지막 실패의 종류.
-- 쓰기 비용은 행 수십 바이트 — 필터 키(V31)처럼 상품 행 전체를 고쳐 쓰지 않는다(WAL 16KB/상품 → 수십 바이트).
--
-- ROLLBACK-SAFE: 표만 더한다. 옛 코드는 이 표를 모른다. ES 가 없는 배포(SEARCH_ENGINE=postgres)는 이 표에 쓰지 않는다 — 비어 있다.
-- [JA] 検索索引キュー — 商品を変えたトランザクションが同じトランザクションに一行残し、リレーが ES に反映して消す。表を足すだけ。

CREATE TABLE IF NOT EXISTS product.search_index_queue (
    product_id      bigint       PRIMARY KEY,
    enqueued_at     timestamp    NOT NULL DEFAULT now(),
    attempts        integer      NOT NULL DEFAULT 0,
    next_attempt_at timestamp    NOT NULL DEFAULT now(),
    claimed_until   timestamp,
    last_error      varchar(300)
);

CREATE INDEX IF NOT EXISTS idx_search_index_queue_due ON product.search_index_queue (next_attempt_at);
