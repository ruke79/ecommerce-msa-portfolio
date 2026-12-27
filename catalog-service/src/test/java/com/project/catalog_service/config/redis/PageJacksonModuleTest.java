package com.project.catalog_service.config.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.ProductColorDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.ProductSizeDto;
import com.project.common.dto.ProductSkuDto;

/**
 * Redis 캐시가 {@code Page} 를 되읽을 수 있는지 검증한다 (docs/16 B-27).
 *
 * <p>검색 결과 DTO 는 {@code Page<ProductDto>} 를 담고 {@code @Cacheable("search_cache")} 로
 * Redis 에 JSON 저장된다. {@code PageImpl} 에는 기본 생성자도 {@code @JsonCreator} 도 없어
 * <b>역직렬화가 불가능</b>했고, 그 결과 실제 동작은 이랬다:
 *
 * <pre>
 *   1회차 검색 → 캐시 미스 → 정상 응답
 *   2회차 검색 → 캐시 히트 → SerializationException → HTTP 500  (TTL 60분 내내)
 * </pre>
 *
 * <p>즉 <b>같은 검색어는 한 번만 동작</b>했다. 실제 ES 를 붙이고 두 번 호출해야만 드러난다.
 *
 * <p>[JA] Redis キャッシュが {@code Page} を読み戻せるかを検証する(docs/16 B-27)。
 * <p>検索結果 DTO は {@code Page<ProductDto>} を持ち、{@code @Cacheable("search_cache")} で Redis に JSON 保存される。{@code PageImpl} には既定コンストラクタも {@code @JsonCreator} もなく
 * <b>デシリアライズが不可能</b>で、その結果、実際の動作はこうだった: 1 回目の検索はキャッシュミスで正常応答、2 回目はキャッシュヒット → SerializationException → HTTP 500(TTL 60 分のあいだずっと)。
 * <p>つまり<b>同じ検索語は一回しか動かなかった。</b>実際の ES を付けて二回呼んで初めて現れる。
 */
class PageJacksonModuleTest {

    /** RedisCacheConfig 의 캐시 직렬화기와 같은 매퍼. [JA] RedisCacheConfig のキャッシュシリアライザと同じマッパー。 */
    private JsonMapper cacheMapper() {
        return RedisCacheConfig.cacheValueMapper(JsonMapper.builder());
    }

    @Test
    @DisplayName("PageImpl 을 직렬화한 뒤 다시 읽을 수 있어야 한다")
    void pageSurvivesRoundTrip() throws Exception {
        JsonMapper mapper = cacheMapper();
        Page<String> original = new PageImpl<>(List.of("a", "b", "c"), PageRequest.of(0, 20), 3);

        String json = mapper.writeValueAsString(original);
        Object restored = mapper.readValue(json, Object.class);

        assertThat(restored).isInstanceOf(Page.class);
        @SuppressWarnings("unchecked")
        Page<String> page = (Page<String>) restored;
        assertThat(page.getContent()).containsExactly("a", "b", "c");
        assertThat(page.getTotalElements()).isEqualTo(3);
        assertThat(page.getNumber()).isZero();
    }

    @Test
    @DisplayName("빈 페이지도 예외 없이 복원되어야 한다")
    void emptyPageSurvivesRoundTrip() throws Exception {
        JsonMapper mapper = cacheMapper();
        // size 가 0 이면 PageRequest.of 가 IllegalArgumentException 을 던지므로 보정 로직이 필요하다.
        // [JA] size が 0 だと PageRequest.of が IllegalArgumentException を投げるので補正ロジックが必要である。
        Page<String> original = new PageImpl<>(List.of(), PageRequest.of(0, 20), 0);

        Object restored = mapper.readValue(mapper.writeValueAsString(original), Object.class);

        assertThat(restored).isInstanceOf(Page.class);
        assertThat(((Page<?>) restored).getContent()).isEmpty();
        assertThat(((Page<?>) restored).getTotalElements()).isZero();
    }

    @Test
    @DisplayName("두 번째 페이지의 번호와 총 개수가 보존되어야 한다")
    void pagingMetadataSurvivesRoundTrip() throws Exception {
        JsonMapper mapper = cacheMapper();
        Page<String> original = new PageImpl<>(List.of("x"), PageRequest.of(2, 10), 25);

        @SuppressWarnings("unchecked")
        Page<String> restored = (Page<String>) mapper.readValue(
                mapper.writeValueAsString(original), Object.class);

        assertThat(restored.getNumber()).isEqualTo(2);
        assertThat(restored.getSize()).isEqualTo(10);
        // PageImpl 은 마지막 페이지에서 total 을 offset+content 크기로 보정한다(여기선 21).
        // 왕복 테스트이므로 입력값이 아니라 **원본이 실제로 보고하는 값**과 비교해야 한다.
        // [JA] PageImpl は最後のページで total を offset+content のサイズに補正する(ここでは 21)。
        //      往復テストなので、入力値ではなく**元のオブジェクトが実際に報告する値**と比べなければならない。
        assertThat(restored.getTotalElements()).isEqualTo(original.getTotalElements());
    }

