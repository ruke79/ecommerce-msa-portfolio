package com.project.common.config;

import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.client.RestClient;

/**
 * 손으로 만든 {@link RestClient} 의 JSON 변환기를 Jackson 2 로 — Boot 4 판 올림 1단계(docs/104 §3).
 *
 * <p>🐛 Spring Framework 7 의 {@code RestClient.builder()} 는 Jackson 3 이 클래스패스에 있으면 Jackson 3 변환기를 고른다.
 * 결제 대행사 · 환율 클라이언트는 응답을 Jackson 2 {@code JsonNode} 로 읽으므로 그대로면 모든 응답이
 * "Type definition error: JsonNode" 로 실패한다(컴파일은 된다 — PortOneV2PaymentGatewayTest 가 잡았다).
 * 변환기 목록에서 Jackson 3 JSON 변환기를 빼고 Jackson 2 를 넣는다 — Framework 6 의 {@code RestClient.builder()} 와 같은 기본값
 * (모르는 필드는 무시). Jackson 3 로 옮기면 지운다.
 *
 * <p>[JA] 手で作った RestClient の JSON 変換器を Jackson 2 に。Framework 7 の RestClient.builder() は Jackson 3 があればそれを選び、
 * Jackson 2 の JsonNode で読む決済代行 · 為替のクライアントはすべての応答で失敗する(コンパイルは通る)。Jackson 3 に移ったら消す。
 */
public final class Jackson2Http {

    private static final String JACKSON3_JSON = "org.springframework.http.converter.json.JacksonJsonHttpMessageConverter";

    private Jackson2Http() {
    }

    public static RestClient json(RestClient client) {
        return client.mutate().messageConverters(list -> {
            list.removeIf(c -> c.getClass().getName().equals(JACKSON3_JSON) || c instanceof MappingJackson2HttpMessageConverter);
            list.add(new MappingJackson2HttpMessageConverter());
        }).build();
    }
}
