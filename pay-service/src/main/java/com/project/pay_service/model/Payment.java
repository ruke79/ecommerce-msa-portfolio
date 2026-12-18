package com.project.pay_service.model;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.hibernate.annotations.CreationTimestamp;

import com.project.common.constants.PaymentProvider;
import com.project.common.constants.PaymentStatus;
import com.project.common.constants.PaymentType;

import io.hypersistence.utils.hibernate.id.Tsid;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Getter
@Entity
@Table(name="payment", schema = "pay", uniqueConstraints = {
                @UniqueConstraint(name="UniqueOrderIdAndTrackingId", columnNames = {"orderId", "trackingId"})                
     },indexes = {
        // 결제는 추적 id 로 찾는다(findByTrackingId) — 그 조회의 인덱스(V7).
        // [JA] 決済は追跡 id で探す(findByTrackingId) — その照会のインデックス(V7)。
        @Index(columnList = "trackingId", name = "idx_payment_tracking"),
        @Index(columnList = "paymentProvider, providerPaymentId", name = "idx_payment_provider_ref") })
public class Payment extends BaseEntity{

    @Id @Tsid    
    @Column(name = "payment_id")
    private Long paymentId;

    /**
     * 결제를 확인해 준 곳 — PAYPAL · STRIPE · PORTONE · BANK_TRANSFER (V5).
     *
     * <p>모든 제공자의 결제 참조를 {@link #providerPaymentId} 와 함께 적어 "어느 결제인가" 를 이 서비스에 남긴다(docs/49 §3).
     * [JA] 決済を確認した所 — PAYPAL · STRIPE · PORTONE · BANK_TRANSFER (V5)。全提供者の決済参照を {@link #providerPaymentId} と共に記録し「どの決済か」をこのサービスに残す(docs/49 §3)。
     */
    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private PaymentProvider paymentProvider;

    /** 제공자가 확인해 준 결제 참조 — PayPal 이면 PayPal 주문 ID, Stripe 면 Checkout 세션 ID. */
    // [JA] 提供元が確認した決済参照 — PayPal なら PayPal 注文 ID、Stripe なら Checkout セッション ID。
    private String providerPaymentId;

    private Long orderId;    

    private Long customerId;

    private BigDecimal amounts;

    private String trackingId;
    
    /** 결제 시각 — 요청에서 옮겨 온다(PaymentService.persistPayment). */
    // [JA] 決済時刻 — リクエストから移してくる(PaymentService.persistPayment)。
    private LocalDateTime paymentCreatedAt;

    /**
     * 환불(취소) 시각 — {@link #markCanceled()} 가 적는다.
     *
     * <p>감사 어노테이션({@code @LastModifiedDate})을 쓰지 않는다 — 이 서비스는 JPA 감사를 켜지 않고, 켜면 결제를 만드는 순간
     * "취소 시각" 이 찍힌다.
     */
    // [JA] 返金(取消)時刻 — markCanceled() が書く。監査アノテーションは使わない(作成時に取消時刻が入ってしまう)。
    private LocalDateTime cancelCreatedAT;

    @Enumerated(EnumType.STRING)    
    private PaymentType paymentType;    

    @Enumerated(EnumType.STRING)
    private PaymentStatus paymentStatus;

    /**
     * 환불 반영 — {@code COMPLETED → CANCELED} 한 방향뿐이다.
     *
     * <p>setter 를 열지 않는 이유: 상태 전이가 아무 방향으로나 가능해지면 재전달 순서가
     * 역전됐을 때(CANCELED 뒤에 옛 COMPLETED 가 도착) 결제가 되살아난다. 이 메서드는
     * 이미 CANCELED 면 아무것도 하지 않는다.
     *
     * <p>[JA] 返金の反映 — {@code COMPLETED → CANCELED} の一方向だけである。
     * setter を開かない理由: 状態遷移がどの方向にも可能になると、再配信の順序が逆転したとき
     * (CANCELED のあとに古い COMPLETED が届く)決済が生き返る。このメソッドは既に CANCELED なら何もしない。
     *
     * @return 상태가 바뀌었는가
     *     [JA] 状態が変わったか
     */
    public boolean markCanceled() {
        if (paymentStatus == PaymentStatus.CANCELED) {
            return false;
        }
        paymentStatus = PaymentStatus.CANCELED;
        cancelCreatedAT = LocalDateTime.now();
        return true;
    }
}
