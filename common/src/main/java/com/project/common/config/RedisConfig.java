package com.project.common.config;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import tools.jackson.databind.DefaultTyping;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import tools.jackson.databind.jsontype.PolymorphicTypeValidator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Optional;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;

@Configuration
public class RedisConfig {

    /**
     * 서비스의 기본 ObjectMapper — HTTP 응답 · STOMP · 아웃박스 페이로드 · 외부 API 응답 읽기가 쓴다.
     *
     * <p>이 빈이 있으면 Boot 의 자동 설정 매퍼가 만들어지지 않으므로(같은 타입이 있으면 물러난다) 맨 {@code new ObjectMapper()} 를
     * 쓰면 이 클래스를 스캔하는 cart · order · chat 이 Boot 의 기본값을 하나도 받지 못한다.
     * <ul>
     *   <li>날짜가 배열 · 초 단위 숫자로 나간다 — 화면({@code util/datetime.js} 의 parseServerDate)은 ISO 문자열을 기대하고 숫자는
     *       밀리초로 읽어 기한 · 시각이 깨진다.</li>
     *   <li>모르는 필드에서 실패한다 — 요청 본문에 필드 하나가 더 오거나 외부 API(PortOne · Stripe · 환율) 응답에 필드가 늘면 오류다.</li>
     *   <li>{@code spring.jackson.*} 설정이 먹지 않는다.</li>
     * </ul>
     * 그래서 Boot 의 빌더로 만든다 — 자동 설정과 같은 기본값(ISO 날짜, 모르는 필드 무시, 모듈 자동 등록)과 {@code spring.jackson.*}.
     * 빌더가 없는 문맥(웹이 아닌 단독 사용)에서도 같은 두 기본값을 직접 건다. {@code @Primary} — 캐시 매퍼와 타입이 같아 이름으로만
     * 고르던 주입을 분명히 한다(캐시 매퍼는 빈이 아니다 — {@link #cacheJsonMapper()}).
     *
     * <p>[JA] サービスの既定の ObjectMapper — HTTP 応答・STOMP・アウトボックスのペイロード・外部 API 応答の読み取りが使う。この Bean が
     * あると Boot の自動設定のマッパーが作られない(同じ型があれば引く)ので、素の {@code new ObjectMapper()} では cart・order・chat が
     * Boot の既定値を受けない — 日付が配列・秒の数値で出て画面が壊れ、未知のフィールドで失敗し、{@code spring.jackson.*} も効かない。
     * そのため Boot のビルダーで作る。
     */
    @Bean
    @Primary
    public ObjectMapper objectMapper(ObjectProvider<Jackson2ObjectMapperBuilder> builder) {
        Jackson2ObjectMapperBuilder b = builder.getIfAvailable();
        if (b == null) {
            // Boot 의 자동 설정이 거는 것과 같다(JacksonAutoConfiguration 의 기본 featureDefaults). 빌더의 json() 은 모르는 필드
            // 무시 · java.time 모듈 등록까지만 한다. ／ [JA] Boot の自動設定と同じ既定値を直接掛ける。
            b = Jackson2ObjectMapperBuilder.json()
                    .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS,
                            SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);
        }
        return b.build();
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
