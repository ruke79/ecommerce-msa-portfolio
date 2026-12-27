package com.project.common.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Jackson 3 로 옮기며 기대는 규칙을 고정한다(docs/104 §2-3-2) — 컴파일은 그대로인데 값 · 예외가 Jackson 2 와 달라지는 곳들.
 * Jackson 을 올려 이 규칙이 바뀌면 서비스 코드(결제 대행사 응답 · Kafka 문자열 본문 · 로그인 본문)가 조용히 달라지므로 여기서 먼저 운다.
 * [JA] Jackson 3 への移行で頼っている規則を固定する — コンパイルは通るのに値 · 例外が Jackson 2 と変わる所。Jackson を上げて規則が変われば、ここが先に失敗する。
 */
@DisplayName("Jackson 3 — 맨 매퍼와 트리 읽기의 규칙(Jackson 2 때와 같은 결과)")
class PlainJsonTest {

    static class Body {
        public int count;
        public String name;
    }

    private static final JsonNode DOC = PlainJson.MAPPER.readTree(
            "{\"s\":\"abc\",\"n\":12,\"d\":1.5,\"b\":true,\"nul\":null,\"o\":{\"x\":1},\"a\":[1,2],\"ns\":\"34\",\"e\":\"\"}");

    @Test
    @DisplayName("🔴 맨 매퍼는 모르는 필드를 거절한다 — Jackson 3 의 기본값(무시)이 아니다(로그인 본문 · 손으로 읽는 요청)")
    void rejectsUnknownProperties() {
        assertThatThrownBy(() -> PlainJson.MAPPER.readValue("{\"count\":1,\"extra\":2}", Body.class))
                .isInstanceOf(JacksonException.class);
    }

    @Test
    @DisplayName("🔴 맨 매퍼는 null 을 원시값 0 으로 읽는다 — Jackson 3 의 기본값(거절)이 아니다")
    void readsNullIntoPrimitiveAsZero() {
        assertThat(PlainJson.MAPPER.readValue("{\"count\":null}", Body.class).count).isZero();
    }

    @Test
    @DisplayName("파싱 오류는 RuntimeException 이다 — IOException 으로 잡던 곳은 JacksonException 을 함께 잡아야 한다")
    void parseErrorsAreUnchecked() {
        assertThatThrownBy(() -> PlainJson.MAPPER.readTree("{not json")).isInstanceOf(JacksonException.class)
                .isInstanceOf(RuntimeException.class);
        assertThat(PlainJson.MAPPER.readTree("").isMissingNode()).isTrue();
    }

    @Test
    @DisplayName("🔴 asString(\"\") — 문자열 · 숫자 · 불린은 글자로, 없음 · null · 객체 · 배열은 빈 글자(인자 없는 asString 은 객체 · 배열에서 던진다)")
    void textRule() {
        assertThat(DOC.path("s").asString("")).isEqualTo("abc");
        assertThat(DOC.path("n").asString("")).isEqualTo("12");
        assertThat(DOC.path("b").asString("")).isEqualTo("true");
        assertThat(DOC.path("missing").asString("")).isEmpty();
        assertThat(DOC.path("nul").asString("")).isEmpty();
        assertThat(DOC.path("o").asString("")).isEmpty();
        assertThat(DOC.path("a").asString("")).isEmpty();
        assertThat(DOC.path("missing").asString("-")).isEqualTo("-");
        assertThatThrownBy(() -> DOC.path("o").asString()).isInstanceOf(JacksonException.class);
    }

    @Test
    @DisplayName("🔴 asInt(0) · asLong(0L) · asBoolean(false) — 숫자 글자는 읽고, 숫자가 아닌 것은 기본값(인자 없는 꼴은 던진다)")
    void numberRule() {
        assertThat(DOC.path("n").asInt(0)).isEqualTo(12);
        assertThat(DOC.path("ns").asInt(0)).isEqualTo(34);
        assertThat(DOC.path("ns").asLong(0L)).isEqualTo(34L);
        assertThat(DOC.path("d").asInt(0)).isEqualTo(1);
        assertThat(DOC.path("s").asInt(0)).isZero();
        assertThat(DOC.path("e").asLong(0L)).isZero();
        assertThat(DOC.path("missing").asLong(0L)).isZero();
        assertThat(DOC.path("nul").asInt(0)).isZero();
        assertThat(DOC.path("o").asLong(0L)).isZero();
        assertThat(DOC.path("b").asBoolean(false)).isTrue();
        assertThat(DOC.path("s").asBoolean(false)).isFalse();
        assertThat(DOC.path("missing").asBoolean(false)).isFalse();
        assertThatThrownBy(() -> DOC.path("s").asInt()).isInstanceOf(JacksonException.class);
        assertThatThrownBy(() -> DOC.path("e").asLong()).isInstanceOf(JacksonException.class);
        assertThatThrownBy(() -> DOC.path("s").asBoolean()).isInstanceOf(JacksonException.class);
    }

    @Test
    @DisplayName("stringValue(null) — 문자열이 아니면 null(인자 없는 꼴은 던진다)")
    void stringValueRule() {
        assertThat(DOC.path("s").stringValue(null)).isEqualTo("abc");
        assertThat(DOC.path("n").stringValue(null)).isNull();
        assertThat(DOC.path("missing").stringValue(null)).isNull();
        assertThatThrownBy(() -> DOC.path("n").stringValue()).isInstanceOf(JacksonException.class);
    }
}
