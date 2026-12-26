package com.project.order_service.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

import com.project.order_service.config.FeignConfig;


@FeignClient(name = "cart-service", url = "${feign.cart-url}", configuration = FeignConfig.class, primary = false, qualifiers = "rawCartServiceClient")
public interface CartServiceClient {

    @GetMapping("api/cart/{cartProductId}")
    String getProductId(@PathVariable("cartProductId") String cartProdcutId);

    /**
     * 주문에 쓸 장바구니를 읽는다.
     *
     * <p>cart-service 는 쿼리 파라미터가 아니라 <b>신원 헤더</b>를 읽는다 — 서비스 간 직접 호출은 게이트웨이를 지나지 않아
     * 헤더가 붙지 않으므로, 여기서 {@code User-Id} 를 직접 싣는다(없으면 401, docs/47 §5-2).
     *
     * <h3>🔒 토큰은 쿼리 파라미터로 보내지 않는다</h3>
     *
     * <p>URL 은 어디에나 남는다 — 액세스 로그, 프록시, 예외 메시지, Referer. {@link FeignConfig} 의 인터셉터가 들어온 요청의
     * {@code Authorization} <b>헤더</b>를 그대로 이어 붙이므로 파라미터가 필요 없다 — 여기서 헤더로 다시 선언하면
     * 인터셉터와 겹쳐 같은 헤더가 두 번 간다.
     * [JA] 注文に使うカートを読む。cart-service はクエリパラメータではなく<b>身元ヘッダ</b>を読む — サービス間直接呼び出しはゲートウェイを通らずヘッダが付かないので、ここで {@code User-Id} を載せる(なければ 401, docs/47 §5-2)。
     * [JA] トークンはクエリパラメータで送らない — URL はどこにでも残る。{@link FeignConfig} のインターセプタが {@code Authorization} ヘッダをそのまま付けるので、ここでヘッダを再宣言すると同じヘッダが二回行く。
     */
    // 신원은 사용자 id 다 — cart 는 장바구니를 id 로 저장하고 캐시 키도 id 다(docs/48 §6-⑥).
    // [JA] 身元はユーザー id — cart はカートを id で保存し、キャッシュキーも id(docs/48 §6-⑥)。
    @GetMapping("api/cart/checkout")
    ResponseEntity<?> getCart(@RequestHeader("User-Id") Long userId);
}
