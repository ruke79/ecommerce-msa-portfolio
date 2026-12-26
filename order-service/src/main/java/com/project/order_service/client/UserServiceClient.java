package com.project.order_service.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import com.project.order_service.config.FeignConfig;


/**
 * 마이크로서비스 간의 호출을 위한 feignclient
 *
 * <h3>🔒 토큰을 URL 에 싣지 않는다</h3>
 *
 * <p>{@code @RequestParam("Authorization")} 으로 받으면 액세스 토큰이 <b>쿼리 문자열</b>에 실리고, URL 은 어디에나
 * 남는다 — 액세스 로그, 프록시, Feign 예외 메시지, Referer.
 *
 * <p>{@link FeignConfig} 의 인터셉터가 들어온 요청의 {@code Authorization} <b>헤더</b>를 이어 붙이므로 인증은 그것으로
 * 된다. 여기서 {@code @RequestHeader("Authorization")} 으로 다시 선언하면 인터셉터와 겹쳐 같은 헤더가 두 번 간다.
 * [JA] マイクロサービス間呼び出し用の feignclient。トークンを URL に載せない — {@code @RequestParam("Authorization")} で受けるとアクセストークンがクエリ文字列に載り、URL はアクセスログ・プロキシ・Feign 例外・Referer に残る。
 * [JA] {@link FeignConfig} のインターセプタが {@code Authorization} ヘッダを付けるので認証はそれで足りる。{@code @RequestHeader("Authorization")} で再宣言すると同じヘッダが二回行く。
 */
@Component
@FeignClient(name="user-service", url="${feign.user-url}", configuration = FeignConfig.class, primary = false, qualifiers = "rawUserServiceClient")
public interface UserServiceClient {

   /**
    * id 여럿 → 이메일({@code {"<id>": "<email>"}}). 관리자 주문 목록의 표시용이다 — 주문에 고객 사본을 두지 않는다
    * (docs/48 §6-①). user-service 쪽은 내부 전용(신원 헤더가 있으면 관리자만).
    *
    * <p>[JA] id 複数 → メール({@code {"<id>": "<email>"}})。管理者の注文一覧の表示用だ — 顧客のコピーをなくすときに移してきた
    * (docs/48 §6-①)。user-service 側は内部専用(身元ヘッダーがあれば管理者だけ)。
    */
   @GetMapping("api/auth/user/emails")
   java.util.Map<String, String> findEmailsByIds(@RequestParam("ids") java.util.List<Long> ids);
}
