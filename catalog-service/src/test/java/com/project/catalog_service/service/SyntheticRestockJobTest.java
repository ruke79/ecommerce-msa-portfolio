package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * docs/133 §5-4 — 합성 상품의 재고를 매일 채우는 일. 스위치가 꺼져 있으면 아무 일도 하지 않는다.
 * [JA] docs/133 §5-4 — 合成商品の在庫を毎日補充する仕事。スイッチが切れていれば何もしない。
 */
@DisplayName("docs/133 P1-3 — 합성 상품 재고 채우기")
class SyntheticRestockJobTest {

    ProductService products = mock(ProductService.class);

    @Test
    @DisplayName("🔴 스위치(SYNTHETIC_JOURNEY_ENABLED)가 꺼져 있으면 재고를 건드리지 않는다")
    void disabledDoesNothing() {
        new SyntheticRestockJob(products, false, 100).run();
        verify(products, never()).restockSynthetic(anyInt());
    }

    @Test
    @DisplayName("켜져 있으면 설정한 수량으로 채운다")
    void enabledRestocksToTheConfiguredQuantity() {
        new SyntheticRestockJob(products, true, 100).run();
        verify(products).restockSynthetic(100);
    }

    @Test
    @DisplayName("실패해도 던지지 않는다 — 다음 회차가 다시 한다")
    void failureIsSwallowed() {
        when(products.restockSynthetic(anyInt())).thenThrow(new IllegalStateException("db down"));
        assertThatCode(() -> new SyntheticRestockJob(products, true, 100).run()).doesNotThrowAnyException();
    }
}
