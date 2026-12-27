package com.project.delivery_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import tools.jackson.databind.json.JsonMapper;
import com.project.common.dto.order.OrderShippingDto;
import com.project.delivery_service.carrier.CarrierAdapter;
import com.project.delivery_service.client.OrderServiceClient;
import com.project.delivery_service.config.CarrierConfig;
import com.project.delivery_service.domain.Carrier;
import com.project.delivery_service.domain.Delivery;
import com.project.delivery_service.domain.DeliveryStatus;
import com.project.delivery_service.domain.Shipment;
import com.project.delivery_service.dto.CreateDeliveryCommand;
import com.project.delivery_service.dto.RegisterTrackingRequest;
import com.project.delivery_service.listener.PaymentCompletedListener;
import com.project.delivery_service.publisher.DeliveryStatusPublisher;
import com.project.delivery_service.repository.CarrierRepository;
import com.project.delivery_service.repository.DeliveryRepository;
import com.project.delivery_service.repository.ShipmentRepository;

/**
 * 매일 합성 고객 여정의 배송(docs/133 §5-5) — 모의 택배사는 합성 주문의 배송에만 붙고, 합성 배송에는 모의 택배사만 붙는다.
 * [JA] 毎日の合成顧客の旅の配送 — 模擬の宅配会社は合成注文の配送にだけ付き、合成の配送には模擬の宅配会社だけが付く。
 */
@DisplayName("합성 여정의 배송 — 모의 송장은 합성 주문에만")
class SyntheticDeliveryTest {

    private static final long ORDER = 889196209423729897L;

    private DeliveryRepository deliveryRepository;
    private DeliveryStatusPublisher publisher;
    private CarrierRepository carriers;

    @BeforeEach
    void setUp() {
        deliveryRepository = mock(DeliveryRepository.class);
        publisher = mock(DeliveryStatusPublisher.class);
        carriers = mock(CarrierRepository.class);
        Carrier simulated = new Carrier("SIMULATED", "테스트배송", "Simulated", null, true);
        Carrier post = new Carrier("KOREA_POST", "우체국택배", "Korea Post", null, true);
        when(carriers.findById("SIMULATED")).thenReturn(Optional.of(simulated));
        when(carriers.findById("KOREA_POST")).thenReturn(Optional.of(post));
        when(carriers.findByActiveTrue()).thenReturn(List.of(post, simulated));
        when(deliveryRepository.findByOrderId(anyLong())).thenReturn(Optional.empty());
        when(deliveryRepository.saveAndFlush(any(Delivery.class))).thenAnswer(i -> i.getArgument(0));
    }

    /** @param journey 여정 스위치 · @param devSimulator 개발 스위치(운영은 false) [JA] 旅のスイッチ · 開発スイッチ(本番は false) */
    private DeliveryService service(boolean journey, boolean devSimulator) {
        DeliveryService s = new DeliveryService(deliveryRepository, mock(ShipmentRepository.class), carriers, publisher);
        ReflectionTestUtils.setField(s, "originCountry", "KR");
        s.setSyntheticPolicy(new SyntheticDeliveryPolicy(journey, devSimulator));
        return s;
    }

    private static CreateDeliveryCommand command(long orderId, boolean synthetic) {
        return new CreateDeliveryCommand(orderId, 9001L, null, "여정 손님", "010-0000-0000", "06236", "서울 강남구 테헤란로 1", null,
                "서울", "서울", "KR", null, List.of(new CreateDeliveryCommand.Item(1L, 10L, "합성 상품", null, 1, "SYN-1")), synthetic);
    }

    private Delivery existing(boolean synthetic) {
        Delivery d = Delivery.builder().orderId(1L).customerId(9001L).recipientName("여정 손님")
                .addressLine1("서울 강남구 테헤란로 1").country("KR").build();
        if (synthetic) {
            d.markSynthetic();
        }
        d.addShipment(false);
        when(deliveryRepository.findByOrderId(1L)).thenReturn(Optional.of(d));
        return d;
    }

    private static RegisterTrackingRequest tracking(String carrier, String number) {
        return new RegisterTrackingRequest(carrier, number, null, null, null);
    }

    // ---------------------------------------------------------------- 스스로 붙이기 [JA] 自分で付ける

