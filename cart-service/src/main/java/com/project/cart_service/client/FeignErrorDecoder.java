package com.project.cart_service.client;

import feign.Response;
import feign.Util;
import feign.codec.ErrorDecoder;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.project.common.exception.ErrorCode;

@Slf4j
@Component
public class FeignErrorDecoder implements ErrorDecoder {
    Environment env;

    @Autowired
    public FeignErrorDecoder(Environment env) {
        this.env = env;
    }

    @Override
    public Exception decode(String methodKey, Response response) {

        try {
            log.error("methodkey : {} status : {} body : {}", methodKey, response.status(),
                    response.body() == null ? "" : Util.toString(response.body().asReader(Util.UTF_8)));
        } catch (IOException e) {
            // 표준 오류로 찍지 않는다 — 로그 형식 · 마스킹 · 추적 id 를 거치지 않는다(보안 감사 D11).
            // [JA] 標準エラーに出さない — ログの形式 · マスキング · トレース id を通らない。
            log.error("상류 응답 본문을 읽지 못했다: methodkey={} status={}", methodKey, response.status(), e);
        }

        if (response.status() == 404 && methodKey.contains("find")) {
            throw ErrorCode.throwUserNotFound();
        }
        // 그 밖의 상태는 모두 UpstreamCallException(메서드 · 상태만) — 상류의 본문은 손님 응답에 싣지 않고 위 로그에만 남긴다.
        // 늘 예외를 돌려준다(null 이면 Feign 이 던질 것이 없어 NPE 가 된다).
        // [JA] それ以外の状態はすべて UpstreamCallException(メソッド · 状態のみ)— 上流の本文は客の応答に載せず上のログだけに残す。常に例外を返す。
        return new com.project.common.exception.UpstreamCallException(methodKey, response.status());
    }
}
