package com.project.common.config;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import tools.jackson.databind.DefaultTyping;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import tools.jackson.databind.jsontype.PolymorphicTypeValidator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Optional;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;

/**
 * 공용 Redis 캐시의 매퍼를 만드는 곳 — 빈은 두지 않는다. 서비스의 매퍼는 Boot 가 만드는 {@code JsonMapper} 하나다
 * ({@link Jackson3Defaults} 가 기본값을 준다).
 * [JA] 共用 Redis キャッシュのマッパーを作る所 — Bean は置かない。サービスのマッパーは Boot が作る {@code JsonMapper} 一つ。
 */
public final class RedisConfig {

    private RedisConfig() {
    }

    /**
     * 공용 캐시 값(장바구니)의 매퍼 — {@code @class} 로 타입을 남긴다. <b>빈이 아니다</b>: {@code JsonMapper} 빈이 하나 더 있으면 Boot 의
     * 자동 설정 매퍼(HTTP 응답 · 아웃박스가 쓰는 것)가 물러난다.
     *
     * <p>⚠️ <b>Jackson 2 때의 기본값으로 만든다</b>({@code builderWithJackson2Defaults}) — 배포 중 옛 파드(Jackson 2)가 쓴 장바구니를 새 파드가
     * 읽고, 새 파드가 쓴 것을 옛 파드가 읽는다(docs/104 §2-3-3). 저장 모양(날짜는 배열 · 프로퍼티 순서 · 원시값의 null 허용)이 같다는 것은
     * {@code CacheObjectMapperCompatibilityTest} 의 고정된 바이트가 지킨다.
     *
     * <p>[JA] 共用キャッシュ値(カート)のマッパー — {@code @class} で型を残す。<b>Bean ではない</b>: {@code JsonMapper} の Bean がもう一つあると
     * Boot の自動設定のマッパーが引いてしまう。⚠️ Jackson 2 の頃の既定値で作る — デプロイ中、古い Pod(Jackson 2)が書いたカートを新しい Pod が読み、
     * 逆も読む。保存形式が同じであることは固定したバイト列の試験が守る。
     */
    public static JsonMapper cacheJsonMapper() {
        PolymorphicTypeValidator ptv = BasicPolymorphicTypeValidator.builder()
                .allowIfSubType("com.project.")
                .allowIfSubType(ArrayList.class)
                .allowIfSubType(LinkedHashMap.class)
                .allowIfSubType(LinkedHashSet.class)
                .allowIfSubType(HashMap.class)
                .allowIfSubType(HashSet.class)
                .allowIfSubType(LocalDateTime.class)
                .allowIfSubType(BigDecimal.class)
                .allowIfSubType(Instant.class)
                .allowIfSubType(Optional.class)
                .build();
        return JsonMapper.builderWithJackson2Defaults()
                .activateDefaultTyping(ptv, DefaultTyping.NON_FINAL, JsonTypeInfo.As.PROPERTY)
                // 모르는 필드는 무시한다. 캐시는 배포를 넘어 남는다 — DTO(CartDto 등)에 필드를 더하거나 뺀 배포의 롤링 중, 옛 파드가 새 값을
                // (새 파드가 옛 값을) 읽다 UnrecognizedPropertyException 으로 장바구니 조회가 깨진다.
                // [JA] 未知のフィールドは無視する。キャッシュはデプロイをまたいで残る — DTO にフィールドを足す/消すデプロイのローリング中、
                //      旧 Pod が新しい値を(新 Pod が古い値を)読んで UnrecognizedPropertyException でカート照会が壊れる。
                .disable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
    }
}
