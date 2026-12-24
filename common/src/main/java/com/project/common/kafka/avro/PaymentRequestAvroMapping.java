package com.project.common.kafka.avro;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.apache.avro.message.BinaryMessageDecoder;
import org.apache.avro.message.BinaryMessageEncoder;

import com.project.common.avro.PaymentRequest;
import com.project.common.constants.OrderStatus;
import com.project.common.constants.PaymentProvider;
import com.project.common.constants.PaymentStatus;
import com.project.common.constants.PaymentType;

/**
 * order → pay 결제 요청 (토픽 {@code order}).
 *
 * <h3>필드를 뺄 때(v4, paypalOrderId) — 다음 스키마를 먼저 알린다</h3>
 *
 * <p>가운데 필드를 빼면 뒤 필드의 위치가 밀리므로 아래 "옛 작성 스키마로 쓴다" 가 통하지 않는다. 그래서 앞 릴리스(C1)는
 * 생성 클래스를 v3 로 둔 채 v4 를 디코더 저장소에 미리 넣었고, 이번 릴리스(C2)부터 v4 로 쓴다 — 롤링 중 옛 파드는 C1 이라
 * v4 를 안다(C1 을 건너뛰면 order 의 마이그레이션이 기동을 막는다, docs/49 §3).
 *
 * <h3>v3 는 두 릴리스에 걸쳐 들어왔다 — 읽는 쪽 먼저</h3>
 *
 * <p>v3 는 제공자 중립 필드(paymentProvider·providerPaymentId)를 더했다(docs/49 §3). 단일 객체 인코딩은 작성 스키마의
 * <b>지문</b>을 싣고, 읽는 쪽은 아는 지문만 읽는다. 배포는 모든 서비스를 거의 동시에 교체하므로(ops/28), 곧바로 v3 로
 * 썼다면 롤링 중 옛 pay 는 결제 요청을 DLT 로 보내고 옛 saga-projection 은 스트림이 멈췄다. 그래서 앞 릴리스는 모든 읽는
 * 쪽이 v3 를 알게 하면서 쓰기는 v2 작성 스키마로 했고, 이번 릴리스부터 v3 로 쓴다 — 롤링 중 옛 파드는 앞 릴리스라 v3 를
 * 안다(앞 릴리스를 건너뛰면 order V18 이 기동을 막는다). 다음에 필드를 더할 때도 같은 두 단계를 밟는다: 새 필드는 끝에
 * 붙이고, 한 릴리스 동안 옛 작성 스키마로 쓴다({@code new BinaryMessageEncoder<>(SpecificData.getForClass(..), 옛스키마)}).
 *
 * <p>[JA] order → pay 決済リクエスト(トピック {@code order})。
 * フィールドを抜くとき(v4, paypalOrderId) — 次のスキーマを先に知らせる: 中ほどのフィールドを抜くと後ろのフィールドの位置がずれるので、下の「古い書き込みスキーマで
 * 書く」が通じない。そこで前のリリース(C1)は生成クラスを v3 のままにして v4 をデコーダーのストアに先に入れ、今回のリリース(C2)から v4 で書く — ローリング中の
 * 古いポッドは C1 なので v4 を知っている(C1 を飛ばすと order のマイグレーションが起動を止める、docs/49 §3)。
 * v3 は二つのリリースにまたがって入った — 読む側が先: v3 はプロバイダー中立のフィールド(paymentProvider · providerPaymentId)を足した(docs/49 §3)。単一オブジェクト
 * エンコーディングは書き込みスキーマの<b>フィンガープリント</b>を載せ、読む側は知っているフィンガープリントしか読めない。デプロイは全サービスをほぼ同時に入れ替えるので
 * (ops/28)、すぐに v3 で書いていたらローリング中に古い pay は決済リクエストを DLT に送り、古い saga-projection はストリームが止まっていた。そこで前のリリースは
 * 読む側すべてに v3 を知らせつつ書き込みは v2 の書き込みスキーマで行い、今回のリリースから v3 で書く — ローリング中の古いポッドは前のリリースなので v3 を知っている
 * (前のリリースを飛ばすと order V18 が起動を止める)。次にフィールドを足すときも同じ二段階を踏む: 新しいフィールドは末尾に付け、一リリースの間は古い書き込みスキーマで書く。
 */
