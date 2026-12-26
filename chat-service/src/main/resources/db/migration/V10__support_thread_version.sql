-- 상담 스레드에 낙관적 잠금 버전(docs/62 §18).
--
-- 스레드는 읽고 → 검사하고 → 고쳐 쓴다(종료 · 반납 · 평가 · 메시지 요약). @DynamicUpdate 는 '다른 열' 끼리의 덮어쓰기만
-- 막는다 — 같은 열(status · awaiting_reply · rating)을 두 요청이 함께 고치면 뒤에 쓴 쪽이 앞의 결과를 덮었다:
-- 고객이 종료한 상담을 그 사이의 반납이 대기열로 되돌린다 · 끝난 상담에 '답변 필요' 가 켜진다 · 평가가 두 번 들어간다.
-- 이제 UPDATE 가 `WHERE version = ?` 를 달고 나가 뒤에 쓴 쪽이 실패한다(메시지는 다시 하고, 그 밖은 409).
--
-- ROLLBACK-SAFE: 열 추가 + 기본값. 옛 이미지는 이 열을 모른 채 그대로 읽고 쓴다(새 행은 기본값 0).
--
-- [JA] 相談スレッドに楽観ロックのバージョン。@DynamicUpdate は「別の列」同士の上書きしか防がない — 同じ列を二つのリクエストが
--      直すと後に書いた方が前の結果を上書きした(終了した相談が待機列に戻る・評価が二度入る)。今は後に書いた方が失敗する。
--      ROLLBACK-SAFE: 列の追加 + 既定値。

ALTER TABLE chat.support_thread ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;