    /** 트리 노드를 만들 때마다 센다 — 예전 역직렬화기는 페이지 전체를 readTree 로 트리로 만들었다. */
    // [JA] ツリーノードを作るたびに数える — 以前のデシリアライザはページ全体を readTree でツリーにしていた。
    static final class CountingNodeFactory extends JsonNodeFactory {
        final AtomicInteger made = new AtomicInteger();

        @Override
        public ObjectNode objectNode() {
            made.incrementAndGet();
            return super.objectNode();
        }

        @Override
        public ArrayNode arrayNode() {
            made.incrementAndGet();
            return super.arrayNode();
        }
    }

    private static SearchResultDto searchResult(int products) {
        List<ProductDto> list = new ArrayList<>();
        for (int i = 0; i < products; i++) {
            ProductSizeDto size = ProductSizeDto.builder().id("z" + i).size("M").skuCode("FAS-" + i + "-M").quantity(3).price(new BigDecimal("9.90")).build();
            ProductSkuDto sku = ProductSkuDto.builder().id("k" + i).sku("FAS-" + i).discount(5).images(new ArrayList<>(List.of("a.jpg", "b.jpg")))
                    .color(ProductColorDto.builder().id("1").color("#fff").build()).sizes(new ArrayList<>(List.of(size))).build();
            list.add(ProductDto.builder().id("" + i).name("셔츠 " + i).slug("shirt-" + i).skus(new ArrayList<>(List.of(sku))).build());
        }
        return SearchResultDto.builder().product(new PageImpl<>(list, PageRequest.of(1, 20), 45))
                .colors(new ArrayList<>(List.of("red"))).totalProducts(45).build();
    }

    @Test
    @DisplayName("🔴 Page 를 트리 없이 한 번에 읽는다 — 예전에는 상품 목록 전체를 트리로 만든 뒤 다시 읽었다(docs/83 §5)")
    void readsPageWithoutBuildingATree() {
        CountingNodeFactory nodes = new CountingNodeFactory();
        JsonMapper mapper = RedisCacheConfig.cacheValueMapper(JsonMapper.builder().nodeFactory(nodes));
        byte[] stored = mapper.writeValueAsBytes(searchResult(20));

        Object restored = mapper.readValue(stored, Object.class);

        assertThat(((SearchResultDto) restored).getProduct().getContent()).hasSize(20);
        assertThat(nodes.made).as("트리 노드를 만들지 않는다").hasValue(0);
    }

    @Test
    @DisplayName("읽은 값이 Jackson 2 판 역직렬화기와 같다 — 상품 · 쪽 번호 · 크기 · 총 개수(옛 파드가 쓴 캐시를 그대로 읽는다)")
    void sameValuesAsJackson2Reader() throws Exception {
        JsonMapper now = cacheMapper();
        com.fasterxml.jackson.databind.ObjectMapper old = Jackson2EraCache.cacheMapper(new com.fasterxml.jackson.databind.ObjectMapper());

        // 원소가 Long 인 Page 는 넣지 않는다 — 허용 목록이 java.lang.Long 을 거절한다(두 판 모두 · 캐시가 담는 값에는 없다)
        // [JA] 要素が Long の Page は入れない — 許可リストが java.lang.Long を拒否する(両方の版 · キャッシュが持つ値には無い)
        for (Object value : List.<Object>of(searchResult(20), searchResult(0),
                new PageImpl<>(List.of("a", "b"), PageRequest.of(0, 5), 2), new PageImpl<>(new ArrayList<>(List.of(new BigDecimal("3.50"), new BigDecimal("4"))), PageRequest.of(3, 2), 99))) {
            // 옛 파드가 쓴 바이트를 두 판이 읽는다 — Page 의 프로퍼티(pageable · sort …)까지 든 모양이다
            // [JA] 古い Pod が書いたバイト列を二つの版が読む — Page のプロパティ(pageable · sort …)まで入った形
            byte[] stored = old.writeValueAsBytes(value);
            Object byOld = old.readValue(stored, Object.class);
            Object byNow = now.readValue(stored, Object.class);
            assertThat(byNow).hasSameClassAs(byOld);
            assertThat(old.writeValueAsString(byNow)).as(value.getClass().getSimpleName()).isEqualTo(old.writeValueAsString(byOld));
            // 새 파드가 쓴 Page 를 옛 파드가 읽는다(되돌림)
            // [JA] 新しい Pod が書いた Page を古い Pod が読む(ロールバック)
            Object back = old.readValue(now.writeValueAsBytes(value), Object.class);
            assertThat(old.writeValueAsString(back)).as("되돌림 — %s", value.getClass().getSimpleName()).isEqualTo(old.writeValueAsString(byOld));
        }
    }

    @Test
    @DisplayName("쓰는 Page 의 내용은 Jackson 2 때와 같다 — 같은 프로퍼티 · 같은 값(순서는 JVM 의 리플렉션 순서라 견주지 않는다)")
    void writesTheSamePageContent() throws Exception {
        Object value = searchResult(2);
        com.fasterxml.jackson.databind.ObjectMapper old = Jackson2EraCache.cacheMapper(new com.fasterxml.jackson.databind.ObjectMapper());
        JsonMapper plain = JsonMapper.builder().build();

        assertThat(plain.readTree(cacheMapper().writeValueAsString(value))).isEqualTo(plain.readTree(old.writeValueAsString(value)));
    }
}
