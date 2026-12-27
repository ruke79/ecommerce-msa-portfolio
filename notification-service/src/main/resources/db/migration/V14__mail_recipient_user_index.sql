-- 메일 행을 받는 주소가 아니라 회원 id 로 찾는다(보안 감사 D7).
--
-- 주소 인덱스를 쓰는 질의는 없었다 — 개인정보의 사본만 하나 더 있었다. 탈퇴(user-deleted) 때 그 회원의 행을 지우는 질의가
-- 회원 id 로 찾는다.
-- [JA] メール行をアドレスではなく会員 id で探す。アドレスの索引を使うクエリは無く、個人情報の写しが一つ余分にあっただけ。
--      退会時にその会員の行を消すクエリが会員 id で探す。
--
-- ROLLBACK-SAFE: 인덱스만 바꾼다 — 옛 이미지도 그대로 뜬다.
DROP INDEX IF EXISTS notification.idx_mail_message_recipient;
CREATE INDEX IF NOT EXISTS idx_mail_message_recipient_user
    ON notification.mail_message (recipient_user_id, created_at);
