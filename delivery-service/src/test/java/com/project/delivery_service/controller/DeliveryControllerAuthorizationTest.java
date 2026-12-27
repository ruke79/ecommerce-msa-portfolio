package com.project.delivery_service.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.project.delivery_service.dto.RegisterTrackingRequest;
import com.project.delivery_service.service.DeliveryBackfillService;
import com.project.delivery_service.service.DeliveryService;

/**
 * 🔒 배송 API 의 인가 — 송장 등록 · 관리자 목록 · 배송 복구는 관리자만, 손님 경로는 자기 배송만(남의 것은 404).
 *
 * <p>송장 등록은 예전에 역할을 보지 않아 <b>로그인한 아무나</b> 남의 주문에 송장을 붙일 수 있었다 — 주문이 발송된 것처럼 바뀌고
 * 주소 변경 · 취소가 막히며 오지 않을 물건의 배송 알림이 나간다(DeliveryController javadoc). 그 검사를 지워도 깨지는 시험이 없었다
 * (보안 감사 남은 틈 B1). 여기서는 역할 헤더가 <b>없을 때</b> · 손님 역할일 때 거부하고, 서비스를 <b>부르지도 않는지</b> 본다 —
 * 상태 코드만 보면 서비스가 먼저 일을 하고 나서 403 을 내는 회귀를 놓친다.
 *
 * <p>[JA] 配送 API の認可 — 送り状登録 · 管理者一覧 · 配送の復旧は管理者だけ、客の経路は自分の配送だけ(他人のものは 404)。
 * 役割ヘッダーがないとき · 客の役割のときに拒否し、サービスを呼びもしないことを確かめる。
 */
@DisplayName("배송 API 인가 — 관리자 경로는 관리자만 · 남의 배송은 404")
class DeliveryControllerAuthorizationTest {

    private static final String TRACKING_BODY = "{\"carrierCode\":\"SIMULATED\",\"trackingNumber\":\"SIM-1\"}";

