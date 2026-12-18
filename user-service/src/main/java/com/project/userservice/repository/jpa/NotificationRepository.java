package com.project.userservice.repository.jpa;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.project.userservice.model.Notification;

public interface NotificationRepository extends JpaRepository<Notification, Long> {

    Optional<List<Notification>> findByIsRead(boolean isRead);
    
    @Override
    Optional<Notification> findById(Long id);

    /**
     * 회원 탈퇴 최종 처리 — 그 사용자의 알림 행. {@code email} 열에는 이제 userId 가 들어가지만(AuthLoginFilter), 옛 행에는 실제 이메일이
     * 있어 둘 다 지운다.
     *
     * <p>[JA] 会員退会の最終処理 — そのユーザーの通知行。{@code email} 列には今は userId が入るが(AuthLoginFilter)、古い行には
     * 実際のメールアドレスがあるので両方消す。
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("delete from Notification n where n.email in :owners")
    int deleteByOwners(@org.springframework.data.repository.query.Param("owners") java.util.Collection<String> owners);
}