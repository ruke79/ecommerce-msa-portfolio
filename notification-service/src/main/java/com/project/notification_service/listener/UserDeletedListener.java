package com.project.notification_service.listener;

import java.util.List;
import java.util.Map;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.messaging.handler.annotation.Headers;
import org.springframework.stereotype.Component;

import com.project.common.outbox.OutboxTraceContext;
import com.project.notification_service.service.WithdrawnMemberCleanup;

import lombok.RequiredArgsConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 탈퇴 최종 처리({@code user-deleted} — 회원 id 뿐)를 받아 그 회원의 연락처를 지운다({@link WithdrawnMemberCleanup}).
 *
 * <p>id 가 없는 레코드는 고칠 수 없으니 실패로 보고해 DLT 로 격리한다 — 조용히 넘기면 주소가 남은 줄 아무도 모른다.
 *
 * <p>[JA] 退会の最終処理(会員 id のみ)を受け、その会員の連絡先を消す。id の無いレコードは失敗として DLT に隔離する。
 */
@Component
@RequiredArgsConstructor
public class UserDeletedListener {

    private final WithdrawnMemberCleanup cleanup;
    private final JsonMapper objectMapper;
    /** 레코드 헤더의 traceparent 로 보낸 쪽의 추적을 이어받는다(docs/51 §4h). [JA] レコードヘッダーの traceparent で送り側のトレースを引き継ぐ。 */
    private final OutboxTraceContext outboxTraceContext;

    @KafkaListener(id = "notification-user-deleted", topics = "user-deleted",
                   containerFactory = "notificationListenerContainerFactory")
    public void onUserDeleted(List<String> messages, @Headers Map<String, Object> kafkaHeaders) {
        for (int i = 0; i < messages.size(); i++) {
            try (OutboxTraceContext.TraceScope trace = outboxTraceContext.openFrom(
                    OutboxTraceContext.recordHeaders(kafkaHeaders, i), "receive user-deleted")) {
                cleanup.erase(userId(objectMapper.readTree(messages.get(i))));
            } catch (Exception e) {
                throw new BatchListenerFailedException("user-deleted(notification) 처리 실패", e, i);
            }
        }
    }

    private static long userId(JsonNode event) {
        // TSID 는 JSON 숫자로 온다. 문자열로 오는 경우도 받는다.
        // [JA] TSID は JSON の数値で来る。文字列で来る場合も受ける。
        String id = event.path("userId").asString("");
        if (!id.matches("\\d+")) {
            throw new IllegalArgumentException("userId 가 없는 user-deleted 이벤트");
        }
        return Long.parseLong(id);
    }
}
