package com.project.delivery_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.delivery_service.domain.Delivery;
import com.project.delivery_service.domain.Shipment;
import com.project.delivery_service.dto.RegisterTrackingRequest;
import com.project.delivery_service.publisher.DeliveryStatusPublisher;
import com.project.delivery_service.repository.CarrierRepository;
import com.project.delivery_service.repository.DeliveryRepository;
import com.project.delivery_service.repository.ShipmentRepository;

/**
 * 분할 배송 — 같은 주문에 송장을 한 번 더 걸면 새 상자가 생기고, <b>돌려준 상자에 id 가 있다</b>(실제 PostgreSQL · 실제 JPA).
 *
 * <p>🐛 2026-12-07 실습 D 재실행: 두 번째 송장 등록 46건이 저장은 됐는데 500 — 이미 관리되는 배송을 {@code saveAndFlush}(= merge)하면 새 상자는
 * 사본으로 저장되고 서비스가 쥔 상자는 id 없는 채로 남아, 컨트롤러의 {@code Map.of("shipmentId", …)} 가 NPE 였다. 모형(mock) 저장소로는
 * merge 의 사본을 볼 수 없어 실제 JPA 로 확인한다.
 *
 * <p>[JA] 分割配送 — 同じ注文に送り状をもう一度付けると新しい箱ができ、返した箱に id がある。以前は merge で箱が写しとして保存され、
 *      サービスが持つ箱は id なしのまま応答で NPE(500)だった。モックでは merge の写しが見えないので実 JPA で確かめる。
 */
@Tag("containers")
@Testcontainers
@DataJpaTest(properties = {
        "spring.cloud.config.enabled=false",
        "eureka.client.enabled=false",
        "spring.jpa.hibernate.ddl-auto=validate",
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DisplayName("분할 배송 송장 — 새 상자에 id (실제 PostgreSQL)")
class SplitShipmentTrackingJpaTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("deliverydb").withUsername("product").withPassword("testpw");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired DeliveryRepository deliveryRepository;
    @Autowired ShipmentRepository shipmentRepository;
    @Autowired CarrierRepository carrierRepository;
    @Autowired JdbcTemplate jdbc;

    @Test
    @DisplayName("🔴 송장을 두 번 걸면 두 번째 상자도 id 를 가진 채 돌아오고 DB 에 상자 둘")
    void secondTrackingReturnsPersistedShipment() {
        Delivery delivery = Delivery.builder().orderId(42L).customerId(7L).recipientName("홍길동").recipientPhone("010-1234-5678")
                .postalCode("06236").addressLine1("서울 강남구 테헤란로 1").city("서울").state("서울").country("KR").build();
        delivery.addShipment(false);
        deliveryRepository.saveAndFlush(delivery);

        DeliveryService service = new DeliveryService(deliveryRepository, shipmentRepository, carrierRepository,
                mock(DeliveryStatusPublisher.class));
        RegisterTrackingRequest req = new RegisterTrackingRequest("SIMULATED", null, null, null, null);

        Optional<Shipment> first = service.registerTracking(42L, req);
        Optional<Shipment> second = service.registerTracking(42L, req);

        assertThat(first).isPresent();
        assertThat(first.get().getShipmentId()).isNotNull();
        assertThat(second).isPresent();
        assertThat(second.get().getSequenceNo()).isEqualTo(2);
        assertThat(second.get().getShipmentId()).as("새 상자의 id — 없으면 컨트롤러 응답이 NPE(500)").isNotNull();
        List<Long> ids = jdbc.queryForList("SELECT shipment_id FROM delivery.shipment WHERE delivery_id = ? ORDER BY sequence_no",
                Long.class, delivery.getDeliveryId());
        assertThat(ids).containsExactly(first.get().getShipmentId(), second.get().getShipmentId());
    }

    /** 합성 여정의 배송(docs/133 §5-5, V7) — 표지 열이 실제 스키마에 있고 엔티티와 맞는다(ddl-auto=validate), 값이 오간다. */
    // [JA] 合成の旅の配送(V7) — 印の列が実際のスキーマにあり、エンティティと合い、値が往復する。
    @Test
    @DisplayName("🔴 합성 표지(V7)가 저장되고 스스로 붙인 모의 송장이 DB 에 남는다 · 표지 없는 배송은 false")
    void syntheticMarkerAndSelfAttachedTrackingArePersisted() {
        DeliveryService service = new DeliveryService(deliveryRepository, shipmentRepository, carrierRepository,
                mock(DeliveryStatusPublisher.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "originCountry", "KR");
        service.setSyntheticPolicy(new SyntheticDeliveryPolicy(true, false));

        service.createFromOrder(new com.project.delivery_service.dto.CreateDeliveryCommand(77L, 9001L, null, "여정 손님", null, "06236",
                "서울 강남구 테헤란로 1", null, "서울", "서울", "KR", null, List.of(), true)).orElseThrow();
        service.createFromOrder(new com.project.delivery_service.dto.CreateDeliveryCommand(78L, 7L, null, "홍길동", null, "06236",
                "서울 강남구 테헤란로 1", null, "서울", "서울", "KR", null, List.of())).orElseThrow();

        assertThat(jdbc.queryForObject("SELECT synthetic FROM delivery.delivery WHERE order_id = 77", Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT synthetic FROM delivery.delivery WHERE order_id = 78", Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("SELECT s.carrier_code || ' ' || s.tracking_number FROM delivery.shipment s"
                + " JOIN delivery.delivery d ON d.delivery_id = s.delivery_id WHERE d.order_id = 77", String.class))
                .isEqualTo("SIMULATED SIM-77-1");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM delivery.shipment s JOIN delivery.delivery d"
                + " ON d.delivery_id = s.delivery_id WHERE d.order_id = 78 AND s.tracking_number IS NOT NULL", Integer.class)).isZero();
        assertThat(jdbc.queryForMap("SELECT is_nullable, column_default FROM information_schema.columns WHERE table_schema = 'delivery'"
                + " AND table_name = 'delivery' AND column_name = 'synthetic'")).containsEntry("is_nullable", "NO")
                .containsEntry("column_default", "false");
    }
}
