package com.project.catalog_service.config.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import com.project.catalog_service.dto.ContentDtos.BannerSlot;
import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.ProductSizeDto;
import com.project.common.dto.ProductSkuDto;

/**
 * 상품 캐시 직렬화기 — 배포를 넘어 남은 캐시 값을 읽을 수 있는가.
 *
 * <p>{@code products} 는 {@link RedisCacheConfig#permanentValueSerializer()}, 그 밖의 캐시는
 * {@link RedisCacheConfig#cacheValueSerializer()} 를 쓴다. 둘 다 예전에는 모르는 필드에서 실패해, {@code ProductDto} 등에 필드를
 * 더한 배포의 롤링 중 옛 파드가 새 파드가 쓴 값을 읽다 상품 조회가 깨졌다(DTO 두 개에만 {@code @JsonIgnoreProperties} 가 있었다).
 *
 * <p>[JA] 商品キャッシュのシリアライザ — デプロイをまたいで残ったキャッシュ値を読めるか。以前はどちらも未知のフィールドで失敗し、
 * 商品 DTO にフィールドを足したデプロイのローリング中に商品照会が壊れていた。
 */
@DisplayName("상품 캐시 직렬화기 — 다음 릴리스가 쓴 캐시 값을 옛 파드가 읽는다 · Jackson 2 파드가 쓴 값을 그대로 읽는다")
class CacheSerializerCompatibilityTest {

    private static final JsonMapper PLAIN = JsonMapper.builder().build();

    private static GenericJacksonJsonRedisSerializer serializer(String which) {
        return "permanent".equals(which) ? RedisCacheConfig.permanentValueSerializer() : RedisCacheConfig.cacheValueSerializer();
    }

    private static ProductDto product() {
        ProductSizeDto size = ProductSizeDto.builder().id("1").size("M").skuCode("FAS-5-M").quantity(3).price(new BigDecimal("9.90")).build();
        ProductSkuDto sku = ProductSkuDto.builder().sku("FAS-5").sizes(new ArrayList<>(List.of(size))).build();
        return ProductDto.builder().id("5").name("셔츠").slug("shirt").skus(new ArrayList<>(List.of(sku))).build();
    }

    /** Jackson 2 파드가 실제로 쓴 바이트(2026-12-27, 전환 직전의 직렬화기로 만든 것) — 고치지 않는다. [JA] Jackson 2 の Pod が実際に書いたバイト列 — 直さない。 */
    private static byte[] writtenByJackson2(String name) throws Exception {
        try (var in = CacheSerializerCompatibilityTest.class.getResourceAsStream("/redis-jackson2/" + name)) {
            return in.readAllBytes();
        }
    }

