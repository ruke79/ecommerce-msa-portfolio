package com.project.order_service.controller;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.project.common.dto.order.OrderDto;
import com.project.order_service.service.OrderService;

/**
 * 주문 목록의 다음 커서는 문자열이다 — TSID 를 숫자로 주면 JS 가 끝자리를 반올림해 다음 묶음에 앞 주문이 겹친다.
 * [JA] 注文一覧の次のカーソルは文字列 — TSID を数値で返すと JS が末尾を丸め、次のページに前の注文が重なる。
 */
@DisplayName("주문 목록 커서")
class OrdersPageCursorTest {

    private static final String LAST = "718203948576120871";    // double 로는 …120800 이 된다 ／ [JA] double では …120800 になる

    private final OrderService orderService = mock(OrderService.class);
    private final MockMvc mvc;

    OrdersPageCursorTest() {
        OrderController controller = new OrderController();
        ReflectionTestUtils.setField(controller, "orderService", orderService);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("🔴 다음이 있으면 마지막 주문 id 를 문자열 그대로")
    void nextCursorIsTheLastIdAsString() throws Exception {
        when(orderService.getOrdersPage(7L, "", null, 1))
                .thenReturn(new PageImpl<>(List.of(OrderDto.builder().id(LAST).build())));

        mvc.perform(get("/api/order/orders/page").param("size", "1").header("User-Id", "7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nextCursor").value(LAST))
                .andExpect(jsonPath("$.nextCursor").isString());
    }

    @Test
    @DisplayName("덜 받았으면 \"-1\" — 화면은 Number(next) === -1 로 멈춘다")
    void shortPageEnds() throws Exception {
        when(orderService.getOrdersPage(7L, "", null, 10))
                .thenReturn(new PageImpl<>(List.of(OrderDto.builder().id(LAST).build())));

        mvc.perform(get("/api/order/orders/page").header("User-Id", "7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nextCursor").value("-1"));
    }
}
