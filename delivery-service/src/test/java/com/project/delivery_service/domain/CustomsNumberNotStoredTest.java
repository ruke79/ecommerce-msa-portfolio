package com.project.delivery_service.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.util.Arrays;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.delivery_service.dto.RegisterTrackingRequest;

/**
 * 🔒 통관번호(개인통관고유부호 · 신고번호)는 받지도 저장하지도 않는다 — 읽는 곳이 없는 개인정보였다(보안 감사 D6).
 * [JA] 通関番号は受け取りも保存もしない — 読む所のない個人情報だった。
 */
@DisplayName("통관번호를 받지도 저장하지도 않는다")
class CustomsNumberNotStoredTest {

    @Test
    @DisplayName("🔴 송장 등록 요청에도 상자 엔티티에도 통관번호 필드가 없다")
    void noCustomsNumberField() {
        for (Class<?> type : new Class<?>[] { RegisterTrackingRequest.class, Shipment.class }) {
            assertThat(Arrays.stream(type.getDeclaredFields()).map(Field::getName)).as(type.getSimpleName())
                    .isNotEmpty().noneMatch(name -> name.toLowerCase().contains("customs"));
        }
    }
}
