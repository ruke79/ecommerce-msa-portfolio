package com.project.saga_projection.query;

import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.project.common.avro.OrderSagaState;
import com.project.common.avro.SagaPhase;

// value(문자열)은 숫자도 문자열로 바꿔 비교해 통과한다 — 타입까지 보려면 value(is(…))
// [JA] value(文字列) は数値も文字列に変換して比べ通ってしまう — 型まで見るには value(is(…))
/** 사가 응답의 id 는 문자열이다 — TSID 는 JS 숫자에 담기지 않는다(2^53). [JA] サーガ応答の id は文字列 — TSID は JS の数値に収まらない。 */
@DisplayName("사가 조회 — id 는 문자열")
class SagaIdsAsStringTest {

    private static final long ORDER = 718203948576120871L;
    private static final long CUSTOMER = 718203948576120873L;
    private static final long PAYMENT = 718203948576120877L;

    private final SagaQueryService service = mock(SagaQueryService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SagaQueryController(service))
            // 서비스와 같은 변환기 — Jackson 3 + Jackson3Defaults(standaloneSetup 의 기본 매퍼는 설정이 다르다) ／ [JA] サービスと同じ変換器 — Jackson 3 + Jackson3Defaults
            .setMessageConverters(new org.springframework.http.converter.json.JacksonJsonHttpMessageConverter(
                    com.project.common.json.JacksonParity.serviceMapper())).build();

    @Test
    @DisplayName("🔴 orderId · customerId · paymentId 가 끝자리까지 그대로")
    void idsAreStrings() throws Exception {
        OrderSagaState s = OrderSagaState.newBuilder().setOrderId(ORDER).setPhase(SagaPhase.COMPLETED)
                .setCustomerId(CUSTOMER).setPaymentId(PAYMENT).setUpdatedAt(Instant.parse("2026-12-20T00:00:00Z")).build();
        when(service.find(ORDER, CUSTOMER)).thenReturn(
                new SagaQueryService.Result(SagaQueryService.Answer.FOUND, OrderSagaView.of(s, null, false)));

        mvc.perform(get("/api/saga/" + ORDER).header("User-Id", CUSTOMER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(is(String.valueOf(ORDER))))
                .andExpect(jsonPath("$.customerId").value(is(String.valueOf(CUSTOMER))))
                .andExpect(jsonPath("$.paymentId").value(is(String.valueOf(PAYMENT))));
    }

    @ParameterizedTest
    @EnumSource(value = SagaQueryService.Answer.class, names = "FOUND", mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("오류 본문의 orderId 도 문자열")
    void errorBodiesToo(SagaQueryService.Answer answer) throws Exception {
        when(service.find(ORDER, CUSTOMER)).thenReturn(new SagaQueryService.Result(answer, null));

        mvc.perform(get("/api/saga/" + ORDER).header("User-Id", CUSTOMER))
                .andExpect(jsonPath("$.orderId").value(is(String.valueOf(ORDER))));
    }
}
