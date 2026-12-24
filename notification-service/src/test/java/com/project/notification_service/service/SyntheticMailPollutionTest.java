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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.notification_service.domain.MailKind;
import com.project.notification_service.domain.MailMessage;
import com.project.notification_service.domain.MailStatus;
import com.project.notification_service.mail.EmailAddresses;
import com.project.notification_service.mail.MailResult;
import com.project.notification_service.mail.MailSender;
import com.project.notification_service.repository.MailMessageRepository;
import com.project.notification_service.repository.NotificationPreferenceRepository;

/**
 * docs/133 §7 P0 — 합성 고객의 {@code .invalid} 주소로 가는 메일이 <b>지금은 SMTP 까지 간다</b>.
 * [JA] docs/133 §7 P0 — 合成顧客の .invalid 宛メールは今は SMTP まで届く。
 *
 * <p>운영 발송기는 {@code SmtpMailSender} 다. 배달될 수 없는 주소로 매일 수십 통을 보내면 하드 바운스 비율이
 * 오르고, 발신 도메인 평판이 떨어져 진짜 손님의 확인 메일이 스팸함으로 간다({@code EmailAddresses} 머리말).
 * P1 에서 {@code .invalid} 를 SMTP 앞에서 거르면(합성 우편함으로) 이 시험의 기대값을 뒤집는다.
 * [JA] P1 で .invalid を SMTP の手前で除外したら(合成メールボックスへ)期待値を反転する。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("docs/133 P0 — 합성 메일 오염 재현")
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
        MailService mailService = new MailService(mailMessageRepository, preferenceRepository, new ObjectMapper());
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
    @DisplayName("P0 ④ .invalid 는 '보낼 수 있는 주소' 로 판정된다")
    void invalidDomainIsConsideredSendable() {
        assertThat(EmailAddresses.isValid("journey-20261224-01@synthetic.invalid")).isTrue();
        assertThat(EmailAddresses.isValid("tag@deleted.invalid")).isTrue();
    }

    @Test
    @DisplayName("P0 ⑤ 하루 상한 50명이 가입하면 50통이 모두 발송기(운영은 SMTP)로 간다")
    void syntheticConfirmMailsReachTheSender() {
        MailMessage[] batch = new MailMessage[50];
        for (int i = 0; i < batch.length; i++) {
            batch[i] = confirmMail("journey-20261224-%02d@synthetic.invalid".formatted(i + 1));
        }
        when(mailMessageRepository.claimForSend(anyList(), anyInt(), any(), any())).thenReturn(List.of(batch));

        dispatcher.dispatch();

        assertThat(sender.recipients).hasSize(50).allMatch(to -> to.endsWith(".invalid"));
        assertThat(batch).allMatch(m -> m.getStatus() == MailStatus.SENT);
    }
}
