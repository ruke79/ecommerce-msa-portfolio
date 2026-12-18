package com.project.chat_service.common.exception.handler;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.NoSuchElementException;

import com.project.common.exception.ClientMessage;

import lombok.extern.slf4j.Slf4j;

/**
 * 🔒 {@code e.getMessage()} 를 그대로 싣지 않는다 — 500 이면 MongoDB·Redis 예외의 문구(호스트·쿼리·필드)가 클라이언트로
 * 간다. 문구는 {@link ClientMessage} 가 허용한 것만, 원래 문구는 로그로(docs/57 §1).
 * [JA] 🔒 {@code e.getMessage()} をそのまま載せない — 500 なら MongoDB・Redis 例外の文言(ホスト・クエリ・フィールド)がクライアントに行く。文言は {@link ClientMessage} が許したものだけ、元の文言はログへ(docs/57 §1)。
 */
@Slf4j
@RestControllerAdvice
// chat 은 com.project.common 도 스캔해 common 의 CustomRestExceptionHandler 도 함께 등록된다. chat 의 것을 먼저 보고
// (아는 예외만), 나머지는 common 이 맡는다 — 여기서 Exception 전체를 받으면 잘못된 요청(타입 불일치 · 필수 값 누락 · 깨진 JSON ·
// 405 · 415)이 모두 500 + ERROR 로그가 된다.
// [JA] chat は common もスキャンするので common の処理器も登録される。chat のものを先に(知っている例外だけ)、残りは common に任せる
//      — ここで Exception 全体を受けると不正なリクエストがすべて 500 になる。
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ExceptionResponseHandler {
    @ExceptionHandler({IllegalArgumentException.class, NoSuchElementException.class})
    public ResponseEntity<ApiResponse> handleCommonException(Exception e) {
        log.info("요청 거절: {}: {}", e.getClass().getName(), e.getMessage());
        return ResponseEntity.badRequest().body(ApiResponse.error(ClientMessage.of(e), "002"));
    }


    /**
     * 우리가 사람에게 쓴 문구의 도메인 예외(채팅방 없음·회원 정보 없음 등) — 400 과 그 문구. {@code IllegalStateException} 으로
     * 던지면 500 "서버 오류" 로 떨어진다(docs/57 §15).
     * [JA] 人向けに書いた文言のドメイン例外(チャットルームなし・会員情報なし等) — 400 とその文言。{@code IllegalStateException} で投げると 500 "サーバーエラー" になる(docs/57 §15)。
     */
    @ExceptionHandler(com.project.common.domain.exception.DomainException.class)
    public ResponseEntity<ApiResponse> handleDomainException(com.project.common.domain.exception.DomainException e) {
        log.info("요청 거절: {}", e.getMessage());
        return ResponseEntity.badRequest().body(ApiResponse.error(ClientMessage.of(e), "002"));
    }

    @ExceptionHandler(CustomException.class)
    public ResponseEntity<ApiResponse> handleCustomException(CustomException e) {
        ErrorCode errorCode = e.getErrorCode();
        HttpStatus status = errorCode.getHttpStatus();
        String detail = errorCode.getDetail();
        String errorCodeName = errorCode.getErrorCode();

        return ResponseEntity
                .status(status)
                .body(ApiResponse.error(detail, errorCodeName));

    }
}
