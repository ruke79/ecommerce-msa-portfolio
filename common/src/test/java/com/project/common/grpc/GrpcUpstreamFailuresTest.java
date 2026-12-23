package com.project.common.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * gRPC 실패 판정과 브레이커 감싸기(docs/66 §11-7 ①).
 *
 * <p>확인하는 것: ① 상태 코드마다의 판정(상대가 아픈 것만 센다) ② 원인 사슬 ③ 감싼 포트가 되풀이되는 UNAVAILABLE 에
 * 열리고 기다림 없이 거절한다 ④ 건강한 거절(INVALID_ARGUMENT)에는 열리지 않는다 ⑤ Feign 판정도 그대로 산다.
 */
// [JA] gRPC の失敗判定とブレーカーの包み込み。
public class GrpcUpstreamFailuresTest {

    /**
     * 감싸는 인터페이스는 <b>public</b> 이어야 한다 — 프록시가 {@code com.project.common.feign} 에서 리플렉션으로 부르므로
     * package-private 이면 {@code IllegalAccessException} 이 {@code UndeclaredThrowableException} 으로 나온다.
     * 실제 포트({@code CouponQuotePort} · {@code StockReservationPort})는 public 이다.
     */
    // [JA] 包むインターフェースは public でなければならない — プロキシが別パッケージからリフレクションで呼ぶため。
    public interface Port {
        String call();

        /** 상대에 닿지 않는 메타데이터 — 열린 동안에도 답해야 한다. [JA] 相手に届かないメタデータ。 */
        @NotUpstreamCall
        default String transport() {
            return "grpc";
        }
    }

    @Test
    @DisplayName("상대가 아픈 코드만 센다 — 연결 · 느림 · 429 · 서버 예외, 건강한 거절(4xx 자리)은 세지 않는다")
    void codes() {
        for (Status.Code counted : new Status.Code[] { Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED,
                Status.Code.RESOURCE_EXHAUSTED, Status.Code.INTERNAL, Status.Code.UNKNOWN, Status.Code.DATA_LOSS }) {
            assertThat(GrpcUpstreamFailures.isUpstreamFailure(counted)).as("세야 한다: " + counted).isTrue();
        }
        for (Status.Code ignored : new Status.Code[] { Status.Code.INVALID_ARGUMENT, Status.Code.NOT_FOUND,
                Status.Code.PERMISSION_DENIED, Status.Code.UNAUTHENTICATED, Status.Code.FAILED_PRECONDITION,
                Status.Code.ABORTED, Status.Code.OUT_OF_RANGE, Status.Code.ALREADY_EXISTS, Status.Code.UNIMPLEMENTED,
                Status.Code.CANCELLED, Status.Code.OK }) {
            assertThat(GrpcUpstreamFailures.isUpstreamFailure(ignored)).as("세면 안 된다: " + ignored).isFalse();
        }
    }

    @Test
    @DisplayName("원인 사슬을 따라간다 — 감싼 예외 · StatusException, gRPC 가 아닌 예외는 세지 않는다")
    void causeChain() {
        assertThat(GrpcUpstreamFailures.isUpstreamFailure(
                new StatusRuntimeException(Status.UNAVAILABLE))).isTrue();
        assertThat(GrpcUpstreamFailures.isUpstreamFailure(
                new RuntimeException("감쌌다", new StatusRuntimeException(Status.DEADLINE_EXCEEDED)))).isTrue();
        assertThat(GrpcUpstreamFailures.isUpstreamFailure(
                new RuntimeException("감쌌다", new StatusException(Status.INTERNAL)))).isTrue();
        assertThat(GrpcUpstreamFailures.isUpstreamFailure(
                new RuntimeException("감쌌다", new StatusRuntimeException(Status.INVALID_ARGUMENT)))).isFalse();
        // gRPC 상태가 없는 예외는 이 판정의 몫이 아니다(Feign 판정이 본다).
        // [JA] gRPC のステータスがない例外はこの判定の対象外(Feign の判定が見る)。
        assertThat(GrpcUpstreamFailures.isUpstreamFailure(new IOException("소켓"))).isFalse();
        assertThat(GrpcUpstreamFailures.isUpstreamFailure((Throwable) null)).isFalse();
    }

