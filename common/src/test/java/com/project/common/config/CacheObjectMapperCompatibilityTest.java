package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.project.common.dto.CartDto;
import com.project.common.dto.CartProductDto;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 공용 캐시 매퍼({@link RedisConfig#cacheJsonMapper()}) — 배포를 넘어 남은 캐시 값을 읽을 수 있는가.
 *
 * <p>cart-service 의 RedisTemplate({@code CartCacheStore})이 이 매퍼로 {@code CartDto} 를 쓰고 읽는다. 두 가지를 지킨다:
 * ① 다음 릴리스가 필드를 더해도 옛 파드가 읽는다 ② Jackson 3 로 옮긴 뒤에도 <b>Jackson 2 파드가 쓴 바이트</b>를 읽고 같은 바이트를 쓴다
 * (배포 · 되돌림 중 두 판의 파드가 같은 장바구니 캐시를 읽는다 — docs/104 §2-3-3).
 *
 * <p>[JA] 共用キャッシュマッパー — デプロイをまたいで残ったキャッシュ値を読めるか。① 次のリリースがフィールドを足しても古い Pod が読む
 * ② Jackson 3 へ移した後も <b>Jackson 2 の Pod が書いたバイト列</b>を読み、同じバイト列を書く(デプロイ · ロールバック中、二つの版の Pod が
 * 同じカートのキャッシュを読む)。
 */
@DisplayName("공용 캐시 매퍼 — 다음 릴리스 · Jackson 2 파드가 쓴 캐시 값을 읽는다")
class CacheObjectMapperCompatibilityTest {

    /** Jackson 2 파드가 실제로 쓴 장바구니(2026-12-27, 전환 직전의 직렬화기로 만든 것) — 고치지 않는다. [JA] Jackson 2 の Pod が実際に書いたカート — 直さない。 */
    private static final String WRITTEN_BY_JACKSON2 = "{\"@class\":\"com.project.common.dto.CartDto\",\"userId\":\"7\",\"userImage\":null,"
            + "\"products\":[\"java.util.ArrayList\",[{\"@class\":\"com.project.common.dto.CartProductDto\",\"id\":\"10\",\"productId\":\"5\","
            + "\"name\":null,\"image\":null,\"size\":null,\"skuCode\":\"FAS-5-M\",\"qty\":2,\"color\":null,\"price\":null,\"shipping\":null,\"style\":0}]],"
            + "\"cartTotal\":[\"java.math.BigDecimal\",12.50],\"totalAfterDiscount\":null}";

    private final JsonMapper mapper = RedisConfig.cacheJsonMapper();
    /** cart-service 의 RedisTemplate 과 같은 직렬화기. [JA] cart-service の RedisTemplate と同じシリアライザ。 */
    private final JacksonJsonRedisSerializer<Object> serializer = new JacksonJsonRedisSerializer<>(mapper, Object.class);

    private static CartDto cart() {
        return CartDto.builder().userId("7").cartTotal(new BigDecimal("12.50"))
                .products(new ArrayList<>(List.of(CartProductDto.builder().id("10").productId("5").skuCode("FAS-5-M").qty(2).build())))
                .build();
    }

    /** 전환 전의 파드가 쓰던 직렬화기 그대로 — Jackson 2 를 걷어낼 때(5단계) 이것을 쓰는 시험과 함께 지운다. [JA] 移行前の Pod のシリアライザそのまま — 第 5 段階で消す。 */
    private static Jackson2JsonRedisSerializer<Object> jackson2Pod() {
        com.fasterxml.jackson.databind.ObjectMapper old = new com.fasterxml.jackson.databind.ObjectMapper();
        old.registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule());
        old.activateDefaultTyping(
                com.fasterxml.jackson.databind.jsontype.BasicPolymorphicTypeValidator.builder()
                        .allowIfSubType("com.project.").allowIfSubType(ArrayList.class).allowIfSubType(BigDecimal.class).build(),
                com.fasterxml.jackson.databind.ObjectMapper.DefaultTyping.NON_FINAL, JsonTypeInfo.As.PROPERTY);
        old.configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        return new Jackson2JsonRedisSerializer<>(old, Object.class);
    }

    @Test
    @DisplayName("🔴 CartDto · 안의 CartProductDto 에 모르는 필드가 있어도 읽히고, 아는 값은 그대로다")
    void readsValueWrittenByNextRelease() {
        ObjectNode tree = (ObjectNode) mapper.readTree(mapper.writeValueAsString(cart()));
        tree.put("addedInNextRelease", "x");
        // products 는 [타입, [요소…]] 모양(기본 타이핑) — 요소에도 새 필드를 더한다
        // [JA] products は [型, [要素…]] の形(デフォルトタイピング) — 要素にも新しいフィールドを足す
        ObjectNode line = (ObjectNode) ((ArrayNode) tree.get("products").get(1)).get(0);
        line.put("alsoNew", 1);

        Object back = mapper.readValue(mapper.writeValueAsString(tree), Object.class);

        assertThat(back).isInstanceOf(CartDto.class);
        CartDto read = (CartDto) back;
        assertThat(read.getUserId()).isEqualTo("7");
        assertThat(read.getCartTotal()).isEqualByComparingTo("12.50");
        assertThat(read.getProducts()).singleElement().satisfies(p -> {
            assertThat(p.getSkuCode()).isEqualTo("FAS-5-M");
            assertThat(p.getQty()).isEqualTo(2);
        });
    }

    @Test
    @DisplayName("🔴 Jackson 2 파드가 쓴 장바구니를 읽고, 같은 장바구니를 같은 바이트로 쓴다")
    void readsAndWritesTheJackson2Shape() {
        Object back = serializer.deserialize(WRITTEN_BY_JACKSON2.getBytes(StandardCharsets.UTF_8));

        assertThat(back).isInstanceOfSatisfying(CartDto.class, read -> {
            assertThat(read.getCartTotal()).isEqualByComparingTo("12.50");
            assertThat(read.getProducts()).singleElement().satisfies(p -> {
                assertThat(p.getQty()).isEqualTo(2);
                assertThat(p.getStyle()).isZero();
            });
        });
        assertThat(new String(serializer.serialize(cart()), StandardCharsets.UTF_8)).isEqualTo(WRITTEN_BY_JACKSON2);
        assertThat(new String(serializer.serialize(back), StandardCharsets.UTF_8)).isEqualTo(WRITTEN_BY_JACKSON2);
    }

    @Test
    @DisplayName("되돌림 — 새 파드가 쓴 장바구니를 옛 파드(Jackson 2 직렬화기)가 읽고, 옛 파드가 쓴 것도 같은 바이트다")
    void jackson2PodReadsWhatWeWrite() {
        Jackson2JsonRedisSerializer<Object> oldPod = jackson2Pod();

        assertThat(new String(oldPod.serialize(cart()), StandardCharsets.UTF_8)).as("고정한 바이트가 옛 직렬화기의 것인가").isEqualTo(WRITTEN_BY_JACKSON2);
        Object back = oldPod.deserialize(serializer.serialize(cart()));

        assertThat(back).isInstanceOfSatisfying(CartDto.class,
                read -> assertThat(read.getProducts()).singleElement().satisfies(p -> assertThat(p.getSkuCode()).isEqualTo("FAS-5-M")));
    }

    @Test
    @DisplayName("원시값 자리의 null(옛 값 · 다른 판이 쓴 값)을 0 으로 읽는다 — Jackson 3 기본값은 거절한다")
    void nullForPrimitiveReadsAsZero() {
        String stored = WRITTEN_BY_JACKSON2.replace("\"qty\":2", "\"qty\":null");

        Object back = serializer.deserialize(stored.getBytes(StandardCharsets.UTF_8));

        assertThat(((CartDto) back).getProducts().get(0).getQty()).isZero();
    }

    @Test
    @DisplayName("🔒 허용 목록 밖의 타입(@class)은 만들지 않는다 — 가젯 방어")
    void rejectsTypesOutsideAllowlist() {
        byte[] gadget = "[\"java.io.File\",\"/etc/passwd\"]".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> serializer.deserialize(gadget))
                .isInstanceOf(org.springframework.data.redis.serializer.SerializationException.class);
    }
}