public class PaymentRequestAvroMapping
        implements AvroMapping<com.project.common.message.dto.request.PaymentRequest, PaymentRequest> {

    @Override
    public Class<com.project.common.message.dto.request.PaymentRequest> dtoType() {
        return com.project.common.message.dto.request.PaymentRequest.class;
    }

    @Override
    public PaymentRequest toRecord(com.project.common.message.dto.request.PaymentRequest d) {
        return PaymentRequest.newBuilder()
                .setOrderId(d.getOrderId())
                .setCustomerId(d.getCustomerId())
                .setTrackingId(d.getTrackingId())
                .setCouponName(d.getCouponName())
                .setAmounts(d.getAmounts() == null ? null : d.getAmounts().toPlainString())
                .setOrderStatus(d.getOrderStatus() == null ? null
                        : com.project.common.avro.OrderStatus.valueOf(d.getOrderStatus().name()))
                .setPaymentType(d.getPaymentType() == null ? null
                        : com.project.common.avro.PaymentType.valueOf(d.getPaymentType().name()))
                .setPaymentStatus(d.getPaymentStatus() == null ? null
                        : com.project.common.avro.PaymentStatus.valueOf(d.getPaymentStatus().name()))
                .setCreatedAt(d.getCreatedAt() == null ? null : d.getCreatedAt().toInstant(ZoneOffset.UTC))
                .setPaymentProvider(d.getPaymentProvider() == null ? null
                        : com.project.common.avro.PaymentProvider.valueOf(d.getPaymentProvider().name()))
                .setProviderPaymentId(d.getProviderPaymentId())
                .build();
    }

    @Override
    public com.project.common.message.dto.request.PaymentRequest toDto(PaymentRequest r) {
        Instant created = r.getCreatedAt();
        return com.project.common.message.dto.request.PaymentRequest.builder()
                .orderId(r.getOrderId())
                .customerId(r.getCustomerId())
                .trackingId(r.getTrackingId())
                .couponName(r.getCouponName())
                .amounts(r.getAmounts() == null ? null : new BigDecimal(r.getAmounts()))
                .orderStatus(r.getOrderStatus() == null ? null : OrderStatus.valueOf(r.getOrderStatus().name()))
                .paymentType(r.getPaymentType() == null ? null : PaymentType.valueOf(r.getPaymentType().name()))
                .paymentStatus(r.getPaymentStatus() == null ? null : PaymentStatus.valueOf(r.getPaymentStatus().name()))
                .createdAt(created == null ? null : LocalDateTime.ofInstant(created, ZoneOffset.UTC))
                .paymentProvider(r.getPaymentProvider() == null ? null
                        : PaymentProvider.valueOf(r.getPaymentProvider().name()))
                .providerPaymentId(r.getProviderPaymentId())
                .build();
    }

    @Override
    public BinaryMessageEncoder<PaymentRequest> encoder() {
        return PaymentRequest.getEncoder();
    }

    private static final BinaryMessageEncoder<PaymentRequest> PREVIOUS =
            AvroSchemaHistory.previousEncoder(PaymentRequest.class, AvroSchemaHistory.PAYMENT_REQUEST_PREVIOUS);

    /**
     * 합성 결제(v5 의 새 enum 값)만 v5 로 쓰고 나머지는 v4 로 쓴다 — 배포 도중 옛 pay-service 가 진짜 결제를 읽지 못하면 그 결제가
     * DLT 로 가고 주문이 확정되지 않는다. 합성 결제는 스위치를 켠 뒤(배포가 끝난 뒤)에만 생긴다.
     * [JA] 合成決済(v5 の新しい enum 値)だけ v5 で書き、残りは v4 で書く — デプロイ中の古い pay-service が本物の決済を読めないと DLT へ行く。
     */
    @Override
    public BinaryMessageEncoder<PaymentRequest> encoderFor(PaymentRequest record) {
        boolean needsV5 = record.getPaymentProvider() == com.project.common.avro.PaymentProvider.SYNTHETIC
                || record.getPaymentType() == com.project.common.avro.PaymentType.SYNTHETIC;
        return needsV5 ? encoder() : PREVIOUS;
    }

    @Override
    public BinaryMessageDecoder<PaymentRequest> decoder() {
        // v1(authorizationToken 있음)·v2(제공자 중립 필드 없음)·v3(paypalOrderId 있음)·v4(SYNTHETIC 없음)로 쓴 레코드도 읽는다 — 앞
        // 릴리스들의 order 가 쓴 것이 토픽·DLT 보존 기간 동안 남는다(AvroSchemaHistory).
        // [JA] v1(authorizationToken あり) · v2(プロバイダー中立フィールドなし) · v3(paypalOrderId あり)で書いたレコードも読む —
        //      前のリリースの order が書いたものがトピック · DLT の保持期間の間残る(AvroSchemaHistory)。
        return PaymentRequest.createDecoder(AvroSchemaHistory.store(AvroSchemaHistory.PAYMENT_REQUEST));
    }
}
