package com.project.cart_service.config;

import com.project.common.synthetic.SyntheticJourney;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import feign.RequestInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Configuration
public class FeignConfig {

    @Bean
    public RequestInterceptor requestInterceptor() {
        return requestTemplate -> {
            ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();

            // HTTP 요청 컨텍스트가 존재하는 경우에만 헤더를 복사합니다.
            // [JA] HTTP リクエストコンテキストが存在する場合にのみヘッダをコピーする。
            if (attributes != null) {
                HttpServletRequest request = attributes.getRequest();
                // 합성 고객 여정(docs/133 §5-4) — 게이트웨이가 검증된 토큰에만 실은 표지를 다음 서비스로 그대로 넘긴다.
                // catalog 가 이것으로 '합성 손님에게는 합성 상품만' 을 가른다. 값이 없으면 싣지 않는다(진짜 손님).
                // [JA] 合成顧客の旅 — ゲートウェイが検証済みトークンにだけ載せた印を次のサービスへそのまま渡す。
                if (SyntheticJourney.isSyntheticCaller(request.getHeader(SyntheticJourney.USER_HEADER))) {
                    requestTemplate.header(SyntheticJourney.USER_HEADER, "true");
                }
                String accessToken = request.getHeader("Authorization");

                if (accessToken != null && !accessToken.isEmpty()) {
                    requestTemplate.header("Authorization", accessToken);
                    log.debug("Feign token: Authorization header copied successfully.");
                } else {
                    // 토큰이 존재하지 않을 경우 경고 로그만 남깁니다.
                    // [JA] トークンが存在しない場合は警告ログだけを残す。
                    log.warn("Feign token: Authorization header is missing in the incoming request.");
                }
            } else {
                  // 비동기 환경(예: Kafka 리스너)에서는 요청 컨텍스트가 없으므로
                // 헤더 복사를 건너뛰고, Feign Client 메서드가 토큰을 직접 인자로 받도록 합니다.
                  // [JA] 非同期環境(例: Kafka リスナー)ではリクエストコンテキストがないので
                  //      ヘッダのコピーを飛ばし、Feign Client のメソッドがトークンを直接引数で受け取るようにする。
                log.debug("Feign token: No request context available. Skipping Authorization header.");
            }
        };
    }
}

