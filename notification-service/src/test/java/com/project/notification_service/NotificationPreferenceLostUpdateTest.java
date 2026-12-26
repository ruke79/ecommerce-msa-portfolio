package com.project.notification_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.notification_service.domain.NotificationPreference;
import com.project.notification_service.repository.NotificationPreferenceRepository;
import com.project.notification_service.service.NotificationService;

/**
 * 알림 설정 — 읽고 · 고치고 · 쓰는 사이에 다른 요청이 커밋한 것을 덮어쓰지 않는다(실제 PostgreSQL, docs/62 §18).
 *
 * <p>🐛 예전: 설정 행의 UPDATE 는 <b>모든 열</b>을 다시 쓴다. '문자 받기' 를 끄는 요청이 설정을 읽은 뒤 · 쓰기 전에 다른 요청이
 * 전화번호를 지우면, 끄는 요청의 UPDATE 가 읽었던 옛 값으로 번호 · 인증 표시를 되살렸다 — 지운 번호로 문자가 다시 나간다.
 * 이제 {@code @Version}(V10) — 뒤에 쓰는 쪽이 실패하고(409 · 리스너는 다시 한다) 지운 것은 지운 채로 남는다.
 *
 * <p>[JA] 通知設定 — 読んで・直して・書く間に別のリクエストがコミットしたものを上書きしない(実 PostgreSQL)。以前は UPDATE が全列を
 *      書き直すため、「SMS 受信」を切るリクエストが、その間に削除された電話番号を古い値で復活させた。今は @Version。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest(properties = {
        // 스케줄러가 시험 중 DB 를 건드리지 않게. [JA] スケジューラーが試験中に DB に触れないように。
        "notification.mail.dispatch-initial-delay-ms=600000",
        "notification.sms.dispatch-initial-delay-ms=600000",
        "notification.mail.scrub-initial-delay-ms=600000"
})
@DisplayName("알림 설정 — 사이에 커밋된 변경을 덮어쓰지 않는다(@Version, 실제 PostgreSQL)")
class NotificationPreferenceLostUpdateTest {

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

    @Autowired NotificationService service;
    @Autowired NotificationPreferenceRepository preferences;
    @Autowired PlatformTransactionManager txManager;

    private void committedInBetween(long userId, java.util.function.Consumer<NotificationPreference> other) {
        TransactionTemplate requiresNew = new TransactionTemplate(txManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        requiresNew.executeWithoutResult(s -> other.accept(preferences.findByUserId(userId).orElseThrow()));
    }

    @Test
    @DisplayName("🔴 '문자 받기' 를 끄는 사이에 지운 전화번호가 되살아나지 않는다(예전: 옛 값으로 모든 열을 다시 썼다)")
    void aToggleDoesNotBringBackAPhoneRemovedInBetween() {
        long userId = 8101L;
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.executeWithoutResult(s -> service.preferenceOf(userId).confirmPhone("+15005550006", "US"));

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            NotificationPreference mine = preferences.findByUserId(userId).orElseThrow();
            assertThat(mine.isPhoneVerified()).isTrue();
            committedInBetween(userId, NotificationPreference::removePhone);
            mine.setSmsEnabled(false);
        })).isInstanceOf(OptimisticLockingFailureException.class);

        NotificationPreference after = preferences.findByUserId(userId).orElseThrow();
        assertThat(after.getPhoneE164()).as("지운 번호").isNull();
        assertThat(after.isPhoneVerified()).isFalse();
    }

    @Test
    @DisplayName("🔴 겹치지 않으면 그대로 된다 — 설정 변경 · 주소 기록 · 번호 확인이 차례로 버전을 올린다")
    void sequentialWritesStillWork() {
        long userId = 8102L;
        service.updatePreferences(userId, "a@example.invalid", java.util.Map.of("smsEnabled", false));
        service.rememberEmail(userId, "b@example.invalid");
        service.updatePreferences(userId, "b@example.invalid", java.util.Map.of("emailEnabled", false, "smsEnabled", true));

        NotificationPreference after = preferences.findByUserId(userId).orElseThrow();
        assertThat(after.isSmsEnabled()).isTrue();
        assertThat(after.isEmailEnabled()).isFalse();
        assertThat(after.getEmail()).isEqualTo("b@example.invalid");
        assertThat(after.getVersion()).as("고칠 때마다 오른다").isGreaterThanOrEqualTo(3L);
    }
}
