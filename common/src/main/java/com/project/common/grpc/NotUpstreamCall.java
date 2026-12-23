package com.project.common.grpc;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 이 메서드는 상대를 부르지 않는다 — 서킷 브레이커를 지나가지 않게 한다
 * ({@link GrpcUpstreamFailures#withBreaker}).
 *
 * <p><b>왜 필요한가</b> — 브레이커 프록시는 인터페이스의 <b>모든</b> 메서드를 감싼다. 전송 이름 같은 메타데이터 메서드까지
 * 감싸면, 열린 동안 그것을 부르는 곳이 {@code CallNotPermittedException} 을 받는다. 실제로 {@code OrderStockHold} 는
 * <b>실패를 기록하는 catch 안에서</b> {@code transport()} 를 부른다 — 거기서 터지면 진짜 실패가 가려지고 "예약 없이 진행"
 * 으로 가던 길이 끊긴다. 그래서 상대에 닿지 않는 메서드에는 이것을 붙인다.
 *
 * <p>메서드 이름 문자열로 거르지 않는 이유: 이름을 바꾸면 조용히 다시 감싸진다. 애너테이션이면 메서드를 따라간다.
 */
// [JA] このメソッドは相手を呼ばない — サーキットブレーカーを通さない。ブレーカーのプロキシはインターフェースの
//      すべてのメソッドを包むため、伝送名のようなメタデータまで包むと、開いている間にそれを呼ぶ側が
//      CallNotPermittedException を受け取る(OrderStockHold は失敗を記録する catch の中で transport() を呼ぶ)。
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface NotUpstreamCall {
}
