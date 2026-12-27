package com.project.catalog_service.config.redis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import tools.jackson.core.JsonParser;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;

import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.ProductSizeDto;
import com.project.common.dto.ProductSkuDto;

/**
 * 캐시 값을 한 번만 읽는다 — docs/83 §5(2026-10-23 CPU 프로파일: 캐시 풀기 13.6%, 그중 같은 JSON 을 다시 읽는 몫 5.2%).
 *
 * <p>둘을 지킨다. ① 한 번만 읽는다 — 파서를 몇 번 여는지 센다(Spring Data Redis 기본은 타입을 찾느라 두 번). ② 저장 모양 · 읽은 값이
 * Spring 의 직렬화기와 같다. Jackson 2 때의 저장 모양과 같은지는 {@code CacheSerializerCompatibilityTest} 의 고정 바이트가 본다.
 *
 * <p>[JA] キャッシュ値を一度だけ読む。パーサを開く回数を数え、保存形式と読んだ値が Spring のシリアライザと同じことを確かめる。
 */
@DisplayName("캐시 값 직렬화기 — 한 번만 읽고, 값은 Spring 의 직렬화기와 같다")
class SinglePassJsonRedisSerializerTest {

    /** 내용 비교용(프로퍼티 순서 무시) — Page 의 프로퍼티 순서는 JVM 의 리플렉션 순서를 따른다. [JA] 内容の比較用(プロパティの順序は無視) — Page のプロパティの順序は JVM のリフレクション順に従う。 */
    private static final JsonMapper TREE = JsonMapper.builder().build();

    /** 바이트로 파서를 열 때마다 센다 — 값 읽기와 타입 찾기의 트리 읽기가 모두 여기를 지난다(공개 createParser 의 모든 겹침이 이리 온다). */
    // [JA] バイト列でパーサを開くたびに数える — 値の読み取りと型探しのツリー読み取りがすべてここを通る(公開 createParser のすべてのオーバーロードがここに来る)。
    static final class CountingFactory extends JsonFactory {
        final AtomicInteger opened = new AtomicInteger();

        @Override
        protected JsonParser _createParser(tools.jackson.core.ObjectReadContext readCtxt, tools.jackson.core.io.IOContext ctxt,
                byte[] data, int offset, int len) {
            opened.incrementAndGet();
            return super._createParser(readCtxt, ctxt, data, offset, len);
        }
    }

    private static ProductDto product(String id) {
        ProductSizeDto size = ProductSizeDto.builder().id("1").size("M").skuCode("FAS-" + id + "-M").quantity(3).price(new BigDecimal("9.90")).build();
        ProductSkuDto sku = ProductSkuDto.builder().sku("FAS-" + id).sizes(new ArrayList<>(List.of(size))).build();
        return ProductDto.builder().id(id).name("셔츠 " + id).slug("shirt-" + id).skus(new ArrayList<>(List.of(sku))).build();
    }

    /** search_cache 에 실제로 들어가는 모양 — 상품 쪽(Page) · 메뉴 목록. */
    // [JA] search_cache に実際に入る形 — 商品側(Page)・メニュー一覧。
    private static SearchResultDto searchResult() {
        return SearchResultDto.builder()
                .product(new PageImpl<>(new ArrayList<>(List.of(product("1"), product("2"))), PageRequest.of(0, 20), 2))
                .colors(new ArrayList<>(List.of("red", "blue")))
                .brandsDB(new ArrayList<>(List.of("acme")))
                .totalProducts(2)
                .build();
    }

    @Test
    @DisplayName("🔴 search_cache 값을 읽을 때 파서를 한 번만 연다(Spring Data Redis 의 직렬화기는 두 번)")
    void readsOnce() {
        CountingFactory before = new CountingFactory();
        CountingFactory now = new CountingFactory();
        GenericJacksonJsonRedisSerializer plain = new GenericJacksonJsonRedisSerializer(RedisCacheConfig.cacheValueMapper(JsonMapper.builder(before)));
        GenericJacksonJsonRedisSerializer single = new RedisCacheConfig.SinglePassJsonRedisSerializer(RedisCacheConfig.cacheValueMapper(JsonMapper.builder(now)));
        byte[] stored = plain.serialize(searchResult());

        plain.deserialize(stored);
        single.deserialize(stored);

        assertThat(before.opened).as("그대로 쓰면: 타입 찾기(readTree) + 값 읽기").hasValue(2);
        assertThat(now.opened).hasValue(1);
    }

