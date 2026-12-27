package com.project.notification_service.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.project.notification_service.repository.MailMessageRepository;
import com.project.notification_service.repository.NotificationPreferenceRepository;
import com.project.notification_service.repository.PhoneVerificationRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 탈퇴가 끝난 회원의 <b>연락처</b>를 지운다 — 보낸 메일의 받는 주소 · 수신 설정의 이메일과 전화번호 · 인증 요청의 번호(보안 감사 D7).
 *
 * <p>user-service 는 탈퇴 때 원본을 익명화하고 채팅 복제본도 지우게 하지만, 이 서비스의 주소는 보관 기간(메일) 또는 무기한(설정)
 * 남아 있었다. 앱 안의 알림 · 재입고 신청은 회원 id 만 들고 있어 건드리지 않는다.
 *
 * <p>몇 번 불러도 같다 — 두 번째부터는 지울 것이 없다. user-service 의 매일 대사가 최근 7일의 탈퇴를 다시 보내므로, 탈퇴 뒤 늦게 온
 * 메일 요청이 만든 행도 그때 지워진다.
 *
 * <p>[JA] 退会が完了した会員の<b>連絡先</b>を消す — 送信済みメールの宛先 · 受信設定のメールと電話番号 · 認証要求の番号。アプリ内の通知と
 * 再入荷の申請は会員 id しか持たないので触らない。何度呼んでも同じ。毎日の照合が直近 7 日の退会を送り直すので、遅れて来た行もそこで消える。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WithdrawnMemberCleanup {

    private final MailMessageRepository mails;
    private final NotificationPreferenceRepository preferences;
    private final PhoneVerificationRepository phoneVerifications;

    @Transactional
    public void erase(long userId) {
        int m = mails.deleteAllOfRecipient(userId);
        int p = preferences.deleteAllOfUser(userId);
        int v = phoneVerifications.deleteAllOfUser(userId);
        if (m + p + v > 0) {
            log.info("탈퇴 회원의 연락처를 지웠다: userId={} 메일={} 설정={} 번호 인증={}", userId, m, p, v);
        }
    }
}