    @Test
    @DisplayName("되풀이되는 UNAVAILABLE 에 브레이커가 열린다 — 열린 뒤에는 상대를 부르지도 않는다")
    void opensOnUnavailable() {
        int[] calls = { 0 };
        Port port = GrpcUpstreamFailures.withBreaker(Port.class, () -> {
            calls[0]++;
            throw new StatusRuntimeException(Status.UNAVAILABLE);
        }, "test-unavailable", new SimpleMeterRegistry());

        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(port::call).isInstanceOf(StatusRuntimeException.class);
        }
        assertThat(calls[0]).isEqualTo(10);

        // 열렸다 — 11번째는 상대에 닿지 않고 바로 거절된다(기한 3초를 기다리지 않는다).
        // [JA] 開いた — 11 回目は相手に届かず即拒否(期限 3 秒を待たない)。
        assertThatThrownBy(port::call).isInstanceOf(CallNotPermittedException.class);
        assertThat(calls[0]).as("열린 뒤에도 상대를 불렀다").isEqualTo(10);
    }

    @Test
    @DisplayName("열린 동안에도 @NotUpstreamCall 메서드는 답한다 — 실패를 적는 catch 안에서 transport() 를 부른다")
    void metadataPassesThrough() {
        Port port = GrpcUpstreamFailures.withBreaker(Port.class, () -> {
            throw new StatusRuntimeException(Status.UNAVAILABLE);
        }, "test-metadata", new SimpleMeterRegistry());

        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(port::call).isInstanceOf(StatusRuntimeException.class);
        }
        assertThatThrownBy(port::call).isInstanceOf(CallNotPermittedException.class);

        // OrderStockHold 는 실패를 기록하는 catch 안에서 이것을 부른다 — 여기서 터지면 진짜 실패가 가려진다.
        // [JA] OrderStockHold は失敗を記録する catch の中でこれを呼ぶ — ここで落ちると本当の失敗が隠れる。
        assertThat(port.transport()).isEqualTo("grpc");
    }

    @Test
    @DisplayName("건강한 거절(INVALID_ARGUMENT)은 아무리 되풀이돼도 열지 않는다")
    void staysClosedOnRejection() {
        int[] calls = { 0 };
        Port port = GrpcUpstreamFailures.withBreaker(Port.class, () -> {
            calls[0]++;
            throw new StatusRuntimeException(Status.INVALID_ARGUMENT);
        }, "test-invalid", new SimpleMeterRegistry());

        for (int i = 0; i < 30; i++) {
            assertThatThrownBy(port::call).isInstanceOf(StatusRuntimeException.class);
        }
        assertThat(calls[0]).as("보낸 값이 틀렸을 뿐인데 브레이커가 열렸다").isEqualTo(30);
    }

    @Test
    @DisplayName("Feign 판정도 그대로 산다 — 같은 브레이커가 5xx 도 센다")
    void keepsFeignRule() {
        Port port = GrpcUpstreamFailures.withBreaker(Port.class, () -> {
            throw new com.project.common.exception.UpstreamCallException("coupon#quote", 503);
        }, "test-feign-rule", new SimpleMeterRegistry());

        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(port::call).isInstanceOf(com.project.common.exception.UpstreamCallException.class);
        }
        assertThatThrownBy(port::call).isInstanceOf(CallNotPermittedException.class);
    }

    @Test
    @DisplayName("상태 지표가 이름 태그로 올라간다 — 경보 UpstreamCircuitOpen 이 읽는다")
    void stateMetric() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        Port port = GrpcUpstreamFailures.withBreaker(Port.class, () -> {
            throw new StatusRuntimeException(Status.UNAVAILABLE);
        }, "test-metric", meters);

        assertThat(meters.find(com.project.common.feign.UpstreamCircuitBreakers.STATE_METRIC)
                .tag("name", "test-metric").gauge()).isNotNull();
        assertThat(meters.find(com.project.common.feign.UpstreamCircuitBreakers.STATE_METRIC)
                .tag("name", "test-metric").gauge().value()).isEqualTo(0.0);   // 닫힘
        // [JA] 0.0 は閉じている

        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(port::call).isInstanceOf(StatusRuntimeException.class);
        }
        assertThat(meters.find(com.project.common.feign.UpstreamCircuitBreakers.STATE_METRIC)
                .tag("name", "test-metric").gauge().value()).isEqualTo(1.0);   // 열림
        // [JA] 1.0 は開いている
    }
}