    /** 맨 위 객체와 skus[0] 에 모르는 필드를 더한다(기본 타이핑의 [타입, [요소…]] 모양을 따라). */
    // [JA] 最上位のオブジェクトと skus[0] に未知のフィールドを足す(既定のタイピングの [型, [要素…]] の形に従って)。
    private static byte[] withFieldsFromNextRelease(byte[] stored) throws Exception {
        ObjectNode tree = (ObjectNode) PLAIN.readTree(stored);
        tree.put("addedInNextRelease", "x");
        JsonNode skus = tree.get("skus");
        ((ObjectNode) skus.get(1).get(0)).put("alsoNew", 1);
        return PLAIN.writeValueAsBytes(tree);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"permanent", "cache"})
    @DisplayName("🔴 ProductDto · 안의 ProductSkuDto 에 모르는 필드가 있어도 읽히고, 아는 값은 그대로다")
    void readsValueWrittenByNextRelease(String which) throws Exception {
        GenericJacksonJsonRedisSerializer s = serializer(which);

        Object back = s.deserialize(withFieldsFromNextRelease(s.serialize(product())));

        assertThat(back).isInstanceOf(ProductDto.class);
        ProductDto read = (ProductDto) back;
        assertThat(read.getName()).isEqualTo("셔츠");
        assertThat(read.getSkus()).singleElement().satisfies(sku ->
                assertThat(sku.getSizes()).singleElement().satisfies(sz -> assertThat(sz.getSkuCode()).isEqualTo("FAS-5-M")));
    }

    /**
     * 배포 중 캐시에는 옛 파드(Jackson 2)가 쓴 값이 남아 있다. Jackson 3 의 기본값으로 만든 직렬화기는 이 바이트를 읽지 못했다 —
     * 원시값 자리의 {@code null}({@code "discount":0} 옆의 {@code "id":null} 이 아니라 {@code int} · {@code float} 필드에 온 null)을 거절하고,
     * 실패는 {@code LenientCacheErrorHandler} 가 삼켜 <b>캐시가 조용히 듣지 않게 된다</b>(매 요청이 DB 로). docs/104 §2-3-3.
     * [JA] デプロイ中、キャッシュには古い Pod(Jackson 2)が書いた値が残る。Jackson 3 の既定値のシリアライザはこのバイト列を読めなかった —
     * 失敗はエラーハンドラーが飲み込み、キャッシュが黙って効かなくなる。
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"products-list.json", "product.json", "search-result.json", "banners.json", "facet-strings.json", "flag.json"})
    @DisplayName("🔴 Jackson 2 파드가 쓴 바이트를 읽고, 다시 쓰면 같은 값이다(Page 밖은 바이트까지) — 배포 · 되돌림 중 캐시를 비울 필요가 없다")
    void readsAndRewritesWhatJackson2Wrote(String fixture) throws Exception {
        byte[] old = writtenByJackson2(fixture);
        GenericJacksonJsonRedisSerializer now = RedisCacheConfig.cacheValueSerializer();

        Object value = now.deserialize(old);

        assertThat(value).as("읽힌다").isNotNull();
        // 내용으로 견준다(프로퍼티 순서 무시) — Page 의 게터만 있는 프로퍼티(first · last · empty …)의 순서는 JVM 의 리플렉션 순서를 따라
        // 두 판 모두 실행마다 달라질 수 있다(전체 실행에서 한 번 어긋났다). 읽기는 이름으로 하므로 순서는 값에 영향이 없다.
        // [JA] 内容で比べる(プロパティの順序は無視) — Page のゲッターだけのプロパティの順序は JVM のリフレクション順で、実行ごとに変わり得る。
        assertThat(PLAIN.readTree(now.serialize(value))).as("저장 모양").isEqualTo(PLAIN.readTree(old));
        if (!fixture.startsWith("search-result")) {
            assertThat(new String(now.serialize(value), StandardCharsets.UTF_8)).as("저장 바이트").isEqualTo(new String(old, StandardCharsets.UTF_8));
        }
    }

    @Test
    @DisplayName("Jackson 2 파드가 쓴 값의 내용 — 상품 목록 · 검색 결과의 쪽 · 배너 기간")
    void valuesReadFromJackson2Bytes() throws Exception {
        GenericJacksonJsonRedisSerializer now = RedisCacheConfig.cacheValueSerializer();

        Object products = RedisCacheConfig.permanentValueSerializer().deserialize(writtenByJackson2("products-list.json"));
        assertThat(products).isInstanceOf(ArrayList.class);
        assertThat((List<?>) products).singleElement().isInstanceOfSatisfying(ProductDto.class, p -> {
            assertThat(p.getName()).isEqualTo("셔츠");
            assertThat(p.getSkus().get(0).getSizes().get(0).getPrice()).isEqualByComparingTo("9.90");
        });

        Object search = now.deserialize(writtenByJackson2("search-result.json"));
        assertThat(search).isInstanceOfSatisfying(SearchResultDto.class, r -> {
            assertThat(r.getProduct().getNumber()).isEqualTo(1);
            assertThat(r.getProduct().getSize()).isEqualTo(20);
            assertThat(r.getProduct().getTotalElements()).isEqualTo(45);
            assertThat(r.getProduct().getContent()).singleElement().isInstanceOf(ProductDto.class);
            assertThat(r.getColors()).containsExactly("red");
        });

        Object banners = now.deserialize(writtenByJackson2("banners.json"));
        assertThat((List<?>) banners).hasSize(2).first().isInstanceOfSatisfying(BannerSlot.class, b -> {
            assertThat(b.title()).isEqualTo("성탄");
            assertThat(b.startsAt()).isEqualTo(LocalDateTime.of(2026, 12, 24, 0, 0));
        });

        assertThat(RedisCacheConfig.permanentValueSerializer().deserialize(writtenByJackson2("flag.json"))).isEqualTo("true");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"permanent", "cache"})
    @DisplayName("되돌림 — 새 파드가 쓴 값을 옛 파드(Jackson 2 직렬화기)가 읽는다")
    void jackson2PodReadsWhatWeWrite(String which) {
        var oldPod = "permanent".equals(which) ? Jackson2EraCache.permanent() : Jackson2EraCache.cache();

        Object back = oldPod.deserialize(serializer(which).serialize(new ArrayList<>(List.of(product()))));

        assertThat((List<?>) back).singleElement().isInstanceOfSatisfying(ProductDto.class,
                p -> assertThat(p.getSkus().get(0).getSizes().get(0).getSkuCode()).isEqualTo("FAS-5-M"));
    }
}
