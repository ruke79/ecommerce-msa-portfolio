package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.catalog_service.model.Product;
import com.project.catalog_service.model.ProductSize;
import com.project.catalog_service.model.ProductSku;
import com.project.catalog_service.repository.jpa.data.ProductSizeRepository;
import com.project.catalog_service.repository.jpa.data.ProductSkuRepository;
import com.project.catalog_service.repository.jpa.data.StockReservationRepository;
import com.project.common.dto.stock.StockReservationRequest;
import com.project.common.grpc.StockReservationMapping;
import com.project.common.grpc.stock.v1.ReserveRequest;

/**
 * docs/133 §5-4 — 합성 고객의 주문은 <b>진짜 상품의 재고</b>를 잡지 못한다(P0 재현 ⑩ · ⑪ 을 P1-3 에서 뒤집었다).
 * [JA] docs/133 §5-4 — 合成顧客の注文は本物の商品の在庫を確保できない(P0 の再現 ⑩ · ⑪ を P1-3 で反転した)。
 *
 * <p>P0 에서는 catalog 가 누가 주문했는지 몰랐다 — 예약 요청에도 상품에도 가를 값이 없어, 합성 주문 하나가 진짜 손님의 마지막 재고를
 * 가져갔다. 지금은 예약 요청이 {@code synthetic} 을 싣고 상품에 표지(V36)가 있어, 어긋난 짝은 '재고 없음' 으로 거절된다.
 * 실제 DB · Hibernate 로는 {@code SyntheticProductVisibilityTest}(컨테이너).
 * [JA] 今は仮押さえの要求が synthetic を載せ、商品に印(V36)があるので、食い違う組は「在庫なし」で拒否される。
 */
@DisplayName("docs/133 P1-3 — 합성 주문은 합성 상품만 잡는다")
class SyntheticStockPollutionTest {

    StockReservationRepository reservations = mock(StockReservationRepository.class);
    ProductSkuRepository skus = mock(ProductSkuRepository.class);
    ProductSizeRepository sizes = mock(ProductSizeRepository.class);
    StockReservationService service;

    @BeforeEach
    void setUp() {
        service = new StockReservationService(reservations, skus, sizes);
        service.setClock(Clock.fixed(Instant.parse("2026-12-24T21:00:00Z"), ZoneOffset.UTC));
        when(reservations.save(any())).thenAnswer(i -> i.getArgument(0));
        when(reservations.findByOrderId(anyLong())).thenReturn(List.of());
    }

    private void stock(long productId, long colorId, String size, int qty, boolean syntheticProduct) {
        ProductSku sku = mock(ProductSku.class);
        Product product = mock(Product.class);
        when(product.isSynthetic()).thenReturn(syntheticProduct);
        when(sku.getProduct()).thenReturn(product);
        when(sku.getSkuproductId()).thenReturn(productId * 100 + colorId);
        when(skus.findForStockUpdate(productId, size, colorId)).thenReturn(Optional.of(sku));
        ProductSize ps = mock(ProductSize.class);
        when(ps.getQuantity()).thenReturn(qty);
        when(sizes.findFirstBySkuSkuproductIdAndSizeOrderBySizeIdAsc(productId * 100 + colorId, size)).thenReturn(Optional.of(ps));
    }

    private static StockReservationRequest order(long orderId, int qty, boolean syntheticOrder) {
        return StockReservationRequest.builder().orderId(orderId).ttlSeconds(1800).synthetic(syntheticOrder)
                .lines(List.of(StockReservationRequest.Line.builder()
                        .productId(1L).colorId(5L).size("M").qty(qty).build()))
                .build();
    }

    private static List<String> fieldNames(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields()).map(Field::getName).map(String::toLowerCase).toList();
    }

    @Test
    @DisplayName("🔴 ⑩ 합성 주문은 진짜 상품의 재고를 잡지 못한다 — 뒤의 진짜 손님은 마지막 둘을 그대로 산다")
    void syntheticOrderCannotHoldRealStock() {
        stock(1, 5, "M", 2, false);
        when(reservations.heldByOthers(eq(1L), eq(5L), eq("M"), any(), any())).thenReturn(0L);

        var refused = service.reserve(order(9001, 2, true));

        assertThat(refused.isHeld()).as("합성 주문 → 진짜 상품").isFalse();
        assertThat(refused.getShortages()).singleElement().satisfies(sh -> assertThat(sh.getAvailable()).isZero());
        verify(reservations, never()).save(any());
        assertThat(service.reserve(order(10, 2, false)).isHeld()).as("진짜 손님 — 재고가 그대로다").isTrue();
    }

    @Test
    @DisplayName("🔴 진짜 주문은 합성 상품을 잡지 못한다 — id 를 아는 손님도 시험용 상품을 살 수 없다")
    void realOrderCannotHoldSyntheticStock() {
        stock(1, 5, "M", 100, true);
        when(reservations.heldByOthers(eq(1L), eq(5L), eq("M"), any(), any())).thenReturn(0L);

        assertThat(service.reserve(order(10, 1, false)).isHeld()).as("진짜 주문 → 합성 상품").isFalse();
        verify(reservations, never()).save(any());
        assertThat(service.reserve(order(9001, 1, true)).isHeld()).as("합성 주문 → 합성 상품").isTrue();
    }

    @Test
    @DisplayName("상품을 읽지 못하면 진짜 상품으로 본다 — 합성 주문은 잡지 못하고 진짜 주문은 그대로")
    void unknownProductCountsAsReal() {
        stock(1, 5, "M", 2, false);
        when(skus.findForStockUpdate(1L, "M", 5L).get().getProduct()).thenReturn(null);
        when(reservations.heldByOthers(eq(1L), eq(5L), eq("M"), any(), any())).thenReturn(0L);

        assertThat(service.reserve(order(9001, 1, true)).isHeld()).isFalse();
        assertThat(service.reserve(order(10, 1, false)).isHeld()).isTrue();
    }

    @Test
    @DisplayName("⑪ 예약 요청(HTTP · gRPC)과 상품에 합성을 가를 값이 있고, gRPC 변환이 그 값을 잃지 않는다")
    void catalogCanTellSyntheticOrders() {
        assertThat(fieldNames(StockReservationRequest.class)).contains("synthetic");
        assertThat(ReserveRequest.getDescriptor().findFieldByName("synthetic")).isNotNull();
        assertThat(fieldNames(Product.class)).contains("synthetic");

        ReserveRequest wire = StockReservationMapping.toProto(order(9001, 1, true));
        assertThat(wire.getSynthetic()).isTrue();
        assertThat(StockReservationMapping.fromProto(wire).isSynthetic()).isTrue();
        assertThat(StockReservationMapping.fromProto(StockReservationMapping.toProto(order(10, 1, false))).isSynthetic()).isFalse();
        // 옛 클라이언트의 요청(필드 없음)은 진짜 주문으로 읽힌다
        // [JA] 古いクライアントの要求(フィールドなし)は本物の注文として読まれる
        assertThat(StockReservationMapping.fromProto(ReserveRequest.newBuilder().setOrderId(1).build()).isSynthetic()).isFalse();
    }
}
