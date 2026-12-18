package com.project.chat_service.common.exception.handler;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 오류 응답 본문. {@code @Getter} 로 내보낸다 — 없으면 Jackson 이 private 필드를 읽지 못해 직렬화에 실패한다
 * ("No serializer found for class ApiResponse", docs/58).
 * [JA] エラー応答の本文。{@code @Getter} で公開する — ないと Jackson が private フィールドを読めずシリアル化に失敗する("No serializer found for class ApiResponse", docs/58)。
 */
@Getter
@RequiredArgsConstructor
public class ApiResponse
{

    private final ApiStatus status;
    private final String message;
    private final String errorCodeName;
    private final Object data;

    public static ApiResponse success(Object data) {
        return new ApiResponse(ApiStatus.SUCCESS, null, null, data);
    }
    public static ApiResponse error(String message, String errorCodeName) {
        return new ApiResponse(ApiStatus.ERROR, message, errorCodeName, null);
    }
}
