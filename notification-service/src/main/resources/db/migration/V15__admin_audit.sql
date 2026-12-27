-- 관리자 감사 — 누가 · 언제 · 무엇을 · 결과(보안 감사 D1, docs/140). 앱은 쌓기만 하고, 고치기 · 지우기는 트리거가 거절한다.
-- 작업 하나 = 두 줄: 실행 전 ATTEMPT, 끝난 뒤 RESULT(같은 request_id). RESULT 가 없으면 중간에 끊긴 작업이다.
-- 비밀번호 · 이메일 · IP · 자유 입력 사유는 담지 않는다.
-- [JA] 管理者監査 — 誰が · いつ · 何を · 結果。追記だけで、更新 · 削除はトリガーが拒否する。一つの操作 = 二行(実行前 ATTEMPT、終了後 RESULT)。
-- [JA] RESULT がなければ途中で切れた操作。パスワード · メール · IP · 自由入力の理由は入れない。
--
-- ROLLBACK-SAFE: 새 표 하나뿐이다 — 옛 이미지는 이 표를 모른다.
CREATE TABLE notification.admin_audit (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at timestamptz  NOT NULL DEFAULT clock_timestamp(),
    request_id  uuid         NOT NULL,
    phase       varchar(8)   NOT NULL CHECK (phase IN ('ATTEMPT', 'RESULT')),
    actor_id    varchar(64)  NOT NULL,
    action      varchar(64)  NOT NULL,
    target      varchar(200),
    detail      varchar(200),
    outcome     varchar(8)   CHECK (outcome IN ('OK', 'REJECTED', 'FAILED')),
    http_status integer,
    error       varchar(120),
    trace_id    varchar(64),
    CONSTRAINT admin_audit_once UNIQUE (request_id, phase),
    CONSTRAINT admin_audit_result_has_outcome CHECK ((phase = 'RESULT') = (outcome IS NOT NULL))
);

CREATE INDEX admin_audit_actor_idx  ON notification.admin_audit (actor_id, occurred_at);
CREATE INDEX admin_audit_target_idx ON notification.admin_audit (target, occurred_at);

CREATE FUNCTION notification.admin_audit_append_only() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'admin_audit is append-only: % is not allowed', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER admin_audit_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON notification.admin_audit
    FOR EACH STATEMENT EXECUTE FUNCTION notification.admin_audit_append_only();
