package com.project.common.kafka;

import org.springframework.kafka.support.serializer.JacksonJsonSerializer;

/**
 * Kafka 메시지 JSON 직렬화기 — {@link MessageJson} 의 매퍼로 쓴다(타입 헤더 {@code __TypeId__} 를 싣는 것은 그대로).
 *
 * <p>클래스인 까닭: 프로듀서 설정은 직렬화기를 <b>클래스</b>로 받는다({@code VALUE_SERIALIZER_CLASS_CONFIG}). Spring 의
 * {@code JacksonJsonSerializer.class} 를 그대로 넣으면 기본 생성자의 Jackson 3 기본값 매퍼가 된다.
 *
 * <p>[JA] Kafka メッセージ JSON のシリアライザ — {@link MessageJson} のマッパーで書く。プロデューサー設定はシリアライザを<b>クラス</b>で
 * 受けるのでクラスにする — Spring の {@code JacksonJsonSerializer.class} をそのまま渡すと Jackson 3 の既定値のマッパーになる。
 */
public class MessageJsonSerializer<T> extends JacksonJsonSerializer<T> {

    public MessageJsonSerializer() {
        super(MessageJson.MAPPER);
    }
}
