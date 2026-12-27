package com.project.notification_service.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.project.notification_service.domain.NotificationPreference;

public interface NotificationPreferenceRepository extends JpaRepository<NotificationPreference, Long> {

    Optional<NotificationPreference> findByUserId(Long userId);

    Optional<NotificationPreference> findByPhoneE164AndPhoneVerifiedTrue(String phoneE164);

    /** 탈퇴한 회원의 수신 설정(이메일 · 전화번호). [JA] 退会した会員の受信設定(メール · 電話番号)。 */
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
    @org.springframework.data.jpa.repository.Query("delete from NotificationPreference p where p.userId = :userId")
    int deleteAllOfUser(@org.springframework.data.repository.query.Param("userId") Long userId);
}
