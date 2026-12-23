package com.project.common.grpc;

import com.project.common.feign.UpstreamCircuitBreakers;

import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * gRPC 호출 실패를 "상대가 아픈 것" 과 "상대가 건강하게 거절한 것" 으로 가른다 — 서킷 브레이커가 셀 실패의 판정
 * (docs/66 §11-7 ①).
 *
 * <p><b>왜 {@code UpstreamCircuitBreakers} 안이 아닌가</b> — 그 클래스는 Feign 을 쓰는 모듈이면 모두 읽는다(cart · order ·
 * catalog). 거기에 {@code io.grpc} 타입을 적으면 gRPC 가 런타임 클래스패스에 없는 모듈에서 판정 메서드를 처음 부를 때
 * {@code NoClassDefFoundError} 가 난다 — 브레이커가 실패를 세려는 순간에. 그래서 gRPC 를 쓰는 모듈만 읽는
 * {@code com.project.common.grpc} 패키지에 두고, 부르는 쪽이 둘을 {@code or} 로 묶는다.
 *
 * <p><b>무엇을 실패로 세나</b> — HTTP 쪽 규칙(5xx · 429 · 연결 실패 · 시간 초과만 센다)을 상태 코드로 옮긴 것이다:
 *
 * <table>
 *   <tr><th>센다</th><td>UNAVAILABLE(연결 실패 · 파드 없음) · DEADLINE_EXCEEDED(느림) · RESOURCE_EXHAUSTED(429) ·
 *       INTERNAL(서버 예외 = 500) · UNKNOWN(서버가 죽었다) · DATA_LOSS</td></tr>
 *   <tr><th>세지 않는다</th><td>INVALID_ARGUMENT · NOT_FOUND · PERMISSION_DENIED · UNAUTHENTICATED · FAILED_PRECONDITION ·
 *       ABORTED · OUT_OF_RANGE · ALREADY_EXISTS · UNIMPLEMENTED(옛 파드 — HTTP 의 404 자리) · CANCELLED(부르는 쪽이 끊었다)</td></tr>
 * </table>
 *
 * <p>⚠️ 인증서 · 경로 규칙이 틀려 UNAUTHENTICATED · PERMISSION_DENIED 가 쏟아질 때는 브레이커가 열려도 나아지지 않는다
 * (모든 호출이 똑같이 거절된다 — 기다림이 없으니 빠른 실패도 소용없다). 그래서 그 둘은 세지 않는다 — HTTP 의 4xx 와 같다.
 */
// [JA] gRPC 呼び出しの失敗を「相手の不調」と「相手の正常な拒否」に分ける — サーキットブレーカーが数える失敗の判定。
//      UpstreamCircuitBreakers に書かないのは、gRPC を使わないモジュール(cart など)がそのクラスを読むため — io.grpc 型を
//      書くと、ブレーカーが失敗を数えようとした瞬間に NoClassDefFoundError になる。数えるのは UNAVAILABLE ·
//      DEADLINE_EXCEEDED · RESOURCE_EXHAUSTED · INTERNAL · UNKNOWN · DATA_LOSS だけ(HTTP の 5xx · 429 · 接続失敗に対応)。
public final class GrpcUpstreamFailures {

    private GrpcUpstreamFailures() {
    }

    /** 상대가 아픈 실패인가 — 원인 사슬을 따라간다(첫 gRPC 상태에서 판정한다). [JA] 相手の不調か — 原因の連鎖をたどる。 */
    public static boolean isUpstreamFailure(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            Status status = statusOf(c);
            if (status != null) {
                return isUpstreamFailure(status.getCode());
            }
        }
        return false;
    }

    /** 상태 코드 하나의 판정 — 위 표 그대로. [JA] ステータスコード一つの判定。 */
    public static boolean isUpstreamFailure(Status.Code code) {
        return switch (code) {
            case UNAVAILABLE, DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED, INTERNAL, UNKNOWN, DATA_LOSS -> true;
            default -> false;
        };
    }

    /**
     * gRPC 전송 포트를 서킷 브레이커로 감싼다 — 판정은 Feign 규칙(5xx · 429 · 연결 실패)에 위 표를 더한 것이고, 예외는
     * 그대로 다시 던진다(부르는 쪽의 실패 처리가 그대로다 — {@code UpstreamCircuitBreakers.wrap}).
     *
     * <p>이름은 Feign 브레이커와 <b>다르게</b> 둔다({@code order-coupon} ↔ {@code order-coupon-grpc}) — 같은 이름이면
     * 상태 지표({@code upstream.circuit.state})의 같은 태그에 둘이 등록돼 먼저 만든 쪽(HTTP)만 보인다. 경보
     * {@code UpstreamCircuitOpen} 은 이름을 가리지 않으므로 새 이름도 그대로 운다.
     *
     * <p>{@link NotUpstreamCall} 을 붙인 메서드는 브레이커를 지나가지 않는다 — 열린 동안에도 그냥 답한다.
     *
     * @param name 브레이커 이름 — 지표 · 로그 · 경보에 그대로 나온다
     */
    // [JA] gRPC 伝送のポートをサーキットブレーカーで包む — 判定は Feign の規則 + 上の表、例外はそのまま投げ直す。
    //      名前は Feign のブレーカーと別にする(同名だと状態指標の同じタグに二つ登録され、先に作った HTTP 側しか見えない)。
    public static <T> T withBreaker(Class<T> type, T port, String name, MeterRegistry meters) {
        return UpstreamCircuitBreakers.wrap(type, port,
                UpstreamCircuitBreakers.breaker(name,
                        UpstreamCircuitBreakers.defaultConfig(GrpcUpstreamFailures::isUpstreamFailure), meters),
                method -> !method.isAnnotationPresent(NotUpstreamCall.class));
    }

    private static Status statusOf(Throwable t) {
        if (t instanceof StatusRuntimeException e) {
            return e.getStatus();
        }
        if (t instanceof StatusException e) {
            return e.getStatus();
        }
        return null;
    }
}
