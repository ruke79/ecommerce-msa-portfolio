package com.project.notification_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import tools.jackson.databind.json.JsonMapper;
import com.project.notification_service.domain.MailKind;
import com.project.notification_service.domain.MailMessage;
import com.project.notification_service.domain.MailStatus;
import com.project.notification_service.mail.EmailAddresses;
import com.project.notification_service.mail.MailResult;
import com.project.notification_service.mail.MailSender;
import com.project.notification_service.repository.MailMessageRepository;
import com.project.notification_service.repository.NotificationPreferenceRepository;

/**
 * docs/133 §5-3 — {@code .invalid} 주소(합성 · 데모 · 탈퇴 익명화)로 가는 메일은 SMTP 로 가지 않는다.
 * [JA] docs/133 §5-3 — .invalid 宛(合成 · デモ · 退会匿名化)のメールは SMTP へ行かない。
 *
 * <p>P0(§7-1 ④ · ⑤)에서는 '50통이 모두 발송기로 간다' 를 적었다 — P1 에서 기대값을 뒤집었다.
 * [JA] P0 では「50 通がすべて送信器へ行く」を書いていた — P1 で期待値を反転した。
 *
 * <p>운영 발송기는 {@code SmtpMailSender} 다. 배달될 수 없는 주소로 매일 수십 통을 보내면 하드 바운스 비율이
 * 오르고, 발신 도메인 평판이 떨어져 진짜 손님의 확인 메일이 스팸함으로 간다({@code EmailAddresses} 머리말).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("docs/133 P1 — .invalid 메일은 SMTP 로 가지 않는다")
class SyntheticMailPollutionTest {

    @Mock private MailMessageRepository mailMessageRepository;
    @Mock private NotificationPreferenceRepository preferenceRepository;

    /** 무엇을 누구에게 보냈는지 적는 발송기 — 운영에서는 이 자리가 SMTP 다. [JA] 何を誰に送ったかを記録する送信器 — 本番ではここが SMTP。 */
    static class RecordingSender implements MailSender {
        final List<String> recipients = new ArrayList<>();

        @Override public MailResult send(String to, String subject, String text, String html) {
            recipients.add(to);
            return MailResult.sent();
        }
        @Override public boolean isLive() { return true; }
        @Override public String name() { return "smtp-stand-in"; }
    }

    private RecordingSender sender;
    private MailDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        sender = new RecordingSender();
        MailService mailService = new MailService(mailMessageRepository, preferenceRepository, com.project.common.json.PlainJson.MAPPER);
        dispatcher = new MailDispatcher(mailMessageRepository, preferenceRepository, mailService, sender);
        ReflectionTestUtils.setField(dispatcher, "batchSize", 50);
        ReflectionTestUtils.setField(dispatcher, "maxAttempts", 3);
        ReflectionTestUtils.setField(dispatcher, "paramsRetentionHours", 24);
        ReflectionTestUtils.setField(dispatcher, "retryBackoffMs", 60_000L);
        ReflectionTestUtils.setField(dispatcher, "retryBackoffMaxMs", 1_800_000L);
        when(preferenceRepository.findByUserId(any())).thenReturn(Optional.empty());
    }

    private MailMessage confirmMail(String to) {
        return MailMessage.builder()
                .toEmail(to)
                .recipientUserId(101L)
                .kind(MailKind.REGISTRATION_CONFIRM)
                .params("{\"confirmationUrl\":\"https://shop.example.com/confirm?token=T\"}")
                .locale("ko")
                .sourceEventId("evt-synthetic-1")
                .build();
    }

    @Test
    @DisplayName("🔴 ④ .invalid 는 형식은 맞지만(리스너가 DLT 로 보내지 않게) 배달되지 않는 주소로 판정된다")
    void invalidDomainIsUndeliverable() {
        assertThat(EmailAddresses.isValid("journey-20261224-01@synthetic.invalid")).isTrue();
        assertThat(EmailAddresses.isUndeliverable("journey-20261224-01@synthetic.invalid")).isTrue();
        assertThat(EmailAddresses.isUndeliverable("tag@deleted.invalid")).isTrue();
        assertThat(EmailAddresses.isUndeliverable("Demo1@DEMO.INVALID.")).isTrue();
        assertThat(EmailAddresses.isUndeliverable("alice@example.com")).isFalse();
        assertThat(EmailAddresses.isUndeliverable("alice@invalid-example.com")).as("이름에 invalid 가 든 진짜 도메인").isFalse();
    }

    @Test
    @DisplayName("🔴 ⑤ 이미 큐에 든 .invalid 50통도 발송기(운영은 SMTP)를 부르지 않고 닫는다 — 진짜 주소는 그대로 보낸다")
    void undeliverableRowsNeverReachTheSender() {
        MailMessage[] batch = new MailMessage[51];
        for (int i = 0; i < 50; i++) {
            batch[i] = confirmMail("journey-20261224-%02d@synthetic.invalid".formatted(i + 1));
        }
        batch[50] = confirmMail("alice@example.com");
        when(mailMessageRepository.claimForSend(anyList(), anyInt(), any(), any())).thenReturn(List.of(batch));

        dispatcher.dispatch();

        assertThat(sender.recipients).containsExactly("alice@example.com");
        assertThat(java.util.Arrays.copyOf(batch, 50)).allMatch(m -> m.getStatus() == MailStatus.FAILED);
        assertThat(batch[50].getStatus()).isEqualTo(MailStatus.SENT);
    }

    @Test
    @DisplayName("🔴 .invalid 는 큐에 넣지 않는다 — 행이 없으면 SMTP 도 없다 · 진짜 주소는 들어간다")
    void undeliverableIsNotEnqueued() {
        MailService service = new MailService(mailMessageRepository, preferenceRepository, com.project.common.json.PlainJson.MAPPER);
        when(mailMessageRepository.findBySourceEventId(any())).thenReturn(Optional.empty());
        when(mailMessageRepository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        assertThat(service.enqueue("evt-s", "journey-01@synthetic.invalid", 9001L, MailKind.REGISTRATION_CONFIRM,
                java.util.Map.of(), "ko")).isEmpty();
        org.mockito.Mockito.verify(mailMessageRepository, org.mockito.Mockito.never()).saveAndFlush(any());

        assertThat(service.enqueue("evt-r", "alice@example.com", 7L, MailKind.REGISTRATION_CONFIRM,
                java.util.Map.of(), "ko")).isPresent();
    }
}
