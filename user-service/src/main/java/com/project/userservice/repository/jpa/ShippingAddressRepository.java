package com.project.userservice.repository.jpa;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.data.jpa.repository.Query;


import com.project.userservice.model.ShippingAddress;

@Repository
public interface ShippingAddressRepository extends JpaRepository<ShippingAddress, Long> {

    // JOIN FETCH를 사용하여 ShippingAddress와 User 엔티티를 즉시 로딩합니다.
    // [JA] --- 悲観ロックの適用 ---
    //      特定ユーザーの配送先情報を照会するときにロックをかけて同時修正を防ぐ。
    //      (PESSIMISTIC_WRITE は Transactional ReadOnly true では使えない)
    //      JOIN FETCH を使って ShippingAddress と User エンティティを即時ロードする。
    @Query("SELECT s FROM ShippingAddress s JOIN FETCH s.user u WHERE u.userId = :userId")
    List<ShippingAddress> findByUser_UserIdWithUser(@Param("userId") Long userId);
    
    List<ShippingAddress> findByUser_UserId(Long userId);
    
    /**
     * 이 사용자의 기본 배송지.
     *
     * <p>🔴 {@code user_id} 조건이 반드시 있어야 한다 — 조건 없는 {@code findByActive} 는 전 테이블을 읽어, 기본 배송지가
     * 둘 이상이면 {@code IncorrectResultSizeDataAccessException}(400)이 나고, 하나뿐이면 <b>다른 사람의</b> 기본 배송지를 꺼 버린다.
     *
     * <p>[JA] このユーザーの既定の配送先。
     * 🔴 {@code user_id} 条件が必ず要る — 条件なしの {@code findByActive} は全テーブルを読み、既定の配送先が
     * 二つ以上だと {@code IncorrectResultSizeDataAccessException}(400)になり、一つだけなら<b>他人の</b>既定の配送先を外してしまう。
     */
    Optional<ShippingAddress> findByUser_UserIdAndActiveTrue(Long userId);

    /**
     * 이 사용자의 배송지 하나.
     *
     * <p>🔴 소유권을 <b>쿼리에서</b> 확인한다 — {@code findById(addressId)} 로 찾으면 로그인한 아무나 주소 id 만 알면
     * 남의 배송지를 지울 수 있다(IDOR).
     *
     * <p>"찾아서 비교한다" 가 아니라 "내 것 중에서 찾는다" 로 두는 이유: 비교를 빠뜨리면
     * 조용히 통과하지만, 조건이 쿼리에 있으면 빠뜨릴 수가 없다.
     *
     * <p>[JA] このユーザーの配送先一つ。
     * 🔴 所有権をクエリで確認する。以前は {@code findById(addressId)} で全テーブルから探した後、所有者を照合せずにそのまま
     * 消していた — ログインした誰でも住所 id さえ分かれば他人の配送先を削除できた(IDOR)。
     * 「探して比べる」ではなく「自分のものの中から探す」にする理由: 比較を書き漏らすと静かに通ってしまうが、条件が
     * クエリにあれば書き漏らしようがない。
     */
    Optional<ShippingAddress> findByShippingAddressIdAndUser_UserId(Long shippingAddressId, Long userId);

    Optional<ShippingAddress> findById(Long id);

    /** 회원 탈퇴 최종 처리용. 배송지는 주소·연락처라 탈퇴하면 남길 이유가 없다. */
    // [JA] 会員退会の最終処理用。配送先は住所・連絡先なので退会すると残す理由がない。
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true)
    @Query("delete from ShippingAddress s where s.user.userId = :userId")
    int deleteByUserId(@Param("userId") Long userId);
}