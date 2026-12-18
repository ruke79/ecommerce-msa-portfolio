package com.project.userservice.repository.jpa;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.project.userservice.model.WishItem;

import java.util.Optional;

@Repository
public interface WishiItemRepository extends JpaRepository<WishItem, Long> {

    @Override
    Optional<WishItem> findById(Long id);

    /** 회원 탈퇴 최종 처리용. 위시리스트는 취향 기록이라 탈퇴하면 남길 이유가 없다. */
    // [JA] 会員退会の最終処理用。ウィッシュリストは好みの記録なので退会すると残す理由がない。
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true)
    @org.springframework.data.jpa.repository.Query("delete from WishItem w where w.user.userId = :userId")
    int deleteByUserId(@org.springframework.data.repository.query.Param("userId") Long userId);
}