package com.project.common.domain.exception;

/**
 * 요청은 맞지만 <b>지금 상태에서는</b> 할 수 없다 — 응답은 409, 문구는 사람에게 그대로 보인다(docs/57 §15).
 *
 * <p>{@link IllegalStateException} 은 "SHA-256 을 쓸 수 없다", "시퀀스가 10번 충돌했다" 같은 <b>운영자용</b> 문구에도 쓰여,
 * 응답 문구 허용 목록({@code ClientMessage})이 그것으로는 둘을 가르지 못한다. 사람에게 보일 상태 충돌은 이 예외로, 운영자용은
 * {@code IllegalStateException} 으로 — 허용 목록에는 {@code IllegalStateException} 이 없다.
 *
 * <p>[JA] リクエスト自体は正しいが<b>今の状態では</b>実行できない — レスポンスは 409、文言は人にそのまま見せる(docs/57 §15)。
 *
 * <p>{@link IllegalStateException} は「SHA-256 が使えない」「シーケンスが 10 回衝突した」といった<b>オペレーター向け</b>の文言にも
 * 使われ、レスポンス文言の許可リスト({@code ClientMessage})はそれでは両者を区別できない。人に見せる状態の衝突はこの例外で、
 * オペレーター向けは {@code IllegalStateException} で — 許可リストに {@code IllegalStateException} はない。
 */
public class StateConflictException extends DomainException {

    public StateConflictException(String message) {
        super(message);
    }
}
