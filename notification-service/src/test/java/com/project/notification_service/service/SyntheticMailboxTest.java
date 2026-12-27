package com.project.notification_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import tools.jackson.databind.json.JsonMapper;
import com.project.notification_service.domain.MailKind;
import com.project.notification_service.domain.MailMessage;
import com.project.notification_service.domain.MailStatus;
import com.project.notification_service.repository.MailMessageRepository;
import com.project.notification_service.repository.NotificationPreferenceRepository;
import com.project.notification_service.synthetic.SyntheticMailbox;
import com.project.notification_service.synthetic.SyntheticMailboxController;

/**
 * docs/133 §5-3 — 합성 우편함: 합성 계정의 메일은 SMTP 대신 Redis 우편함에, 읽기는 열쇠로만.
 * [JA] docs/133 §5-3 — 合成メールボックス: 合成アカウントのメールは SMTP の代わりに Redis のメールボックスへ、読み取りはキーでだけ。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("docs/133 P1-2 — 합성 우편함")
class SyntheticMailboxTest {

    private static final String KEY = "k".repeat(40);
    private static final String TO = "journey-20261224-01@synthetic.invalid";

    @Mock private MailMessageRepository mailMessageRepository;
    @Mock private NotificationPreferenceRepository preferenceRepository;
    @Mock private StringRedisTemplate redis;
    @Mock private ListOperations<String, String> list;

    private final List<String> stored = new ArrayList<>();
    private SyntheticMailPollutionTest.RecordingSender sender;

    @BeforeEach
    void setUp() {
        when(redis.opsForList()).thenReturn(list);
        when(list.leftPush(anyString(), anyString())).thenAnswer(inv -> {
            stored.add(0, inv.getArgument(1));
            return (long) stored.size();
        });
        when(list.range(anyString(), anyLong(), anyLong())).thenAnswer(inv -> List.copyOf(stored));
        when(preferenceRepository.findByUserId(any())).thenReturn(Optional.empty());
        sender = new SyntheticMailPollutionTest.RecordingSender();
    }

    private SyntheticMailbox mailbox(boolean enabled) {
        return new SyntheticMailbox(enabled, KEY, redis, com.project.common.json.PlainJson.MAPPER);
    }

    private MailDispatcher dispatcher(SyntheticMailbox mailbox) {
        MailService mailService = new MailService(mailMessageRepository, preferenceRepository, com.project.common.json.PlainJson.MAPPER);
        MailDispatcher d = new MailDispatcher(mailMessageRepository, preferenceRepository, mailService, sender);
        ReflectionTestUtils.setField(d, "batchSize", 50);
        ReflectionTestUtils.setField(d, "maxAttempts", 3);
        ReflectionTestUtils.setField(d, "paramsRetentionHours", 24);
        ReflectionTestUtils.setField(d, "retryBackoffMs", 60_000L);
        ReflectionTestUtils.setField(d, "retryBackoffMaxMs", 1_800_000L);
        d.setSyntheticMailbox(mailbox);
        return d;
    }

    private static MailMessage confirmMail(String to) {
        return MailMessage.builder()
                .toEmail(to)
                .recipientUserId(9001L)
                .kind(MailKind.REGISTRATION_CONFIRM)
                .params("{\"confirmationUrl\":\"https://shop.example.com/confirm?token=SYNTHETIC-T\"}")
                .locale("ko")
                .sourceEventId("evt-" + to)
                .build();
    }

    @Test
    @DisplayName("🔴 합성 계정의 인증 메일은 우편함에 — 발송기(SMTP) 0 · 링크가 그대로 · 행은 SENT")
    void syntheticMailGoesToMailbox() {
        MailMessage synthetic = confirmMail(TO);
        MailMessage demo = confirmMail("demo1@demo.invalid");
        MailMessage real = confirmMail("alice@example.com");
        when(mailMessageRepository.claimForSend(anyList(), anyInt(), any(), any())).thenReturn(List.of(synthetic, demo, real));

        dispatcher(mailbox(true)).dispatch();

        assertThat(sender.recipients).containsExactly("alice@example.com");
        assertThat(synthetic.getStatus()).isEqualTo(MailStatus.SENT);
        assertThat(demo.getStatus()).as("합성 밖의 .invalid 는 그대로 닫힌다").isEqualTo(MailStatus.FAILED);
        List<SyntheticMailbox.Mail> mails = mailbox(true).read(TO);
        assertThat(mails).hasSize(1);
        assertThat(mails.get(0).links()).containsExactly("https://shop.example.com/confirm?token=SYNTHETIC-T");
        assertThat(mails.get(0).subject()).isNotBlank();
        verify(list).trim("synthetic:mailbox:" + TO, 0, 19);
        verify(redis).expire("synthetic:mailbox:" + TO, Duration.ofHours(1));
    }

    @Test
    @DisplayName("🔴 스위치가 꺼져 있으면 우편함도 없다 — 합성 주소의 메일은 다른 .invalid 처럼 닫힌다")
    void disabledMailboxClosesSyntheticRows() {
        MailMessage synthetic = confirmMail(TO);
        when(mailMessageRepository.claimForSend(anyList(), anyInt(), any(), any())).thenReturn(List.of(synthetic));

        dispatcher(mailbox(false)).dispatch();

        assertThat(synthetic.getStatus()).isEqualTo(MailStatus.FAILED);
        assertThat(stored).isEmpty();
        assertThat(sender.recipients).isEmpty();
    }

    @Test
    @DisplayName("🔴 Redis 가 실패하면 재시도로 — 잃지 않고 SMTP 로도 새지 않는다")
    void redisFailureRetries() {
        MailMessage synthetic = confirmMail(TO);
        when(mailMessageRepository.claimForSend(anyList(), anyInt(), any(), any())).thenReturn(List.of(synthetic));
        doThrow(new IllegalStateException("redis down")).when(list).leftPush(anyString(), anyString());

        dispatcher(mailbox(true)).dispatch();

        assertThat(synthetic.getStatus()).isEqualTo(MailStatus.RETRYABLE);
        assertThat(sender.recipients).isEmpty();
    }

    @Test
    @DisplayName("🔴 큐: 우편함이 받는 합성 주소만 들어간다 — 다른 .invalid 는 여전히 들어가지 않는다")
    void enqueueOnlySyntheticInvalid() {
        MailService service = new MailService(mailMessageRepository, preferenceRepository, com.project.common.json.PlainJson.MAPPER);
        service.setSyntheticMailbox(mailbox(true));
        when(mailMessageRepository.findBySourceEventId(any())).thenReturn(Optional.empty());
        when(mailMessageRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        assertThat(service.enqueue("evt-s", TO, 9001L, MailKind.REGISTRATION_CONFIRM, Map.of(), "ko")).isPresent();
        assertThat(service.enqueue("evt-d", "demo1@demo.invalid", 7L, MailKind.REGISTRATION_CONFIRM, Map.of(), "ko")).isEmpty();

        MailService off = new MailService(mailMessageRepository, preferenceRepository, com.project.common.json.PlainJson.MAPPER);
        off.setSyntheticMailbox(mailbox(false));
        assertThat(off.enqueue("evt-s2", TO, 9001L, MailKind.REGISTRATION_CONFIRM, Map.of(), "ko")).isEmpty();
    }

    @Test
    @DisplayName("🔴 읽기는 열쇠로만 — 틀리면 · 없으면 · 꺼져 있으면 404, 합성 밖 주소는 400")
    void readNeedsTheKey() {
        stored.add("{\"subject\":\"s\",\"links\":[\"https://x/confirm?token=T\"],\"receivedAt\":\"2026-12-24T00:00:00Z\"}");
        SyntheticMailboxController on = new SyntheticMailboxController(mailbox(true));

        assertThat(on.read(TO, KEY).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(on.read(TO, KEY).getBody().get("mails")).hasSize(1);
        assertThat(on.read(TO, "wrong").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(on.read(TO, null).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(on.read("alice@example.com", KEY).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(new SyntheticMailboxController(mailbox(false)).read(TO, KEY).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(new SyntheticMailboxController(new SyntheticMailbox(true, "short", redis, com.project.common.json.PlainJson.MAPPER))
                .read(TO, "short").getStatusCode()).as("짧은 열쇠").isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("🔴 retention-days 설정이 보관 일수 필드에 묶여 있다 — 상수가 끼어들면 설정이 조용히 무시된다")
    void retentionDaysIsBound() throws Exception {
        Value v = MailDispatcher.class.getDeclaredField("retentionDays").getAnnotation(Value.class);
        assertThat(v).isNotNull();
        assertThat(v.value()).isEqualTo("${notification.mail.retention-days:90}");
        assertThat(MailDispatcher.class.getDeclaredField("UNDELIVERABLE_DETAIL").getAnnotation(Value.class)).isNull();
    }

    @Test
    @DisplayName("🔴 합성 계정(User-Synthetic)은 휴대폰 인증 SMS 를 받지 않는다")
    void syntheticCallerGetsNoSms() {
        VerificationService verification = mock(VerificationService.class);
        var controller = new com.project.notification_service.controller.NotificationController(
                null, verification, null);
        var request = new com.project.notification_service.dto.VerifyPhoneRequest("+821012345678", "KR");

        var res = controller.requestCode(9001L, "true", request);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(verification, never()).issue(any(), any(), eq(9001L));
    }
}