    @Test
    @DisplayName("🔴 합성 주문의 배송에는 모의 송장이 스스로 붙는다 — 대기를 먼저 알리고, 붙인 뒤 상태가 바뀐 것을 알린다(관리자 등록과 같은 순서)")
    void syntheticDeliveryGetsSimulatedTrackingByItself() {
        Delivery saved = service(true, false).createFromOrder(command(ORDER, true)).orElseThrow();

        assertThat(saved.isSynthetic()).isTrue();
        Shipment box = saved.getShipments().get(0);
        assertThat(box.getCarrierCode()).isEqualTo("SIMULATED");
        assertThat(box.getTrackingNumber()).isEqualTo("SIM-" + ORDER + "-1");
        assertThat(box.getNextPollAt()).as("폴러가 집어 가야 진행한다").isNotNull();
        InOrder order = inOrder(publisher);
        order.verify(publisher).publish(saved, DeliveryStatus.PENDING);
        order.verify(publisher).publishIfOverallChanged(saved, DeliveryStatus.PENDING);
    }

    @Test
    @DisplayName("🔴 진짜 주문의 배송에는 붙지 않는다 — 여정이 켜져 있어도 송장 대기로 남는다(물건이 가지 않았는데 배송 완료가 되지 않는다)")
    void realDeliveryStaysAwaitingTracking() {
        Delivery saved = service(true, false).createFromOrder(command(ORDER, false)).orElseThrow();

        assertThat(saved.isSynthetic()).isFalse();
        assertThat(saved.getShipments().get(0).getTrackingNumber()).isNull();
        assertThat(saved.getShipments().get(0).getCarrierCode()).isNull();
        verify(publisher, never()).publishIfOverallChanged(any(), any());
    }

    @Test
    @DisplayName("🔴 여정 스위치가 꺼져 있으면 합성 주문의 배송에도 붙지 않는다 — 표지는 남는다(끄기 하나로 멈춘다)")
    void switchOffAttachesNothing() {
        Delivery saved = service(false, true).createFromOrder(command(ORDER, true)).orElseThrow();

        assertThat(saved.isSynthetic()).isTrue();
        assertThat(saved.getShipments().get(0).getTrackingNumber()).isNull();
        verify(publisher, never()).publishIfOverallChanged(any(), any());
    }

    @Test
    @DisplayName("송장번호는 주문 번호로 정한다 — 열에 하나는 SIMFAIL-(배달 실패 뒤 완료), 나머지는 SIM-")
    void everyTenthOrderTakesTheFailedAttemptScript() {
        assertThat(SyntheticDeliveryPolicy.trackingNumberFor(120L, 1)).isEqualTo("SIMFAIL-120-1");
        assertThat(SyntheticDeliveryPolicy.trackingNumberFor(121L, 1)).isEqualTo("SIM-121-1");
        assertThat(SyntheticDeliveryPolicy.trackingNumberFor(129L, 2)).isEqualTo("SIM-129-2");
        long failed = java.util.stream.LongStream.range(1000, 2000)
                .filter(id -> SyntheticDeliveryPolicy.trackingNumberFor(id, 1).startsWith("SIMFAIL-")).count();
        assertThat(failed).isEqualTo(100);
    }

    // ---------------------------------------------------------------- 손으로 등록(관리자) [JA] 手で登録(管理者)

