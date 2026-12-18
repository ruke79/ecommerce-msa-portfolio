package com.project.userservice.repository.jpa;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import com.project.userservice.model.PasswordResetToken;
import com.project.userservice.model.User;

import java.util.Optional;

@Repository
public interface PasswordResetTokenRepository extends JpaRepository<PasswordResetToken, Long> {
    
    Optional<PasswordResetToken> findByToken(String token);

    Optional<PasswordResetToken> findByUser(User user);

    /**
     * 만료된 재설정 토큰을 지운다.
     *
     * <p>인자는 필드와 같은 {@code Instant} 여야 한다 — {@code java.util.Date} 를 넘기면 Hibernate 6 가 바인딩에서 거절해
     * 정리가 매번 실패하고, 같은 트랜잭션의 확인 토큰 정리까지 되돌려진다.
     */
    // [JA] 期限切れの再設定トークンを消す。引数はフィールドと同じ Instant — Date だと Hibernate 6 がバインドで拒み毎回失敗する。
    @Modifying
    @Query("delete from PasswordResetToken t where t.expiryDate <= ?1")
    void deleteAllExpiredSince(java.time.Instant now);

    /** 회원 탈퇴 최종 처리용. 살아 있는 재설정 토큰을 남기면 지워진 계정의 비밀번호를 바꿀 수 있다. */
    // [JA] 会員退会の最終処理用。生きている再設定トークンを残すと、削除されたアカウントのパスワードを変えられる。
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true)
    @Query("delete from PasswordResetToken t where t.user.userId = :userId")
    int deleteByUserId(@org.springframework.data.repository.query.Param("userId") Long userId);
}