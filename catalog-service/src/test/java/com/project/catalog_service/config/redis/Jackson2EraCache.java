package com.project.catalog_service.config.redis;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * Jackson 3 전환(3단계, docs/104 §2-3-3) <b>전의 파드</b>가 쓰던 캐시 직렬화기 그대로 — 배포 · 되돌림 중 옛 파드와 새 파드가 같은 캐시를
 * 서로 읽는지 보는 상대역이다. 운영 코드가 아니다. Jackson 2 를 걷어낼 때(5단계) 이 파일과 이것을 쓰는 시험을 지운다 — 그 뒤에는
 * 고정된 바이트({@code src/test/resources/redis-jackson2})를 읽는 시험이 남는다.
 * [JA] Jackson 3 への移行(第 3 段階)<b>前の Pod</b> が使っていたキャッシュシリアライザそのまま — デプロイ · ロールバック中に新旧の Pod が同じ
 * キャッシュを互いに読めるかを見る相手役。本番コードではない。Jackson 2 を外すとき(第 5 段階)に消す — その後は固定したバイト列の試験が残る。
 */
final class Jackson2EraCache {

    private Jackson2EraCache() {
    }

    /** search_cache · banners · facet · product 의 옛 직렬화기. [JA] 旧シリアライザ。 */
    static GenericJackson2JsonRedisSerializer cache() {
        return new GenericJackson2JsonRedisSerializer(cacheMapper(new ObjectMapper()));
    }

    /** products · RedisTemplate 의 옛 직렬화기 — Spring Data Redis 기본 + 모르는 필드 무시. [JA] 既定 + 未知のフィールドの無視。 */
    static GenericJackson2JsonRedisSerializer permanent() {
        return new GenericJackson2JsonRedisSerializer()
                .configure(mapper -> mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES));
    }

    static ObjectMapper cacheMapper(ObjectMapper mapper) {
        mapper.registerModule(new JavaTimeModule());
        mapper.registerModule(new PageModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        mapper.activateDefaultTypingAsProperty(
                BasicPolymorphicTypeValidator.builder()
                        .allowIfSubType("com.project.")
                        .allowIfSubType("org.springframework.data.domain.")
                        .allowIfSubType("java.util.")
                        .allowIfSubType("java.time.")
                        .allowIfSubType(java.math.BigDecimal.class)
                        .build(),
                ObjectMapper.DefaultTyping.NON_FINAL,
                "@class");
        return mapper;
    }

    static final class PageModule extends SimpleModule {
        PageModule() {
            addDeserializer(PageImpl.class, new PageImplDeserializer());
        }
    }

    static class PageImplDeserializer extends JsonDeserializer<PageImpl<?>> {

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public PageImpl<?> deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            List<Object> content = new ArrayList<>();
            int number = 0;
            int size = 0;
            Long total = null;

            // @class 를 읽은 타입 역직렬화기가 넘기면 다음 필드 이름에, 타입 정보 없이 오면 '{' 에 서 있다
            // [JA] @class を読んだ型デシリアライザが渡すと次のフィールド名に、型情報なしで来ると '{' に立っている
            JsonToken t = p.currentToken();
            if (t == JsonToken.START_OBJECT) {
                t = p.nextToken();
            }
            for (; t == JsonToken.FIELD_NAME; t = p.nextToken()) {
                String name = p.currentName();
                JsonToken value = p.nextToken();
                boolean present = value != JsonToken.VALUE_NULL;
                switch (name) {
                    case "content" -> readContent(p, ctxt, content);
                    case "number" -> number = present ? p.getValueAsInt() : 0;
                    case "size" -> size = present ? p.getValueAsInt() : 0;
                    case "totalElements" -> total = present ? p.getValueAsLong() : null;
                    default -> p.skipChildren();   // pageable · sort · last … — 다시 셀 수 있는 값이다 [JA] 計算し直せる値
                }
            }

            // size 가 0이면 PageRequest.of 가 IllegalArgumentException 을 던지므로 보정한다.
            // [JA] size が 0 だと PageRequest.of が IllegalArgumentException を投げるので補正する。
            int pageSize = size > 0 ? size : Math.max(content.size(), 1);

            return new PageImpl(content, PageRequest.of(number, pageSize), total != null ? total : content.size());
        }

        /**
         * 기본 타입 정보가 켜져 있으면 컬렉션은 배열에 프로퍼티를 넣을 수 없어
         *   ["java.util.ArrayList", [ {...}, {...} ]]
         * 형태의 wrapper array 로 직렬화된다. 그 경우 실제 원소 배열은 두 번째 항목이다. 원소 타입은 직렬화 시 기록된 타입 정보(@class)로 복원된다.
         * [JA] 既定の型情報が有効だとコレクションは ["java.util.ArrayList", [ … ]] の wrapper array で直列化される。実際の要素は二番目の項目。
         */
        private static void readContent(JsonParser p, DeserializationContext ctxt, List<Object> content) throws IOException {
            if (p.currentToken() != JsonToken.START_ARRAY) {
                p.skipChildren();
                return;
            }
            JsonToken t = p.nextToken();
            if (t == JsonToken.VALUE_STRING) {
                String first = p.getText();
                t = p.nextToken();
                if (t == JsonToken.START_ARRAY) {
                    readElements(p, ctxt, content, p.nextToken());
                    // 바깥 배열의 끝까지(두 항목 모양만 wrapper 로 본다 — 그 뒤는 없다)
                    // [JA] 外側の配列の終わりまで(二項目の形だけを wrapper と見る — その後は無い)
                    for (t = p.nextToken(); t != JsonToken.END_ARRAY && t != null; t = p.nextToken()) {
                        p.skipChildren();
                    }
                    return;
                }
                content.add(first);   // 문자열 원소의 평범한 배열 [JA] 文字列要素の普通の配列
            }
            readElements(p, ctxt, content, t);
        }

        private static void readElements(JsonParser p, DeserializationContext ctxt, List<Object> content, JsonToken t)
                throws IOException {
            for (; t != JsonToken.END_ARRAY && t != null; t = p.nextToken()) {
                content.add(t == JsonToken.VALUE_NULL ? null : ctxt.readValue(p, Object.class));
            }
        }
    }
}
