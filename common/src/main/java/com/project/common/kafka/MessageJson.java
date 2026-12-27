package com.project.common.kafka;

import org.springframework.kafka.support.serializer.JacksonJsonDeserializer;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kafka 메시지 JSON 의 한 곳 — DLT 로 보내는 JSON 과, Avro 가 아닌 레코드(CDC · 옛 프로듀서 · 손 발행)를 읽는 규칙(docs/104 §2-3-4).
 *
 * <p>⚠️ <b>Jackson 2 때의 기본값으로 시작한다.</b> 토픽과 DLT(14일 보관)에는 옛 파드가 쓴 JSON 이 남아 있고, 배포 · 되돌림 중에는 옛 파드가
 * 새 파드의 것을 읽는다. spring-kafka 의 Jackson 3 직렬화기를 매퍼 없이 만들면 Jackson 3 기본값이라 ① 원시값 자리의 {@code null} 과
 * 값 뒤에 글자가 더 붙은 레코드를 거절하고(예전에는 읽었다 → DLT 로 간다) ② 날짜를 배열이 아니라 글자로, 프로퍼티를 다른 순서로 쓴다.
 * 그래서 {@code new JacksonJsonSerializer<>()} · {@code new JacksonJsonDeserializer<>(…)} 를 직접 만들지 않고 여기를 거친다(가드
 * {@code JacksonParityTest}).
 *
 * <p>[JA] Kafka メッセージ JSON の一か所 — DLT へ送る JSON と、Avro でないレコード(CDC · 旧プロデューサー · 手動発行)を読む規則。
 * ⚠️ <b>Jackson 2 の頃の既定値から始める。</b>トピックと DLT(14 日保管)には古い Pod が書いた JSON が残る。マッパーなしで作ると Jackson 3 の
 * 既定値になり、① プリミティブの位置の null と値の後ろに文字が続くレコードを拒否し(以前は読めた)② 日付を配列でなく文字列で書く。
 */
public final class MessageJson {

    /** 메시지 JSON 매퍼 — spring-kafka 의 Jackson 2 매퍼({@code enhancedObjectMapper})와 같은 설정. [JA] メッセージ JSON のマッパー。 */
    static final JsonMapper MAPPER = JsonMapper.builderWithJackson2Defaults()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(MapperFeature.DEFAULT_VIEW_INCLUSION)
            .build();

    private MessageJson() {
    }

    /**
     * 메시지 DTO 역직렬화기 — 헤더({@code __TypeId__})가 있으면 그 타입, 없으면 {@code type}. 믿는 패키지는 메시지 DTO 뿐(B-115).
     * [JA] メッセージ DTO のデシリアライザ — ヘッダーがあればその型、無ければ {@code type}。信頼するのはメッセージ DTO のパッケージだけ。
     */
    public static <T> JacksonJsonDeserializer<T> deserializer(Class<T> type) {
        return KafkaTrustedPackages.trustMessageDtos(new JacksonJsonDeserializer<>(type, MAPPER, true));
    }
}
