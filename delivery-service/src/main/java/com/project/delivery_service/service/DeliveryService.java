package com.project.delivery_service.service;

import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.project.delivery_service.domain.AddressChange;
import com.project.delivery_service.domain.Carrier;
import com.project.delivery_service.domain.Delivery;
import com.project.delivery_service.domain.DeliveryStatus;
import com.project.delivery_service.domain.Shipment;
import com.project.delivery_service.domain.ShipmentItem;
import com.project.delivery_service.dto.AddressChangeRequest;
import com.project.delivery_service.dto.CreateDeliveryCommand;
import com.project.delivery_service.dto.RegisterTrackingRequest;
import com.project.delivery_service.publisher.DeliveryStatusPublisher;
import com.project.delivery_service.repository.CarrierRepository;
import com.project.delivery_service.repository.DeliveryRepository;
import com.project.delivery_service.repository.ShipmentRepository;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 배송 생성·송장 등록·주소 변경·취소.
 *
 * <p>폴링과 상태 전이는 {@link TrackingPoller} 가 맡는다 — 외부 API 호출이 이 서비스의
 * 트랜잭션에 끼어들면 주문 이벤트 소비가 그만큼 밀린다.
 * <p>[JA] 配送作成・送り状登録・住所変更・キャンセル。
 * ポーリングと状態遷移は {@link TrackingPoller} が受け持つ — 外部 API 呼び出しがこのサービスのトランザクションに割り込むと、注文イベントの消費がその分遅れる。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeliveryService {

    private final DeliveryRepository deliveryRepository;
    private final ShipmentRepository shipmentRepository;
    private final CarrierRepository carrierRepository;
    private final DeliveryStatusPublisher publisher;

    /** 발송국. 이 나라 밖으로 가면 국제 배송으로 보고 통관 단계를 넣는다. */
    // [JA] 発送国。この国の外へ行くなら国際配送とみなし、通関段階を入れる。
    @Value("${delivery.origin-country:KR}")
    private String originCountry;

    /** 모의 택배사를 누구에게 쓰는가(docs/133 §5-5). 빈이 없으면(손으로 만든 시험) 규칙이 생기기 전의 동작이다. */
    // [JA] 模擬の宅配会社を誰に使うか。ビーンが無ければ(手で作った試験)規則ができる前の動作。
    private SyntheticDeliveryPolicy syntheticPolicy = SyntheticDeliveryPolicy.DEV_DEFAULT;

    // required = false — 이 서비스를 목으로 세우는 컨텍스트 시험에도 주입이 걸린다. 앱에서는 늘 있다(@Component — 가드 B-127 이 본다).
    // [JA] required = false — このサービスをモックで立てる試験にも注入が掛かる。アプリでは常にある(@Component — ガード B-127 が見る)。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSyntheticPolicy(SyntheticDeliveryPolicy syntheticPolicy) {
        this.syntheticPolicy = syntheticPolicy;
    }

    /**
     * 결제 완료 이벤트로 배송을 만든다.
     *
     * <p>같은 주문으로 두 번 호출돼도 배송은 하나만 생긴다 — Kafka 는 at-least-once 다.
     * {@code order_id} UNIQUE 가 최종 방어선이고, 조회로 먼저 걸러 예외 비용을 줄인다.
     * <p>[JA] 決済完了イベントで配送を作る。
     * 同じ注文で二回呼ばれても配送は一つしかできない — Kafka は at-least-once である。
     * {@code order_id} UNIQUE が最後の防衛線で、照会で先に弾いて例外のコストを減らす。
     */
    @Transactional
    public Optional<Delivery> createFromOrder(CreateDeliveryCommand command) {
        Optional<Delivery> existing = deliveryRepository.findByOrderId(command.orderId());
        if (existing.isPresent()) {
            // debug 로 두면 운영에서 보이지 않는다 — "배송이 안 생긴다" 를 조사할 때
            // 가장 먼저 배제해야 하는 갈래가 바로 이것이다.
            // [JA] debug にしておくと運用では見えない — 「配送ができない」を調べるとき、
            //      真っ先に除外すべき分岐がまさにこれである。
            log.info("이미 배송이 있는 주문, 건너뜀: orderId={}", command.orderId());
            return Optional.empty();
        }

        Delivery delivery = Delivery.builder()
                .orderId(command.orderId())
                .customerId(command.customerId())
                .reorderedFromOrderId(command.reorderedFromOrderId())
                .recipientName(command.recipientName())
                .recipientPhone(command.recipientPhone())
                .postalCode(command.postalCode())
                .addressLine1(command.addressLine1())
                .addressLine2(command.addressLine2())
                .city(command.city())
                .state(command.state())
                .country(command.country())
                .deliveryMemo(command.deliveryMemo())
                .build();
        if (command.synthetic()) {
            delivery.markSynthetic();
        }

        // 상자를 하나 미리 만든다. 분할이 필요하면 송장 등록 시 늘어난다 — 상자가 하나뿐인
        // 흔한 경우를 특수 케이스로 두지 않는 편이 화면·로직 양쪽에서 단순하다.
        // [JA] 箱を一つ先に作っておく。分割が必要なら送り状登録時に増える — 箱が一つだけの
        //      よくあるケースを特殊ケースにしない方が画面・ロジックの両方で単純である。
        boolean international = delivery.isInternational(originCountry);
        Shipment shipment = delivery.addShipment(international);
        command.items().forEach(item -> shipment.addItem(new ShipmentItem(
                shipment, item.orderProductId(), item.productId(),
                item.productName(), item.imageUrl(), item.quantity(), item.skuCode())));

        try {
            Delivery saved = deliveryRepository.saveAndFlush(delivery);
            log.info("배송 생성: orderId={} deliveryId={} 국제={}",
                    saved.getOrderId(), saved.getDeliveryId(), international);
            publisher.publish(saved, DeliveryStatus.PENDING);
            attachSimulatedTracking(saved);
            return Optional.of(saved);
        } catch (DataIntegrityViolationException e) {
            // 조회와 저장 사이에 다른 레플리카가 먼저 넣었다. UNIQUE 가 막아 준 정상 흐름이다.
            // [JA] 照会と保存の間に別のレプリカが先に入れた。UNIQUE が防いでくれた正常な流れである。
            log.debug("동시 생성 감지, 건너뜀: orderId={}", command.orderId());
            return Optional.empty();
        }
    }

    /**
     * 합성 고객 여정의 배송이면 모의 송장을 스스로 붙인다(docs/133 §5-5) — 관리자가 등록할 때와 같은 순서다: 배송 생성(대기)을
     * 먼저 알리고, 송장을 붙인 뒤 주문 전체 상태가 바뀐 것을 알린다. 택배사 표의 행(운영에서는 꺼 둘 수 있다)을 보지 않는다.
     * [JA] 合成顧客の旅の配送なら模擬の送り状を自分で付ける — 管理者の登録と同じ順序(作成を先に知らせ、付けた後に全体状態の変化を知らせる)。
     */
    private void attachSimulatedTracking(Delivery delivery) {
        if (!syntheticPolicy.attachesItself(delivery)) {
            return;
        }
        DeliveryStatus overallBefore = delivery.overallStatus();
        for (Shipment shipment : delivery.getShipments()) {
            if (shipment.getTrackingNumber() == null && shipment.getStatus().isBeforeDispatch()) {
                shipment.assignTracking(com.project.delivery_service.carrier.SimulatedCarrierAdapter.CODE,
                        SyntheticDeliveryPolicy.trackingNumberFor(delivery.getOrderId(), shipment.getSequenceNo()), true);
            }
        }
        deliveryRepository.saveAndFlush(delivery);
        log.info("합성 여정 배송 — 모의 송장을 붙였다: orderId={}", delivery.getOrderId());
        publisher.publishIfOverallChanged(delivery, overallBefore);
    }

    /**
     * 등록할 송장번호. 테스트 택배사는 비워 두면 {@code SIM-<주문>-<상자>}(정상 진행 각본)를 만든다 — 관리자가 매번 SIM… 을 지어
     * 적을 필요가 없다. 실제 택배사는 번호가 있어야 한다(null).
     * <p>[JA] 登録する送り状番号。テスト宅配業者は空にしておくと {@code SIM-<注文>-<箱>}(正常進行のシナリオ)を作る — 管理者が毎回 SIM… を考えて書く必要がない。
     * 実際の宅配業者は番号が必要である(null)。
     */
    static String trackingNumberFor(String carrierCode, String given, Long orderId, int sequenceNo) {
        if (given != null && !given.isBlank()) {
            return given.trim();
        }
        if (com.project.delivery_service.carrier.SimulatedCarrierAdapter.CODE.equals(carrierCode)) {
            return "SIM-" + orderId + "-" + sequenceNo;
        }
        return null;
    }

    /**
     * 송장번호를 등록한다. 분할 배송이면 상자를 지정하거나 새로 만든다.
     *
     * <p>이 시점부터 폴링이 시작되고 주문은 {@code DISPATCHED} 로 넘어간다.
     * <p>[JA] 送り状番号を登録する。分割配送なら箱を指定するか新しく作る。
     * この時点からポーリングが始まり、注文は {@code DISPATCHED} に移る。
     */
    @Transactional
    public Optional<Shipment> registerTracking(Long orderId, RegisterTrackingRequest request) {
        Optional<Delivery> found = deliveryRepository.findByOrderId(orderId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Delivery delivery = found.get();

        Carrier carrier = carrierRepository.findById(request.carrierCode()).orElse(null);
        if (carrier == null || !carrier.isActive()) {
            log.warn("알 수 없거나 비활성인 택배사: {}", request.carrierCode());
            return Optional.empty();
        }

        // 취소된 배송에는 송장을 달지 않는다 — 손님이 배송을 취소해 주문이 PAID 로 돌아간 뒤 송장을 등록하면 주문이 다시
        // DISPATCHED 가 돼 환불이 막힌다(환불된 주문이면 "발송되었습니다" 알림 · 폴링까지).
        // [JA] キャンセル済みの配送には送り状を付けない — キャンセル後の登録で注文が再び DISPATCHED になり返金が止まる。
        if (delivery.overallStatus() == DeliveryStatus.CANCELLED) {
            throw new TrackingRejectedException("취소된 배송에는 송장을 등록할 수 없습니다");
        }
        // 모의 택배사는 합성 여정의 배송에만 · 합성 배송에는 모의 택배사만(docs/133 §5-5).
        // [JA] 模擬の宅配会社は合成の旅の配送にだけ · 合成の配送には模擬の宅配会社だけ。
        syntheticPolicy.requireAllowed(delivery, carrier.getCarrierCode());

        // 상자를 고른다. sequenceNo 를 주면 그 상자에, 없으면 아직 송장이 없는 첫 상자에,
        // 그것도 없으면 새 상자를 만든다 — 분할 배송이 이 경로로 생긴다.
        // 고를 수 있는 것은 아직 발송 전(대기 · 접수)인 상자뿐이다 — 배달 완료 · 이동 중인 상자를 접수로 되돌리거나
        // 취소된 상자를 고르지 않는다.
        // [JA] 箱を選ぶ。sequenceNo を与えればその箱に、なければまだ送り状のない最初の箱に、それもなければ新しい箱を作る — 分割配送はこの経路で生じる。
        //      選べるのはまだ発送前(待機 · 受付)の箱だけ — 配達完了 · 移動中の箱を受付に戻したり、取り消された箱を選んだりしない。
        Shipment shipment;
        if (request.sequenceNo() != null) {
            shipment = delivery.getShipments().stream()
                    .filter(s -> s.getSequenceNo() == request.sequenceNo())
                    .findFirst()
                    .orElseGet(() -> delivery.addShipment(delivery.isInternational(originCountry)));
            if (!shipment.getStatus().isBeforeDispatch()) {
                throw new TrackingRejectedException("이미 발송됐거나 취소된 상자에는 송장을 등록할 수 없습니다");
            }
        } else {
            shipment = delivery.getShipments().stream()
                    .filter(s -> s.getTrackingNumber() == null && s.getStatus().isBeforeDispatch())
                    .findFirst()
                    .orElseGet(() -> delivery.addShipment(delivery.isInternational(originCountry)));
        }

        DeliveryStatus overallBefore = delivery.overallStatus();
        String trackingNumber = trackingNumberFor(carrier.getCarrierCode(), request.trackingNumber(), orderId, shipment.getSequenceNo());
        if (trackingNumber == null) {
            log.warn("송장번호가 비었다(테스트 택배사가 아님): orderId={} 택배사={}", orderId, carrier.getCarrierCode());
            return Optional.empty();
        }
        shipment.assignTracking(carrier.getCarrierCode(), trackingNumber,
                carrier.isSupportsTracking());
        if (request.customsClearanceNo() != null || request.customsDeclarationNo() != null) {
            shipment.setCustomsInfo(request.customsClearanceNo(), request.customsDeclarationNo());
        }

        // 새로 만든 상자(분할 배송)는 먼저 persist 한다 — 이미 관리되는 배송을 saveAndFlush(= merge)하면 새 상자는 사본으로
        // 저장되고 이 `shipment` 는 id 없는 채로 남아 응답(Map.of(shipmentId …))이 NPE → 500 이 된다(저장은 됐는데 실패로 보인다).
        // [JA] 新しい箱(分割配送)は先に persist する。merge だと箱は写しとして保存され、この shipment は id なしのまま応答で NPE になる。
        if (shipment.getShipmentId() == null) {
            shipmentRepository.save(shipment);
        }
        deliveryRepository.saveAndFlush(delivery);
        log.info("송장 등록: orderId={} 상자={} 택배사={} 송장={}",
                orderId, shipment.getSequenceNo(), carrier.getCarrierCode(), trackingNumber);

        // 주문 전체 상태가 바뀌었을 때만 — 두 번째 상자의 송장은 주문을 다시 "발송" 으로 돌리지 않는다.
        // [JA] 注文全体の状態が変わったときだけ — 二つ目の箱の送り状は注文を再び「発送」に戻さない。
        publisher.publishIfOverallChanged(delivery, overallBefore);
        return Optional.of(shipment);
    }

    /**
     * 배송지를 변경한다 — <b>발송 전에만</b>.
     *
     * <p>집화된 뒤에는 실물이 택배사 손에 있어 우리가 목적지를 바꿀 수 없다. 바꿨다고 기록만
     * 하면 실물과 기록이 어긋나 분쟁 때 오히려 불리한 증거가 된다.
     *
     * @return 변경 이력. 권한이 없거나 변경 불가 상태면 비어 있음
     * <p>[JA] 配送先を変更する — <b>発送前だけ</b>。
     * 集荷された後は現物が宅配業者の手にあり、こちらで宛先を変えられない。変えたと記録だけすると、
     * 現物と記録がずれて紛争時にかえって不利な証拠になる。
     * 戻り値: 変更履歴。権限がないか変更不可の状態なら空。
     */
    @Transactional
    public Optional<AddressChange> changeAddress(Long customerId, Long orderId,
                                                 AddressChangeRequest request) {
        Optional<Delivery> found = deliveryRepository.findByOrderId(orderId);
        if (found.isEmpty() || !found.get().getCustomerId().equals(customerId)) {
            // 남의 배송이면 없는 것처럼 취급한다 — 403 은 "그 주문은 존재한다"를 알려주는 셈이다.
            // [JA] 他人の配送なら存在しないものとして扱う — 403 は「その注文は存在する」と教えるようなものである。
            return Optional.empty();
        }
        Delivery delivery = found.get();

        AddressChange change = delivery.changeAddress(
                customerId, request.recipientName(), request.recipientPhone(),
                request.postalCode(), request.addressLine1(), request.addressLine2(),
                request.city(), request.state(), request.country(),
                request.deliveryMemo(), request.reason());

        if (change == null) {
            log.info("발송 후라 주소를 변경할 수 없음: orderId={}", orderId);
            return Optional.empty();
        }
        deliveryRepository.saveAndFlush(delivery);
        log.info("배송지 변경: orderId={} by={}", orderId, customerId);
        return Optional.of(change);
    }

    /**
     * 발송 전 배송 취소.
     *
     * <p>취소된 배송을 재사용해 재주문을 붙이지 않는다 — 재주문은 새 주문이므로 새 배송이
     * 생기고, {@code reorderedFromOrderId} 로 연결된다. 재사용하면 취소 이력과 새 배송
     * 이력이 한 행에 뒤섞여 무엇이 언제 일어났는지 알 수 없게 된다.
     * <p>[JA] 発送前の配送キャンセル。
     * キャンセルされた配送を再利用して再注文を付けない — 再注文は新しい注文なので新しい配送ができ、{@code reorderedFromOrderId} でつながる。
     * 再利用するとキャンセル履歴と新しい配送履歴が一行に混ざり、何がいつ起きたのか分からなくなる。
     */
    @Transactional
    public boolean cancel(Long customerId, Long orderId) {
        Optional<Delivery> found = deliveryRepository.findByOrderId(orderId);
        if (found.isEmpty() || !found.get().getCustomerId().equals(customerId)) {
            return false;
        }
        Delivery delivery = found.get();
        if (!delivery.cancel()) {
            log.info("발송 후라 취소할 수 없음: orderId={} — 반품 절차가 필요하다", orderId);
            return false;
        }
        deliveryRepository.saveAndFlush(delivery);
        publisher.publish(delivery, DeliveryStatus.CANCELLED);
        log.info("배송 취소: orderId={}", orderId);
        return true;
    }

    /**
     * 결제가 취소·환불됐을 때의 취소 — 손님이 아니라 <b>시스템</b>이 부른다.
     *
     * <p>{@link #cancel(Long, Long)} 과 같은 규칙(발송 전에만)이지만 소유권 검사가 없다.
     * 결제 이벤트에는 부르는 사람이 없다. 배송이 없거나 이미 집화됐으면 조용히 false —
     * 재전달돼도, 반품 절차로 넘어갔어도 해가 없다.
     * <p>[JA] 決済がキャンセル・返金されたときのキャンセル — 顧客ではなく<b>システム</b>が呼ぶ。
     * {@link #cancel(Long, Long)} と同じ規則(発送前だけ)だが所有権の検査がない。決済イベントには呼ぶ人がいない。
     * 配送がないかすでに集荷されていれば黙って false — 再配信されても、返品手続きに移っていても害はない。
     */
    @Transactional
    public boolean cancelByOrder(Long orderId) {
        Optional<Delivery> found = deliveryRepository.findByOrderId(orderId);
        if (found.isEmpty()) {
            return false;
        }
        Delivery delivery = found.get();
        if (delivery.overallStatus() == DeliveryStatus.CANCELLED) {
            return false;
        }
        if (!delivery.cancel()) {
            log.info("결제가 취소됐지만 이미 발송된 배송이라 취소하지 않음: orderId={} — 반품 절차", orderId);
            return false;
        }
        deliveryRepository.saveAndFlush(delivery);
        publisher.publish(delivery, DeliveryStatus.CANCELLED);
        return true;
    }

    /**
     * 배송 수량을 주문의 보낼 수(배정된 수)에 다시 맞춘다 — 재고 부족이 배송 생성보다 늦게 적혔을 때(5단계 15, {@code delivery-resync}).
     * 규칙은 {@link Delivery#syncShippableQuantities}. 배송이 아직 없으면 할 일이 없다(만들 때 이미 배정된 수를 읽는다).
     * 송장이 붙은 상자의 초과분은 고치지 않고 "수동 확인 필요" 로 남긴다(환불은 이미 나갔다 — 실물만 맞추면 된다).
     * [JA] 配送数量を注文の送る数に合わせ直す — 在庫不足が配送作成より遅れて記録されたとき。送り状のある箱の超過分は直さず手動確認へ。
     */
    @Transactional
    public Optional<Delivery.QuantitySync> syncShippable(Long orderId, java.util.Map<Long, Integer> shippable) {
        Optional<Delivery> found = deliveryRepository.findByOrderId(orderId);
        if (found.isEmpty() || found.get().overallStatus() == DeliveryStatus.CANCELLED) {
            log.info("배송 수량 다시 맞추기 — 배송이 없거나 취소됨, 할 일 없음: orderId={}", orderId);
            return Optional.empty();
        }
        Delivery delivery = found.get();
        Delivery.QuantitySync sync = delivery.syncShippableQuantities(shippable);
        if (sync.changed()) {
            deliveryRepository.saveAndFlush(delivery);
            log.warn("배송 수량 다시 맞춤(재고 부족): orderId={} 줄인 수={} 취소한 상자={}", orderId, sync.reducedUnits(),
                    sync.cancelledShipments());
        }
        if (!sync.dispatchedExcess().isEmpty()) {
            log.error("재고 부족분이 이미 송장이 붙은 상자에 있다 — 수동 확인 필요(실물 · 출고 취소). orderId={} 품목별 초과={}",
                    orderId, sync.dispatchedExcess());
        }
        return Optional.of(sync);
    }

    /**
     * 송장을 기다리는 배송 — 관리자 화면의 기본 목록. 오래된 것부터.
     *
     * <p>"기다린다" 는 것은 상자 중 하나라도 송장 없이 {@code PENDING} 인 것이다.
     * 분할 배송에서 첫 상자만 보냈어도 여기 남는다.
     * <p>[JA] 送り状を待っている配送 — 管理画面の既定の一覧。古い順。
     * 「待っている」とは箱のうち一つでも送り状なしで {@code PENDING} のものである。分割配送で最初の箱だけ送ってもここに残る。
     */
    @Transactional(readOnly = true)
    public List<Delivery> findAwaitingTracking(int size) {
        return deliveryRepository.findAwaitingTracking(PageRequest.of(0, Math.min(Math.max(size, 1), 100)));
    }

    /** 최근 배송 전체 — 관리자가 등록한 송장을 확인하거나 진행을 볼 때. */
    // [JA] 最近の配送全体 — 管理者が登録した送り状を確認したり進捗を見たりするとき。
    @Transactional(readOnly = true)
    public List<Delivery> findRecent(int size) {
        return deliveryRepository.findAllByOrderByCreatedAtDesc(PageRequest.of(0, Math.min(Math.max(size, 1), 100)));
    }

    @Transactional(readOnly = true)
    public Optional<Delivery> findByOrder(Long customerId, Long orderId) {
        return deliveryRepository.findByOrderId(orderId)
                .filter(d -> d.getCustomerId().equals(customerId));
    }

    @Transactional(readOnly = true)
    public List<Delivery> findByCustomer(Long customerId, int size) {
        return deliveryRepository.findByCustomerIdOrderByCreatedAtDesc(
                customerId, PageRequest.of(0, Math.min(Math.max(size, 1), 50)));
    }

    @Transactional(readOnly = true)
    public List<Carrier> activeCarriers() {
        return carrierRepository.findByActiveTrue();
    }

    /**
     * 송장 등록 화면에 고르라고 내놓는 택배사 — 모의 택배사는 개발 스위치가 켜진 곳에서만(docs/133 §5-5). 이름 찾기
     * ({@link #activeCarriers})는 거르지 않는다 — 합성 배송의 택배사 이름은 보여야 한다.
     * [JA] 送り状登録画面で選ばせる宅配会社 — 模擬の宅配会社は開発スイッチが有効な場所だけ。名前の検索は絞らない。
     */
    @Transactional(readOnly = true)
    public List<Carrier> selectableCarriers() {
        return carrierRepository.findByActiveTrue().stream()
                .filter(c -> syntheticPolicy.listed(c.getCarrierCode())).toList();
    }
}
