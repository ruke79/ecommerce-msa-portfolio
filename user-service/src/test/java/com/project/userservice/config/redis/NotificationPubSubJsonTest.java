package com.project.userservice.config.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;

import com.project.common.json.PlainJson;
import com.project.userservice.model.Notification;

/**
 * 파드 사이 알림(pub/sub {@code sse})의 JSON — 배포 중 새 파드가 보낸 것을 옛 파드(Jackson 2)가, 옛 파드가 보낸 것을 새 파드가 받는다
 * (docs/104 §2-3-3). 받는 쪽은 글자를 그대로 읽어 {@code Notification} 으로 푼다({@code NotificationService.redisContainer}).
 *
 * <p>[JA] Pod 間通知(pub/sub)の JSON — デプロイ中、新しい Pod が送ったものを古い Pod(Jackson 2)が、古い Pod が送ったものを新しい Pod が
 * 受け取る。受け取る側は文字列をそのまま読んで {@code Notification} にする。
 */
@DisplayName("파드 사이 알림 직렬화 — Jackson 2 파드와 같은 바이트")
class NotificationPubSubJsonTest {

    /** Jackson 2 파드가 보내던 모양(2026-12-27, 전환 직전의 직렬화기로 만든 것) — 고치지 않는다. [JA] Jackson 2 の Pod が送っていた形 — 直さない。 */
    private static final String SENT_BY_JACKSON2 = "{\"version\":null,\"createdAt\":[2026,12,24,1,2,3],\"createdBy\":null,\"updatedAt\":null,"
            + "\"updatedBy\":null,\"id\":null,\"email\":\"7\",\"sessionId\":\"s-1\",\"message\":\"주문이 접수되었습니다\",\"read\":false}";

    private static Notification notification() {
        Notification n = new Notification("주문이 접수되었습니다", "7", "s-1");
        n.setCreatedAt(LocalDateTime.of(2026, 12, 24, 1, 2, 3));
        return n;
    }

    /** 전환 전의 파드가 쓰던 직렬화기 그대로 — Jackson 2 를 걷어낼 때(5단계) 이것을 쓰는 시험과 함께 지운다. [JA] 移行前の Pod のシリアライザそのまま — 第 5 段階で消す。 */
    private static GenericJackson2JsonRedisSerializer jackson2Pod() {
        com.fasterxml.jackson.databind.ObjectMapper old = new com.fasterxml.jackson.databind.ObjectMapper();
        old.registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule());
        old.configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return new GenericJackson2JsonRedisSerializer(old);
    }

    @Test
    @DisplayName("🔴 보내는 바이트가 Jackson 2 파드의 것과 같다 — 시각은 배열 · 프로퍼티 순서 그대로")
    void sendsTheSameBytes() {
        GenericJacksonJsonRedisSerializer now = RedisSslConfig.pubSubValueSerializer();

        assertThat(new String(now.serialize(notification()), StandardCharsets.UTF_8)).isEqualTo(SENT_BY_JACKSON2);
        assertThat(new String(jackson2Pod().serialize(notification()), StandardCharsets.UTF_8)).as("고정한 바이트가 옛 직렬화기의 것인가")
                .isEqualTo(SENT_BY_JACKSON2);
    }

    @Test
    @DisplayName("받는 쪽 — Jackson 2 파드가 보낸 글자를 Notification 으로 읽는다(시각 배열 포함)")
    void receivesWhatJackson2Sent() {
        // 서비스 매퍼처럼 모르는 필드를 무시한다 — 엔티티에는 read 를 받는 세터가 없다(보내는 값은 늘 false)
        // [JA] サービスのマッパーのように未知のフィールドを無視する — エンティティには read を受けるセッターが無い(送る値は常に false)
        Notification read = PlainJson.MAPPER.rebuild().disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build()
                .readValue(SENT_BY_JACKSON2, Notification.class);

        assertThat(read.getMessage()).isEqualTo("주문이 접수되었습니다");
        assertThat(read.getSessionId()).isEqualTo("s-1");
        assertThat(read.getCreatedAt()).isEqualTo(LocalDateTime.of(2026, 12, 24, 1, 2, 3));
    }

    @Test
    @DisplayName("문자열 하나(로그인 해제 알림의 사용자 id)는 따옴표 붙은 JSON 글자로 나간다 — 받는 쪽이 따옴표를 뗀다")
    void stringPayloadKeepsItsShape() {
        assertThat(new String(RedisSslConfig.pubSubValueSerializer().serialize("42"), StandardCharsets.UTF_8)).isEqualTo("\"42\"");
        assertThat(new String(jackson2Pod().serialize("42"), StandardCharsets.UTF_8)).isEqualTo("\"42\"");
    }
}
