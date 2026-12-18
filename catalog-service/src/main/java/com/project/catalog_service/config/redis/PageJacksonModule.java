package com.project.catalog_service.config.redis;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;

import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

/**
 * Redis 캐시가 {@link PageImpl} 을 되읽을 수 있게 해 주는 Jackson 모듈.
 *
 * <p>배경(docs/16 B-27): 검색 결과 DTO 는 {@code Page<ProductDto>} 를 담고 있고
 * {@code @Cacheable("search_cache")} 로 Redis 에 JSON 직렬화된다. 그런데 {@code PageImpl} 에는
 * 기본 생성자도 {@code @JsonCreator} 도 없어 이 모듈이 없으면 <b>역직렬화가 불가능</b>하다 — 캐시 히트마다
 * SerializationException(HTTP 500), 즉 <b>같은 검색어는 TTL 동안 계속 500</b> 이 된다.
 *
 * <p>응답 형태(wire format)를 바꾸지 않기 위해 DTO 를 고치는 대신 역직렬화기를 제공한다.
 *
 * <p>[JA] Redis キャッシュが {@link PageImpl} を読み戻せるようにする Jackson モジュール。
 *      背景(docs/16 B-27): 検索結果 DTO は {@code Page<ProductDto>} を持ち、
 *      {@code @Cacheable("search_cache")} で Redis に JSON シリアライズされる。ところが {@code PageImpl} には
 *      デフォルトコンストラクタも {@code @JsonCreator} もなく <b>デシリアライズが不可能</b> だった。結果として
 *      1 回目の検索 → キャッシュミス → 正常応答 + キャッシュ保存、
 *      2 回目の検索 → キャッシュヒット → SerializationException → HTTP 500。
 *      つまり <b>同じ検索語は TTL の間ずっと 500</b> になる状態だった。実際の Elasticsearch を付けて
 *      2 回呼んでみて初めて露見する欠陥である。
 *      応答形式(wire format)を変えないため、DTO を直す代わりにデシリアライザを提供する。
 */
public class PageJacksonModule extends SimpleModule {

    public PageJacksonModule() {
        addDeserializer(PageImpl.class, new PageImplDeserializer());
    }

    /**
     * 파서에서 바로 읽는다 — 트리를 만들지 않는다.
     *
     * <p>페이지 전체를 {@code readTree} 로 트리로 만든 뒤 원소마다 {@code treeToValue} 로 다시 읽으면 검색 결과 바이트의 대부분인
     * 상품 목록을 두 번 읽는다 — 캐시 값 풀기의 큰 몫이다(docs/83 §5, {@code SinglePassJsonRedisSerializer} 와 같은 까닭).
     * 원소는 {@code @class} 로 복원한다.
     *
     * <p>[JA] パーサから直接読む — ツリーを作らない。ページ全体をツリーにしてから要素ごとに読み直すと商品一覧を二度読む(キャッシュ復元の大きな部分)。
     */
    static class PageImplDeserializer extends JsonDeserializer<PageImpl<?>> {

        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public PageImpl<?> deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            List<Object> content = new ArrayList<>();
            int number = 0;
            int size = 0;
            Long total = null;

            // @class 를 읽은 타입 역직렬화기가 넘기면 다음 필드 이름에, 타입 정보 없이 오면 '{' 에 서 있다
            // [JA] @class を読んだ型デシリアライザが渡せば次のフィールド名に、型情報なしで来れば '{' に立っている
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
                    default -> p.skipChildren();   // pageable · sort · last … — 다시 셀 수 있는 값이다 [JA] pageable · sort · last … — 数え直せる値である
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
         *
         * <p>[JA] 既定の型情報が有効だとコレクションは配列にプロパティを入れられず
         *        ["java.util.ArrayList", [ {...}, {...} ]]
         *      形式の wrapper array でシリアライズされる。その場合、実際の要素配列は 2 番目の項目である。要素の型はシリアライズ時に記録された型情報(@class)で復元される。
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
                    // [JA] 外側の配列の終わりまで(二項目の形だけを wrapper とみなす — その後ろはない)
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
