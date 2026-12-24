package com.project.order_service.config;

import com.project.common.synthetic.SyntheticJourney;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.function.ServerRequest;

import feign.RequestInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Configuration
public class FeignConfig {

    @Bean
    public RequestInterceptor requestInterceptor() {

        return requestTemplate -> {
            ServletRequestAttributes attributes = (ServletRequestAttributes)RequestContextHolder.getRequestAttributes();
            if(attributes != null) {

                HttpServletRequest request = attributes.getRequest();

                // 합성 고객 여정(docs/133 §5-4) — 게이트웨이가 검증된 토큰에만 실은 표지를 다음 서비스로 그대로 넘긴다.
                // catalog 가 이것으로 '합성 손님에게는 합성 상품만' 을 가른다. 값이 없으면 싣지 않는다(진짜 손님).
                // [JA] 合成顧客の旅 — ゲートウェイが検証済みトークンにだけ載せた印を次のサービスへそのまま渡す。
                if (SyntheticJourney.isSyntheticCaller(request.getHeader(SyntheticJourney.USER_HEADER))) {
                    requestTemplate.header(SyntheticJourney.USER_HEADER, "true");
                }
                String accessToken = request.getHeader("Authorization");                
                if (accessToken != null) {
                    requestTemplate.header("Authorization", accessToken);
                }               
            }
            else {
                log.info("Feign token: null");          
            }
        };
    }

}
