package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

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
import com.project.common.grpc.stock.v1.ReserveRequest;
import com.project.common.message.dto.request.ProductUpdateRequest;

/**
 * docs/133 §7 P0 — 합성 고객의 주문이 <b>진짜 상품의 재고</b>를 잡고 줄인다.
 * [JA] docs/133 §7 P0 — 合成顧客の注文が本物の商品の在庫を確保し、減らす。
 *
 * <p>catalog 는 누가 주문했는지 모른다 — 예약 요청(gRPC · HTTP)에도, 결제 뒤 차감 이벤트(product-update)에도
 * 손님을 가를 값이 없고, 상품에도 합성 표지가 없다. 그래서 합성 주문 하나가 진짜 손님의 마지막 재고를 가져간다.
 * P1 에서 상품 열 {@code synthetic} 과 order 쪽 '합성 손님은 합성 상품만' 을 넣으면 이 시험을 뒤집는다(docs/133 §5-4).
 * [JA] P1 で商品の synthetic 列と order 側の「合成顧客は合成商品だけ」を入れたら反転する。
 */
@DisplayName("docs/133 P0 — 합성 재고 오염 재현")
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

    private void stock(long productId, long colorId, String size, int qty) {
        ProductSku sku = mock(ProductSku.class);
        when(sku.getSkuproductId()).thenReturn(productId * 100 + colorId);
        when(skus.findForStockUpdate(productId, size, colorId)).thenReturn(Optional.of(sku));
        ProductSize ps = mock(ProductSize.class);
        when(ps.getQuantity()).thenReturn(qty);
        when(sizes.findFirstBySkuSkuproductIdAndSizeOrderBySizeIdAsc(productId * 100 + colorId, size)).thenReturn(Optional.of(ps));
    }

    private static StockReservationRequest order(long orderId, int qty) {
        return StockReservationRequest.builder().orderId(orderId).ttlSeconds(1800)
                .lines(List.of(StockReservationRequest.Line.builder()
                        .productId(1L).colorId(5L).size("M").qty(qty).build()))
                .build();
    }

    private static List<String> fieldNames(Class<?> type) {
        return Arrays.stream(type.getDeclaredFields()).map(Field::getName).map(String::toLowerCase).toList();
    }

    private static boolean mentionsCustomer(List<String> names) {
        return names.stream().anyMatch(n -> Stream.of("customer", "user", "synthetic", "buyer").anyMatch(n::contains));
    }

    @Test
    @DisplayName("P0 ⑩ 합성 주문이 진짜 상품의 마지막 재고 둘을 잡으면, 뒤의 진짜 손님 주문은 품절로 거절된다")
    void syntheticHoldStarvesRealCustomer() {
        stock(1, 5, "M", 2);
        when(reservations.heldByOthers(eq(1L), eq(5L), eq("M"), any(), any())).thenReturn(0L);

        assertThat(service.reserve(order(9001, 2)).isHeld()).as("합성 주문 — 막는 곳이 없다").isTrue();

        when(reservations.heldByOthers(eq(1L), eq(5L), eq("M"), any(), any())).thenReturn(2L);
        assertThat(service.reserve(order(10, 1)).isHeld()).as("진짜 손님 — 품절").isFalse();
    }

    @Test
    @DisplayName("P0 ⑪ 예약 요청 · 차감 이벤트 · 상품 어디에도 손님이나 합성을 가를 값이 없다")
    void catalogCannotTellSyntheticOrders() {
        assertThat(mentionsCustomer(fieldNames(StockReservationRequest.class))).isFalse();
        assertThat(ReserveRequest.getDescriptor().getFields())
                .noneMatch(f -> mentionsCustomer(List.of(f.getName().toLowerCase())));
        assertThat(mentionsCustomer(fieldNames(ProductUpdateRequest.class))).isFalse();
        assertThat(fieldNames(Product.class)).noneMatch(n -> n.contains("synthetic") || n.contains("hidden"));
    }
}
