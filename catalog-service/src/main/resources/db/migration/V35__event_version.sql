-- 기획전의 낙관적 락 버전.
--
-- 🐛 관리자 수정은 행을 읽어 고친 뒤 모든 열을 쓴다. 그 사이 스케줄러가 시작시키거나(SCHEDULED → ACTIVE) 다른 관리자가
-- 즉시 종료하면, 나중 저장이 읽어 둔 옛 상태로 되돌렸다 — 할인이 꺼지거나 끝낸 기획전이 되살아났다.
-- [JA] 管理者の更新は行を読んで全列を書くため、その間に変わった状態(開始 · 即時終了)を古い値へ戻していた。
--
-- DEFAULT 0 을 남긴다 — 배포 중 옛 이미지의 INSERT 는 이 열을 모른다.
-- ROLLBACK-SAFE: 열을 더하기만 한다. 옛 이미지는 읽지도 쓰지도 않는다.
ALTER TABLE content.event ADD COLUMN IF NOT EXISTS version bigint NOT NULL DEFAULT 0;