    @Test
    @DisplayName("한 번만 읽는 직렬화기도 Spring 의 직렬화기와 같은 값 · 같은 모양이다 — search_cache · products 가 담는 것 모두")
    void sameValuesAndShapeAsThePlainSerializer() {
        List<Object[]> pairs = List.of(
                new Object[] {RedisCacheConfig.cacheValueSerializer(), searchResult()},
                new Object[] {RedisCacheConfig.cacheValueSerializer(), new ArrayList<>(List.of("red", "blue"))},
                new Object[] {RedisCacheConfig.cacheValueSerializer(), product("4")},
                new Object[] {RedisCacheConfig.permanentValueSerializer(), new ArrayList<>(List.of(product("6"), product("7")))},
                new Object[] {RedisCacheConfig.permanentValueSerializer(), "true"});
        GenericJacksonJsonRedisSerializer plain = new GenericJacksonJsonRedisSerializer(RedisCacheConfig.cacheValueMapper(JsonMapper.builder()));

        for (Object[] p : pairs) {
            GenericJacksonJsonRedisSerializer now = (GenericJacksonJsonRedisSerializer) p[0];
            String what = p[1].getClass().getSimpleName();
            byte[] stored = plain.serialize(p[1]);
            assertThat(TREE.readTree(now.serialize(p[1]))).as("저장 모양 — %s", what).isEqualTo(TREE.readTree(stored));

            Object read = now.deserialize(stored);
            assertThat(read).as("읽은 타입 — %s", what).hasSameClassAs(plain.deserialize(stored));
            // 읽은 값을 다시 써서 비교한다 — DTO 에 equals 가 없어도 모든 필드를 본다 [JA] 読んだ値を書き戻して比べる — DTO に equals がなくても全フィールドを見る
            assertThat(TREE.readTree(now.serialize(read))).as("읽은 값 — %s", what).isEqualTo(TREE.readTree(stored));
        }
    }

    /**
     * 🔒 캐시가 실제로 담지 않는 타입(@class)은 되살리지 않는다 — Jackson 기본 타이핑 가젯 방어(위 {@code sameValuesAndShapeAsThePlainSerializer}
     * 가 담는 타입 — SearchResultDto · PageImpl · ProductDto · ArrayList · BigDecimal — 은 그대로 읽히는 것을 이미 지킨다).
     *
     * <p>검증기 없는 기본 타이핑은 @class 가 가리키는 어떤 non-final 타입이든 만든다. 좁힌 검증기({@link RedisCacheConfig#cacheValueMapper})는
     * 허용 목록 밖을 거절한다 — 넓히면 이 시험이 실패한다({@code java.io.File} 은 문자열 하나로 만들어진다).
     * [JA] キャッシュが実際に持たない型は復元しない — ガジェット防御。
     */
    @Test
    @DisplayName("🔴 캐시가 담지 않는 타입(@class = java.io.File)은 거절한다 — 가젯 방어(products 도 같은 검증기)")
    void rejectsTypesOutsideCacheAllowlist() {
        JsonMapper mapper = RedisCacheConfig.cacheValueMapper(JsonMapper.builder());
        byte[] gadget = "[\"java.io.File\",\"/etc/passwd\"]".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> mapper.readValue(gadget, Object.class))
                .isInstanceOf(tools.jackson.databind.DatabindException.class);
        assertThatThrownBy(() -> RedisCacheConfig.permanentValueSerializer().deserialize(gadget))
                .isInstanceOf(org.springframework.data.redis.serializer.SerializationException.class);
    }

    @Test
    @DisplayName("facet · products_by_category 가 담는 java.util 목록은 그대로 읽힌다")
    void allowsCollectionCacheTypes() {
        GenericJacksonJsonRedisSerializer s = RedisCacheConfig.cacheValueSerializer();
        Object back = s.deserialize(s.serialize(new ArrayList<>(List.of(product("1"), product("2")))));
        assertThat(back).isInstanceOf(List.class);
        assertThat((List<?>) back).hasSize(2).allSatisfy(e -> assertThat(e).isInstanceOf(ProductDto.class));
    }
}