    @Test
    @DisplayName("🔴 운영(개발 스위치 꺼짐): 진짜 주문의 배송에는 모의 택배사를 등록할 수 없다 — 여정이 켜져 있어도")
    void realDeliveryCannotUseTheSimulatorInProduction() {
        Delivery real = existing(false);

        assertThatThrownBy(() -> service(true, false).registerTracking(1L, tracking("SIMULATED", null)))
                .isInstanceOf(TrackingRejectedException.class);

        assertThat(real.getShipments().get(0).getTrackingNumber()).isNull();
        verify(deliveryRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("🔴 합성 주문의 배송에는 실제 택배사 송장을 등록할 수 없다 — 17TRACK 한도를 쓰지 않는다(개발 스위치와 무관)")
    void syntheticDeliveryCannotUseARealCarrier() {
        Delivery synthetic = existing(true);

        for (boolean dev : new boolean[] { false, true }) {
            assertThatThrownBy(() -> service(true, dev).registerTracking(1L, tracking("KOREA_POST", "1234567890123")))
                    .as("개발 스위치 " + dev).isInstanceOf(TrackingRejectedException.class);
        }
        assertThat(synthetic.getShipments().get(0).getTrackingNumber()).isNull();
    }

    @Test
    @DisplayName("반대 방향 — 진짜 배송의 실제 택배사 · 합성 배송의 모의 택배사(손으로 다시 붙이기) · 개발 스위치가 켜진 곳의 모의 택배사는 그대로 된다")
    void allowedCombinationsStillWork() {
        existing(false);
        assertThat(service(true, false).registerTracking(1L, tracking("KOREA_POST", "1234567890123"))).isPresent();

        existing(true);
        assertThat(service(true, false).registerTracking(1L, tracking("SIMULATED", "SIMEXC-1-1"))).isPresent();

        existing(false);
        assertThat(service(false, true).registerTracking(1L, tracking("SIMULATED", null))).isPresent();
    }

    @Test
    @DisplayName("🔴 여정도 개발 스위치도 꺼져 있으면 합성 배송에도 모의 택배사를 등록할 수 없다")
    void bothSwitchesOffRejectsTheSimulatorEverywhere() {
        existing(true);

        assertThatThrownBy(() -> service(false, false).registerTracking(1L, tracking("SIMULATED", null)))
                .isInstanceOf(TrackingRejectedException.class);
    }

    @Test
    @DisplayName("🔴 운영의 송장 등록 화면 목록에 모의 택배사가 없다 · 이름 찾기(내 배송의 택배사 이름)는 거르지 않는다")
    void simulatorIsNotSelectableInProduction() {
        assertThat(service(true, false).selectableCarriers()).extracting(Carrier::getCarrierCode).containsExactly("KOREA_POST");
        assertThat(service(true, false).activeCarriers()).extracting(Carrier::getCarrierCode).contains("SIMULATED");
        assertThat(service(false, true).selectableCarriers()).extracting(Carrier::getCarrierCode)
                .containsExactly("KOREA_POST", "SIMULATED");
    }

    @Test
    @DisplayName("정책 빈이 없는 곳(손으로 만든 서비스)의 기본값은 규칙이 생기기 전의 동작이다 — 스스로 붙이지 않고 모의 택배사는 누구에게나")
    void defaultPolicyKeepsTheOldBehaviour() {
        DeliveryService plain = new DeliveryService(deliveryRepository, mock(ShipmentRepository.class), carriers, publisher);
        ReflectionTestUtils.setField(plain, "originCountry", "KR");

        assertThat(plain.createFromOrder(command(ORDER, true)).orElseThrow().getShipments().get(0).getTrackingNumber()).isNull();
        existing(false);
        assertThatCode(() -> plain.registerTracking(1L, tracking("SIMULATED", null))).doesNotThrowAnyException();
    }

    // ---------------------------------------------------------------- 표지가 오는 길 [JA] 印が来る道

    @Test
    @DisplayName("🔴 합성 표지는 order-service 가 답한 값만 — 결제 이벤트에 실려 온 synthetic 으로는 켜지지 않는다")
    void markerComesOnlyFromTheOrderService() throws Exception {
        DeliveryService deliveries = mock(DeliveryService.class);
        OrderServiceClient orders = mock(OrderServiceClient.class);
        when(deliveries.createFromOrder(any())).thenReturn(Optional.empty());
        PaymentCompletedListener listener = new PaymentCompletedListener(deliveries, orders, com.project.common.json.PlainJson.MAPPER,
                com.project.common.outbox.OutboxTraceContext.NOOP);
        OrderShippingDto.Address seoul = new OrderShippingDto.Address("여정 손님", "010-0000-0000", "06236",
                "서울 강남구 테헤란로 1", null, "서울", "서울", "KR");

        when(orders.shipping(1L)).thenReturn(new OrderShippingDto(1L, 9001L, "PAID", seoul, List.of(), true));
        when(orders.shipping(2L)).thenReturn(new OrderShippingDto(2L, 7L, "PAID", seoul, List.of()));
        listener.onPayment(List.of("{\"orderId\":1,\"customerId\":9001,\"paymentStatus\":\"COMPLETED\"}",
                "{\"orderId\":2,\"customerId\":7,\"paymentStatus\":\"COMPLETED\",\"synthetic\":true}",
                // 주소가 실려 온 이벤트(다른 발행자 · 미래 스키마) — order-service 에 묻지 않으므로 표지도 없다
                // [JA] 住所が載ってきたイベント — order-service に問い合わせないので印も無い。
                "{\"orderId\":3,\"customerId\":7,\"paymentStatus\":\"COMPLETED\",\"synthetic\":true,"
                        + "\"shippingAddress\":{\"recipientName\":\"a\",\"address1\":\"b\",\"country\":\"KR\"}}"), null);

        ArgumentCaptor<CreateDeliveryCommand> sent = ArgumentCaptor.forClass(CreateDeliveryCommand.class);
        verify(deliveries, org.mockito.Mockito.times(3)).createFromOrder(sent.capture());
        assertThat(sent.getAllValues()).extracting(CreateDeliveryCommand::orderId).containsExactly(1L, 2L, 3L);
        assertThat(sent.getAllValues()).extracting(CreateDeliveryCommand::synthetic).containsExactly(true, false, false);
    }

    @Test
    @DisplayName("관리자 복구로 만든 배송도 주문의 표지를 따른다")
    void backfillCarriesTheMarker() {
        DeliveryService deliveries = mock(DeliveryService.class);
        OrderServiceClient orders = mock(OrderServiceClient.class);
        when(deliveries.createFromOrder(any())).thenReturn(Optional.empty());
        when(orders.shipping(eq(1L))).thenReturn(new OrderShippingDto(1L, 9001L, "PAID", new OrderShippingDto.Address("여정 손님",
                null, null, "서울 강남구 테헤란로 1", null, null, null, "KR"), List.of(), true));

        new DeliveryBackfillService(deliveries, orders).createFromOrder(1L);

        ArgumentCaptor<CreateDeliveryCommand> sent = ArgumentCaptor.forClass(CreateDeliveryCommand.class);
        verify(deliveries).createFromOrder(sent.capture());
        assertThat(sent.getValue().synthetic()).isTrue();
    }

    @Test
    @DisplayName("옛 order-service 의 응답(표지 없음)은 진짜 주문으로 읽힌다 — 섞여 도는 배포 중에도 모의 송장이 잘못 붙지 않는다")
    void oldOrderServiceResponseIsARealOrder() throws Exception {
        OrderShippingDto dto = com.project.common.json.PlainJson.MAPPER.readValue(
                "{\"orderId\":1,\"customerId\":7,\"orderStatus\":\"PAID\",\"address\":null,\"items\":[]}", OrderShippingDto.class);
        assertThat(dto.synthetic()).isFalse();
    }

    // ---------------------------------------------------------------- 어댑터가 뜨는 조건 [JA] アダプターが立つ条件

    @Test
    @DisplayName("🔴 운영 설정(개발 스위치 꺼짐)에서도 여정이 켜지면 모의 어댑터가 뜬다 · 둘 다 꺼지면 뜨지 않는다")
    void simulatorAdapterStartsForTheJourney() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withBean(JsonMapper.class)
                .withUserConfiguration(CarrierConfig.class);

        runner.withPropertyValues("delivery.carriers.simulated.enabled=false", "SYNTHETIC_JOURNEY_ENABLED=true").run(ctx ->
                assertThat(ctx.getBeansOfType(CarrierAdapter.class).values()).extracting(CarrierAdapter::carrierCode).contains("SIMULATED"));
        runner.withPropertyValues("delivery.carriers.simulated.enabled=false", "SYNTHETIC_JOURNEY_ENABLED=false").run(ctx ->
                assertThat(ctx.getBeansOfType(CarrierAdapter.class).values()).extracting(CarrierAdapter::carrierCode)
                        .doesNotContain("SIMULATED"));
        runner.withPropertyValues("delivery.carriers.simulated.enabled=false").run(ctx ->
                assertThat(ctx.getBeansOfType(CarrierAdapter.class).values()).extracting(CarrierAdapter::carrierCode)
                        .doesNotContain("SIMULATED"));
        runner.run(ctx -> assertThat(ctx.getBeansOfType(CarrierAdapter.class).values()).extracting(CarrierAdapter::carrierCode)
                .as("개발 기본값").contains("SIMULATED"));
    }
}