    private DeliveryService deliveryService;
    private DeliveryBackfillService backfill;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        deliveryService = mock(DeliveryService.class);
        backfill = mock(DeliveryBackfillService.class);
        when(deliveryService.activeCarriers()).thenReturn(List.of());
        mvc = MockMvcBuilders.standaloneSetup(new DeliveryController(deliveryService, backfill)).build();
    }

    private static MockHttpServletRequestBuilder role(MockHttpServletRequestBuilder req, String role) {
        req.header("User-Id", "10");
        return role == null ? req : req.header("User-Role", role);
    }

    // ── 송장 등록 ───────────────────────────────────────────────
    // [JA] ── 送り状登録 ──

    @ParameterizedTest(name = "역할 [{0}] → 403, 서비스 안 부름")
    @NullSource
    @ValueSource(strings = {"", "USER", "ROLE_USER", "ROLE_SUPPORT", "ADMINISTRATOR", "ROLE_ADMIN_X"})
    @DisplayName("송장 등록 — 관리자가 아니면(역할 헤더 없음 포함) 403 이고 서비스를 부르지 않는다")
    void trackingRejectsNonAdmin(String userRole) throws Exception {
        mvc.perform(role(post("/api/deliveries/order/1/tracking"), userRole)
                        .contentType(MediaType.APPLICATION_JSON).content(TRACKING_BODY))
                .andExpect(status().isForbidden());
        verify(deliveryService, never()).registerTracking(anyLong(), any());
    }

    @Test
    @DisplayName("송장 등록 — User-Id 가 없으면 401(역할 헤더가 ADMIN 이어도)")
    void trackingNeedsIdentity() throws Exception {
        mvc.perform(post("/api/deliveries/order/1/tracking").header("User-Role", "ROLE_ADMIN")
                        .contentType(MediaType.APPLICATION_JSON).content(TRACKING_BODY))
                .andExpect(status().isUnauthorized());
        verify(deliveryService, never()).registerTracking(anyLong(), any());
    }

    @ParameterizedTest(name = "역할 [{0}] → 서비스까지 간다")
    @ValueSource(strings = {"ADMIN", "ROLE_ADMIN", "role_admin", " ROLE_ADMIN "})
    @DisplayName("송장 등록 — 관리자(두 표기 · 대소문자 · 공백)는 서비스까지 간다")
    void trackingAcceptsAdmin(String userRole) throws Exception {
        when(deliveryService.registerTracking(eq(1L), any(RegisterTrackingRequest.class))).thenReturn(Optional.empty());
        mvc.perform(role(post("/api/deliveries/order/1/tracking"), userRole)
                        .contentType(MediaType.APPLICATION_JSON).content(TRACKING_BODY))
                .andExpect(status().isBadRequest());   // 빈 결과 = "주문 또는 택배사를 찾을 수 없습니다"
                // [JA] 空の結果 = 「注文または配送会社が見つかりません」
        verify(deliveryService).registerTracking(eq(1L), any(RegisterTrackingRequest.class));
    }

    // ── 관리자 목록 · 배송 복구 ──────────────────────────────────
    // [JA] ── 管理者一覧 · 配送の復旧 ──

    @ParameterizedTest(name = "역할 [{0}] → 403")
    @NullSource
    @ValueSource(strings = {"USER", "ROLE_USER"})
    @DisplayName("관리자 목록 — 여러 손님의 주소 · 연락처가 나오므로 관리자가 아니면 403, 조회하지 않는다")
    void adminListRejectsNonAdmin(String userRole) throws Exception {
        mvc.perform(role(get("/api/deliveries/admin"), userRole)).andExpect(status().isForbidden());
        verify(deliveryService, never()).findAwaitingTracking(anyInt());
        verify(deliveryService, never()).findRecent(anyInt());
    }

    @Test
    @DisplayName("관리자 목록 — 관리자는 200")
    void adminListAcceptsAdmin() throws Exception {
        when(deliveryService.findAwaitingTracking(anyInt())).thenReturn(List.of());
        mvc.perform(role(get("/api/deliveries/admin"), "ROLE_ADMIN")).andExpect(status().isOk());
        verify(deliveryService).findAwaitingTracking(anyInt());
    }

    @ParameterizedTest(name = "역할 [{0}] → 403")
    @NullSource
    @ValueSource(strings = {"USER", "ROLE_USER"})
    @DisplayName("배송 복구 — 관리자가 아니면 403, 배송을 만들지 않는다")
    void backfillRejectsNonAdmin(String userRole) throws Exception {
        mvc.perform(role(post("/api/deliveries/admin/order/1"), userRole)).andExpect(status().isForbidden());
        verify(backfill, never()).createFromOrder(anyLong());
    }

    // ── 손님 경로: 남의 배송은 404 ────────────────────────────────
    // [JA] ── 客の経路: 他人の配送は 404 ──

    @Test
    @DisplayName("배송 상세 — 서비스가 소유자로 거른 결과가 비면 404(403 이 아니다)")
    void otherCustomersDeliveryIs404() throws Exception {
        when(deliveryService.findByOrder(10L, 1L)).thenReturn(Optional.empty());
        mvc.perform(get("/api/deliveries/order/1").header("User-Id", "10")).andExpect(status().isNotFound());
        verify(deliveryService).findByOrder(10L, 1L);
    }

    @Test
    @DisplayName("배송지 변경 · 취소 — 남의 배송이면 404 이고 바꾸는 메서드를 부르지 않는다")
    void otherCustomersDeliveryIsNotChanged() throws Exception {
        when(deliveryService.findByOrder(10L, 1L)).thenReturn(Optional.empty());
        mvc.perform(patch("/api/deliveries/order/1/address").header("User-Id", "10")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"addressLine1\":\"어딘가 1\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/deliveries/order/1/cancel").header("User-Id", "10"))
                .andExpect(status().isNotFound());
        verify(deliveryService, never()).changeAddress(anyLong(), anyLong(), any());
        verify(deliveryService, never()).cancel(anyLong(), anyLong());
    }

    @Test
    @DisplayName("손님 경로 — User-Id 가 없으면 401 이고 조회하지 않는다")
    void customerPathsNeedIdentity() throws Exception {
        mvc.perform(get("/api/deliveries")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/deliveries/order/1")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/deliveries/order/1/cancel")).andExpect(status().isUnauthorized());
        verify(deliveryService, never()).findByCustomer(anyLong(), anyInt());
        verify(deliveryService, never()).findByOrder(anyLong(), anyLong());
    }

    @Test
    @DisplayName("🔴 배송지 변경 — 국가는 코드도 이름도 받는다(변환은 도메인이 한다) · 터무니없이 긴 값은 400")
    void addressChangeTakesCountryNames() throws Exception {
        // [JA] 配送先変更 — 国はコードでも名前でも受ける(変換はドメインが行う)。長すぎる値は 400。
        when(deliveryService.findByOrder(10L, 1L)).thenReturn(Optional.of(mock(com.project.delivery_service.domain.Delivery.class)));
        when(deliveryService.changeAddress(anyLong(), anyLong(), any())).thenReturn(Optional.empty());   // 409 = 검증을 지나 서비스까지 갔다 [JA] 409 = 検証を通ってサービスまで届いた
        for (String country : List.of("KR", "Korea, Republic of", "대한민국")) {
            mvc.perform(patch("/api/deliveries/order/1/address").header("User-Id", "10").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"addressLine1\":\"어딘가 1\",\"country\":\"" + country + "\"}"))
                    .andExpect(status().isConflict());
        }
        mvc.perform(patch("/api/deliveries/order/1/address").header("User-Id", "10").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"addressLine1\":\"어딘가 1\",\"country\":\"" + "x".repeat(256) + "\"}"))
                .andExpect(status().isBadRequest());
        verify(deliveryService, org.mockito.Mockito.times(3)).changeAddress(anyLong(), anyLong(), any());
    }
}
