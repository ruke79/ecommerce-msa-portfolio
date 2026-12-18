package com.project.coupon_service.client;


import feign.Response;
import feign.codec.ErrorDecoder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.project.common.exception.ErrorCode;




@Component
public class FeignErrorDecoder implements ErrorDecoder {
    Environment env;
    @Autowired
    public FeignErrorDecoder(Environment env) {
        this.env = env;
    }

    @Override
    public Exception decode(String methodKey, Response response) {
        if (response.status() == 404 && methodKey.contains("find")) {
            throw ErrorCode.throwUserNotFound();
        }
        // 그 밖의 상태(400 · find 가 아닌 호출의 404 — getCart · getProductsInfo · getEventCouponOffer)는 상태와 호출을 실은 예외를
        //    돌려준다(cart 와 같다, CP9). 늘 예외를 돌려준다(null 이면 Feign 이 던질 것이 없어 NPE 가 된다).
        //    본문은 싣지도 남기지도 않는다 — 상류의 내부 문구 · 개인정보가 섞일 수 있다.
        // [JA] それ以外の状態は状態と呼び出しを載せた例外を返す。常に例外を返す(null だと NPE になる)。
        return new com.project.common.exception.UpstreamCallException(methodKey, response.status());
    }
}

