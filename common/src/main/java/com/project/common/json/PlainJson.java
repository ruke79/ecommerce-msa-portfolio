package com.project.common.json;

import tools.jackson.databind.json.JsonMapper;

/**
 * 설정 없는 JSON 매퍼 하나 — Jackson 2 의 {@code new ObjectMapper()} 와 같은 규칙(Jackson 3 전환 2단계, docs/104 §2-3-2).
 *
 * <p>Jackson 3 의 맨 매퍼는 기본값이 반대인 곳이 있다: 모르는 필드를 <b>무시</b>하고(Jackson 2 는 거절), null 을 원시값에 넣으면
 * <b>거절</b>한다(Jackson 2 는 0). 로그인 본문 · 결제 대행사 응답처럼 손으로 만든 매퍼로 읽던 곳이 조용히 달라지지 않도록
 * 'Jackson 2 때의 기본값' 으로 만든다. 스프링이 주는 매퍼(HTTP 응답 · 아웃박스 본문)와는 다르다 — 그쪽은 {@code JsonMapper} 빈을 주입받는다.
 * 매퍼는 바뀌지 않으므로(Jackson 3) 하나를 함께 쓴다.
 *
 * <p>[JA] 設定なしの JSON マッパー一つ — Jackson 2 の {@code new ObjectMapper()} と同じ規則。Jackson 3 の素のマッパーは既定値が逆の所がある:
 * 未知のフィールドを無視し(Jackson 2 は拒否)、null をプリミティブに入れると拒否する(Jackson 2 は 0)。手で作ったマッパーで読んでいた所が
 * 黙って変わらないよう「Jackson 2 の既定値」で作る。Spring が渡すマッパーとは別 — そちらは JsonMapper の Bean を注入する。
 */
public final class PlainJson {

    public static final JsonMapper MAPPER = JsonMapper.builderWithJackson2Defaults().build();

    private PlainJson() {
    }
}
