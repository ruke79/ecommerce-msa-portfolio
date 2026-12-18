package com.project.common.exception;

import lombok.Getter;

/**
 * {@link ErrorCode} 를 담는 예외 — <b>{@code getMessage()} 는 {@link ErrorCode#getDetail()} 이다.</b>
 *
 * <p>Lombok 의 {@code @AllArgsConstructor} 는 필드만 대입하고 {@code super(message)} 를
 * <b>부르지 않는다</b> — 그것으로 만들면 예외 자체에 메시지가 없어, {@code e.getMessage()} 를 응답 본문에 넣는 곳은
 * {@code {"message": null}} 을 내고 로그의 스택트레이스 첫 줄도 클래스 이름뿐이 된다.
 *
 * <p>그래서 생성자를 직접 쓰고 {@code detail} 을 {@code super} 로 올린다. {@code errorCode} 는 그대로 남으므로
 * 코드로 분기하던 곳은 영향이 없다.
 *
 * <p>[JA] 🐛 <b>{@code getMessage()} が常に {@code null} だった。</b>
 * 以前は {@code @Getter @AllArgsConstructor} で {@code errorCode} フィールドだけを持つクラスだった。Lombok の {@code @AllArgsConstructor} はフィールドを代入するだけで
 * {@code super(message)} を<b>呼ばない。</b>そのためいくら詳しい {@link ErrorCode#getDetail()} を入れても例外自体にはメッセージがなかった。{@code e.getMessage()} を
 * 応答本文に入れる箇所が複数あり、画面には {@code {"message": null}} が出て、ログのスタックトレースの先頭行も {@code com.project.common.exception.CustomException}
 * だけだった — 何がなぜ失敗したのかがどこにもなかった。
 * {@code detail} を {@code super} に渡す。{@code errorCode} はそのまま残るので、コードで分岐していた箇所には影響がない。
 */
@Getter
public class CustomException extends RuntimeException {

    private final ErrorCode errorCode;

    public CustomException(ErrorCode errorCode) {
        super(errorCode == null ? null : errorCode.getDetail());
        this.errorCode = errorCode;
    }
}
