package com.project.delivery_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.project.delivery_service.domain.Delivery;
import com.project.delivery_service.domain.DeliveryStatus;
import com.project.delivery_service.dto.AddressChangeRequest;
import com.project.delivery_service.publisher.DeliveryStatusPublisher;
import com.project.delivery_service.repository.CarrierRepository;
import com.project.delivery_service.repository.DeliveryRepository;
import com.project.delivery_service.repository.ShipmentRepository;

/**
 * 🔒 배송의 소유권 — 남의 주문 번호를 넣어도 조회 · 배송지 변경 · 취소가 되지 않는다("남의 자원은 403 이 아니라 404").
 *
 * <p>컨트롤러가 {@code findByOrder} 로 먼저 거르지만, 서비스의 바꾸는 메서드도 소유자를 다시 본다(이중 방어). 둘 중 하나만
 * 남아도 막히므로, 여기서는 서비스 쪽을 따로 본다 — 컨트롤러 쪽은 {@code DeliveryControllerAuthorizationTest}.
 *
 * <p>[JA] 配送の所有権 — 他人の注文番号を入れても照会 · 配送先変更 · 取消ができない。コントローラーが先に絞るが、
 * サービスの変更メソッドも所有者を見直す(二重の防御)。ここではサービス側を単独で見る。
 */
@DisplayName("배송 소유권 — 남의 주문은 조회 · 변경 · 취소되지 않는다")
class DeliveryOwnershipTest {

    private static final long OWNER = 10L;
    private static final long STRANGER = 99L;

    private DeliveryRepository deliveryRepository;
    private DeliveryStatusPublisher publisher;
    private DeliveryService service;
    private Delivery delivery;

    @BeforeEach
    void setUp() {
        deliveryRepository = mock(DeliveryRepository.class);
        publisher = mock(DeliveryStatusPublisher.class);
        service = new DeliveryService(deliveryRepository, mock(ShipmentRepository.class), mock(CarrierRepository.class), publisher);
        ReflectionTestUtils.setField(service, "originCountry", "KR");
        when(deliveryRepository.saveAndFlush(any(Delivery.class))).thenAnswer(i -> i.getArgument(0));
        when(deliveryRepository.save(any(Delivery.class))).thenAnswer(i -> i.getArgument(0));

        delivery = Delivery.builder().orderId(1L).customerId(OWNER).recipientName("홍길동")
                .addressLine1("서울 강남구 테헤란로 1").country("KR").build();
        delivery.addShipment(false);
        when(deliveryRepository.findByOrderId(1L)).thenReturn(Optional.of(delivery));
    }

    private static AddressChangeRequest newAddress() {
        return new AddressChangeRequest(null, null, null, "부산 해운대구 1", null, null, null, "KR", null, null);
    }

    @Test
    @DisplayName("조회 — 소유자에게만 보이고 남에게는 빈 결과(컨트롤러가 404 로 바꾼다)")
    void findByOrderFiltersByOwner() {
        assertThat(service.findByOrder(OWNER, 1L)).contains(delivery);
        assertThat(service.findByOrder(STRANGER, 1L)).isEmpty();
    }

    @Test
    @DisplayName("배송지 변경 — 남의 주문이면 빈 결과이고 주소가 그대로다")
    void strangerCannotChangeAddress() {
        assertThat(service.changeAddress(STRANGER, 1L, newAddress())).isEmpty();
        assertThat(delivery.getAddressLine1()).isEqualTo("서울 강남구 테헤란로 1");
    }

    @Test
    @DisplayName("취소 — 남의 주문이면 false 이고 상태 · 발행이 그대로다")
    void strangerCannotCancel() {
        DeliveryStatus before = delivery.overallStatus();
        assertThat(service.cancel(STRANGER, 1L)).isFalse();
        assertThat(delivery.overallStatus()).isEqualTo(before);
        verifyNoInteractions(publisher);
    }

    @Test
    @DisplayName("🔴 손님 배송 목록의 size 는 1 ~ 50 으로 자른다 — 0 · 음수는 PageRequest 의 예외(500)가 되지 않는다")
    void customerListSizeIsClamped() {
        // [JA] 客の配送一覧の size は 1 〜 50 に丸める — 0 · 負数で PageRequest の例外にしない
        org.mockito.ArgumentCaptor<org.springframework.data.domain.Pageable> page =
                org.mockito.ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);
        for (int size : new int[] {Integer.MIN_VALUE, -1, 0, 1, 20, 50, 51, Integer.MAX_VALUE}) {
            service.findByCustomer(OWNER, size);
        }
        org.mockito.Mockito.verify(deliveryRepository, org.mockito.Mockito.times(8))
                .findByCustomerIdOrderByCreatedAtDesc(org.mockito.ArgumentMatchers.eq(OWNER), page.capture());
        assertThat(page.getAllValues()).extracting(org.springframework.data.domain.Pageable::getPageSize)
                .containsExactly(1, 1, 1, 1, 20, 50, 50, 50);
    }

    @Test
    @DisplayName("🔴 배송지 변경의 국가 — 이름으로 와도 두 글자 코드로 저장한다(열이 varchar(2))")
    void countryNameIsStoredAsCode() {
        assertThat(service.changeAddress(OWNER, 1L,
                new AddressChangeRequest(null, null, null, "1-1 Marunouchi", null, null, null, "Japan", null, null))).isPresent();
        assertThat(delivery.getCountry()).isEqualTo("JP");
    }
}
