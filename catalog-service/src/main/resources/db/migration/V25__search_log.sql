-- 검색 기록 집계(docs/103 §3 단계 0 · docs/105 §3 단계 1) — 화면이 보낸 검색 비컨을 catalog 컨슈머가 묶어 쌓는다.
--
-- 원시 이벤트는 Kafka 토픽 search-performed 의 보존에만 있다. 여기에는 집계만 — 검색어 · 날짜 · 횟수, 그리고 서로 다른
-- 출처를 세기 위한 (주, 검색어, 출처 해시). 출처 해시는 손님 IP 를 주마다 바뀌는 비밀 소금(Redis, 15일 뒤 사라짐)으로
-- HMAC 한 앞 16바이트다 — IP 원문은 어디에도 없고, 소금이 사라진 주의 해시는 다시 IP 로 이을 수 없다.
-- 사용자 id 는 싣지 않는다.
--
-- 날짜 파티션 대신 PK 첫 열이 날짜다 — 보존은 매일 DELETE ... WHERE day < ?(SearchLogRetention). 하루 검색어 수천 줄
-- 규모라 파티션 유지 잡을 따로 두지 않는다; 하루 수십만 줄이 되면 월 파티션으로 옮긴다(docs/103 §3).
--
-- ROLLBACK-SAFE: 새 표만 더한다 — 옛 이미지는 읽지도 쓰지도 않는다.
-- [JA] 検索ログの集計 — 画面が送った検索ビーコンを catalog のコンシューマがまとめて積む。原始イベントは Kafka の保存期間にだけある。
--      出所ハッシュは客の IP を週ごとに変わる秘密の塩(Redis、15 日で消える)で HMAC したもの — IP の原文はどこにもない。
--      新しい表を足すだけ(旧イメージは読まない)。

CREATE TABLE IF NOT EXISTS product.search_term_daily (
    day          date         NOT NULL,
    term         varchar(100) NOT NULL,
    searches     integer      NOT NULL DEFAULT 0,
    zero_results integer      NOT NULL DEFAULT 0,
    PRIMARY KEY (day, term)
);

-- 제안 후보의 조건 '서로 다른 출처 N 개 이상' 을 센다 — 같은 주 안에서만 같은 IP 가 같은 해시다.
-- [JA] 提案候補の条件「異なる出所 N 個以上」を数える — 同じ週の中でだけ同じ IP が同じハッシュになる。
CREATE TABLE IF NOT EXISTS product.search_term_origin (
    week   date         NOT NULL,
    term   varchar(100) NOT NULL,
    origin char(32)     NOT NULL,
    PRIMARY KEY (week, term, origin)
);

-- 제안에 절대 나오면 안 되는 낱말 — 그 낱말을 포함하는 검색어는 후보에서 빠진다(관리자가 고친다).
-- [JA] 提案に決して出てはいけない語 — その語を含む検索語は候補から外れる(管理者が編集する)。
CREATE TABLE IF NOT EXISTS product.search_blocklist (
    term     varchar(100) PRIMARY KEY,
    reason   varchar(200),
    added_at timestamptz  NOT NULL DEFAULT now()
);
