package com.project.order_service.json;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.project.common.json.JacksonParity;

/**
 * Jackson 2 → 3 전환의 대조(docs/104 §2-3) — 이 모듈의 모든 형이 옮겨 갈 Jackson 3 설정에서 지금(Jackson 2)과 같은 JSON 을 내고 읽는다.
 * 새 DTO 가 달라지면 여기서 먼저 드러난다(긴 id 가 숫자로 · 이름이 사라짐 · 읽지 못함).
 * [JA] Jackson 2 → 3 移行の対照 — このモジュールの全型が移行先の Jackson 3 設定で今(Jackson 2)と同じ JSON を出し、読む。
 */
class JacksonParityTest {

    @Test
    void everyTypeSerializesTheSameUnderJackson3() {
        JacksonParity.assertSameAsJackson2("com.project.order_service", Map.ofEntries(
            Map.entry("ORDER com.project.order_service.domain.entity.OrderEntity",
                    "도메인 객체 — JSON 으로 내지 않는다(속성 순서만)")
        ));
    }
}
