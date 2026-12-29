package com.project.notification_service.sms;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.project.notification_service.domain.NotificationPreference;
import com.project.notification_service.domain.NotificationType;
import com.project.notification_service.sms.PhoneNumbers.Region;

/**
 * 해외 문자 — 솔라피에 낸 신청(목적: 인증번호 · 문구)과 실제 발송이 같아야 한다(docs/24 §9-1).
 *
 * <p>[JA] 海外 SMS — 送信権限の申請(目的: 認証番号 · 文面)と実際の送信が一致していること。
 */
@DisplayName("해외(+81) 문자 — 인증번호만, 심사에 낸 문구 그대로")
class OverseasSmsPolicyTest {

    private static NotificationPreference verified(String e164, String region) {
        NotificationPreference p = new NotificationPreference(1L);
        p.confirmPhone(e164, region);
        return p;
    }

    @ParameterizedTest
    @EnumSource(NotificationType.class)
    @DisplayName("🔴 일본 번호에는 어떤 알림도 문자로 보내지 않는다 — 보안 알림도(메일 · 앱 안 알림으로 간다)")
    void nothingButCodesGoesOverseas(NotificationType type) {
        assertThat(verified("+819012345678", "JP").shouldSendSms(type)).isFalse();
    }

    @Test
    @DisplayName("한국 번호는 예전과 같다 — 결제 · 보안은 보내고 배송은 보내지 않는다")
    void domesticIsUnchanged() {
        NotificationPreference kr = verified("+821012345678", "KR");
        assertThat(kr.shouldSendSms(NotificationType.PAYMENT_COMPLETED)).isTrue();
        assertThat(kr.shouldSendSms(NotificationType.SECURITY_ALERT)).isTrue();
        assertThat(kr.shouldSendSms(NotificationType.SHIPPING_UPDATED)).isFalse();
    }

    @Test
    @DisplayName("🔴 인증번호 문구는 심사에 낸 그대로 — 해외 한 건(70자) 안")
    void codeTextIsWhatWasSubmitted() {
        String jp = SmsTemplates.verificationCode(Region.JP, "123456");
        assertThat(jp).isEqualTo("[ysyproject] 認証番号 123456（5分間有効）他人に教えないでください。");
        assertThat(jp.length()).isLessThanOrEqualTo(70);
        assertThat(SmsTemplates.verificationCode(Region.KR, "123456"))
                .isEqualTo("[ysyproject] 인증번호 123456 (5분 유효) 타인에게 알려주지 마세요.");
    }
}
