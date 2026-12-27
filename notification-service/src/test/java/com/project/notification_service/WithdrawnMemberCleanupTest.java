package com.project.notification_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.notification_service.domain.MailKind;
import com.project.notification_service.listener.UserDeletedListener;
import com.project.notification_service.service.MailService;
import com.project.notification_service.service.NotificationService;

/**
 * 탈퇴한 회원의 연락처를 지운다(보안 감사 D7) — 실제 PostgreSQL 에서 그 회원의 주소 · 번호만 사라진다.
 * [JA] 退会した会員の連絡先を消す — 実際の PostgreSQL でその会員のアドレス · 番号だけが消える。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest(properties = {
        "notification.mail.dispatch-initial-delay-ms=600000",
        "notification.sms.dispatch-initial-delay-ms=600000",
        "notification.mail.scrub-initial-delay-ms=600000"
})
@DisplayName("탈퇴 회원의 연락처 지우기(실제 PostgreSQL)")
class WithdrawnMemberCleanupTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("notificationdb").withUsername("product").withPassword("testpw");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "testpw");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "testpw");
        registry.add("spring.data.redis.ssl.enabled", () -> false);
        registry.add("eureka.client.enabled", () -> false);
        registry.add("eureka.client.register-with-eureka", () -> false);
        registry.add("eureka.client.fetch-registry", () -> false);
        registry.add("management.tracing.enabled", () -> false);
        registry.add("server.ssl.enabled", () -> false);
    }

    @Autowired UserDeletedListener listener;
    @Autowired MailService mailService;
    @Autowired NotificationService notifications;
    @Autowired JdbcTemplate jdbc;

    private void member(long userId) {
        notifications.rememberEmail(userId, "m" + userId + "@example.com");
        jdbc.update("update notification.notification_preference set phone_e164 = ?, phone_verified = true where user_id = ?",
                "+1500555" + userId, userId);
        mailService.enqueue("sent-" + userId, "m" + userId + "@example.com", userId, MailKind.PASSWORD_RESET, Map.of(), "ko");
        mailService.enqueue("wait-" + userId, "m" + userId + "@example.com", userId, MailKind.PASSWORD_RESET, Map.of(), "ko");
        jdbc.update("update notification.mail_message set status = 'SENT' where source_event_id = ?", "sent-" + userId);
        jdbc.update("insert into notification.phone_verification"
                + " (phone_e164, user_id, code_hash, attempts, consumed, expires_at, created_at, purpose)"
                + " values (?, ?, 'h', 0, false, now(), now(), 'PHONE')", "+1500555" + userId, userId);
    }

    private List<Integer> rows(long userId) {
        return List.of(
                jdbc.queryForObject("select count(*) from notification.mail_message where recipient_user_id = ?", Integer.class, userId),
                jdbc.queryForObject("select count(*) from notification.notification_preference where user_id = ?", Integer.class, userId),
                jdbc.queryForObject("select count(*) from notification.phone_verification where user_id = ?", Integer.class, userId));
    }

    @Test
    @DisplayName("🔴 user-deleted 를 받으면 메일(대기 포함) · 설정 · 번호 인증을 지우고 다른 회원 것은 그대로 — 다시 와도 같다")
    void erasesOnlyThatMember() {
        member(7001L);
        member(7002L);
        assertThat(rows(7001L)).containsExactly(2, 1, 1);

        listener.onUserDeleted(List.of("{\"userId\":7001,\"eventId\":\"user-deleted:7001\"}"), Map.of());
        listener.onUserDeleted(List.of("{\"userId\":\"7001\"}"), Map.of());

        assertThat(rows(7001L)).as("탈퇴한 회원").containsExactly(0, 0, 0);
        assertThat(rows(7002L)).as("다른 회원").containsExactly(2, 1, 1);
    }

    @Test
    @DisplayName("🔴 id 가 없으면 그 레코드만 실패로 알린다(DLT) — 앞의 것은 처리됐다")
    void missingIdGoesToDlt() {
        member(7003L);
        assertThatThrownBy(() -> listener.onUserDeleted(List.of("{\"userId\":7003}", "{}"), Map.of()))
                .isInstanceOfSatisfying(BatchListenerFailedException.class, e -> assertThat(e.getIndex()).isEqualTo(1));
        assertThat(rows(7003L)).containsExactly(0, 0, 0);
    }

    @Test
    @DisplayName("주소 인덱스는 없고 회원 id 인덱스가 있다(V14)")
    void indexIsByMember() {
        assertThat(jdbc.queryForList("select indexname from pg_indexes where schemaname = 'notification' and tablename = 'mail_message'",
                String.class)).contains("idx_mail_message_recipient_user").doesNotContain("idx_mail_message_recipient");
    }
}
