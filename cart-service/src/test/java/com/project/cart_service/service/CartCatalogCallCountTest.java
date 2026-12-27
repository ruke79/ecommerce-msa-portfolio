package com.project.cart_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import tools.jackson.databind.json.JsonMapper;
import com.project.cart_service.client.CatalogServiceClient;
import com.project.cart_service.model.Cart;
import com.project.cart_service.model.CartProduct;
import com.project.cart_service.repository.jpa.CartProductRepository;
import com.project.cart_service.repository.jpa.CartRepository;
import com.project.common.dto.CartDto;
import com.project.common.dto.ProductColorDto;
import com.project.common.dto.ProductDto;
import com.project.common.dto.ProductInfoDto;
import com.project.common.dto.ProductSizeDto;
import com.project.common.dto.ProductSkuDto;
import com.project.common.dto.cart.request.CartRequest;

/**
 * 한 번의 구매(담기 → 체크아웃 저장 → 체크아웃 → 주문이 읽는 체크아웃)에서 cart 가 catalog 를 몇 번 부르는지.
 *
 * <p>🐛 2026-11-24 실습(주문 천장, docs/91 §4-1-1): 초당 50 주문에서 catalog CPU 85 ~ 91% 로 멈췄다 — 주문 한 번에 cart 가
 * catalog 를 7번 불렀고, 그중 둘은 같은 요청에서 이미 받은 것을 다시 물었다: 담기 응답이 방금 받은 상품을 다시(/api/products/info),
 * 체크아웃이 가격 확인에 받은 상품 정보의 SKU 색상을 두고 색상을 따로(/api/colors/info). 이제 5번.
 *
 * <p>[JA] 一回の購入で cart が catalog を呼ぶ回数。以前は 7 回で、二つは同じリクエストで既に受けたものの再問い合わせだった。今は 5 回。
 */
@DisplayName("cart-service — 한 번의 구매에서 catalog 호출 수")
class CartCatalogCallCountTest {

    private CartRepository cartRepository;
    private CatalogServiceClient catalog;
    private CartService service;
    private final Cart[] stored = new Cart[1];
    private final Map<String, Object> cache = new HashMap<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        TransactionSynchronizationManager.initSynchronization();
        cartRepository = mock(CartRepository.class);
        catalog = mock(CatalogServiceClient.class);
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ValueOperations<String, Object> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(any())).thenAnswer(i -> cache.get(i.<String>getArgument(0)));
        doAnswer(i -> cache.put(i.getArgument(0), i.getArgument(1))).when(ops).set(any(), any(), any(java.time.Duration.class));
        when(redis.delete(any(String.class))).thenAnswer(i -> cache.remove(i.<String>getArgument(0)) != null);
        service = new CartService(cartRepository, mock(CartProductRepository.class), catalog, com.project.common.json.PlainJson.MAPPER, redis);

        when(cartRepository.findByUserId(7L)).thenAnswer(i -> Optional.ofNullable(stored[0]));
        when(cartRepository.save(any(Cart.class))).thenAnswer(i -> stored[0] = i.getArgument(0));
        when(cartRepository.insertIfAbsent(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(i -> {
                    if (stored[0] != null) {
                        return 0;
                    }
                    stored[0] = new Cart(i.getArgument(1));
                    return 1;
                });

        // 상품 1 — 검정(5) 한 스타일, 사이즈 270
        // [JA] 商品 1 — 黒(5) 一スタイル、サイズ 270
        when(catalog.getProductsInfo(anyList())).thenAnswer(i -> ResponseEntity.ok(List.of(ProductDto.builder()
                .id("1").name("러닝화").shipping("0")
                .skus(List.of(ProductSkuDto.builder().sku("RUN-BLK").discount(0).images(List.of("img"))
                        .color(ProductColorDto.builder().id("5").color("검정").colorImage("blk.png").build())
                        .sizes(List.of(ProductSizeDto.builder().size("270").skuCode("RUN-BLK-270").price(new BigDecimal("100")).build()))
                        .build()))
                .build())));
        when(catalog.getColorsInfo(anyList())).thenAnswer(i -> ResponseEntity.ok(List.of(
                ProductColorDto.builder().id("9").color("옛 색상").colorImage("old.png").build())));
        when(catalog.getCartProductsInfo(anyList())).thenAnswer(i -> ResponseEntity.ok(Map.of(
                "1:0:0", ProductInfoDto.builder().id("1").name("러닝화").size("270").build())));
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.clearSynchronization();
    }

    /** 목 저장소는 TSID 를 매기지 않는다 — 저장된 줄처럼 id 를 붙이고, 커밋 뒤 동기화(캐시 지우기)를 돌린다. [JA] モックのリポジトリは TSID を付けない — 保存された行のように id を付け、コミット後の同期(キャッシュ削除)を回す。 */
    private void commit() {
        long id = 100;
        for (CartProduct line : stored[0].getCartProducts()) {
            if (line.getCartproductId() == null) {
                ReflectionTestUtils.setField(line, "cartproductId", id++);
            }
        }
        TransactionSynchronizationUtils.triggerAfterCommit();
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.initSynchronization();
    }

    private static ProductInfoDto item() {
        return ProductInfoDto.builder().id("1").style(0).size("270").qty(1)
                .color(ProductColorDto.builder().id("5").build()).build();
    }

    /** 체크아웃 저장의 본문 — 생성자가 protected 라 목으로(CartServerAuthoritativeTest 와 같다). [JA] チェックアウト保存の本文 — コンストラクタが protected なのでモックで(CartServerAuthoritativeTest と同じ)。 */
    private static CartRequest saveRequest() {
        CartRequest request = mock(CartRequest.class);
        when(request.getProducts()).thenReturn(List.of(item()));
        return request;
    }

    @Test
    @DisplayName("🔴 담기 — 상품 정보는 한 번(응답은 방금 받은 것을 쓴다) + 줄 정보 한 번")
    void putItemAsksProductOnce() {
        List<ProductInfoDto> cart = service.putItem(7L, item());

        assertThat(cart).hasSize(1);
        verify(catalog, times(1)).getProductsInfo(anyList());
        verify(catalog, times(1)).getCartProductsInfo(anyList());
    }

    @Test
    @DisplayName("🔴 체크아웃(저장 뒤 캐시 없음) — 상품 정보 한 번, 색상은 그 SKU 에서(색상 조회 0) · 이름 · 이미지까지 같다")
    void checkoutTakesColorFromProduct() {
        service.putItem(7L, item());
        commit();
        service.saveCart(saveRequest(), 7L);
        commit();
        org.mockito.Mockito.clearInvocations(catalog);

        CartDto dto = service.getCartForCheckout(7L);

        verify(catalog, times(1)).getProductsInfo(anyList());
        verify(catalog, never()).getColorsInfo(anyList());
        assertThat(dto.getProducts()).singleElement().satisfies(p -> {
            assertThat(p.getColor().getId()).isEqualTo("5");
            assertThat(p.getColor().getColor()).isEqualTo("검정");
            assertThat(p.getColor().getColorImage()).isEqualTo("blk.png");
            assertThat(p.getSkuCode()).isEqualTo("RUN-BLK-270");
        });
    }

    @Test
    @DisplayName("한 번의 구매 전체 — catalog 5번(담기 2 · 저장 1 · 체크아웃 1 · 주문의 체크아웃 1, 색상 0)")
    void onePurchase() {
        service.putItem(7L, item());
        commit();
        service.saveCart(saveRequest(), 7L);
        commit();
        service.getCartForCheckout(7L);   // 화면의 체크아웃 [JA] 画面のチェックアウト
        commit();
        service.getCartForCheckout(7L);   // order-service 의 주문 생성이 읽는다 [JA] order-service の注文作成が読む

        verify(catalog, times(4)).getProductsInfo(anyList());
        verify(catalog, times(1)).getCartProductsInfo(anyList());
        verify(catalog, never()).getColorsInfo(anyList());
    }

    @Test
    @DisplayName("상품의 SKU 에 없는 색상(그 스타일이 빠진 줄)은 예전처럼 색상 조회로 채운다")
    void colorMissingFromProductFallsBack() {
        Cart cart = new Cart(7L);
        cart.setCartProducts(new java.util.ArrayList<>(List.of(CartProduct.builder().cartproductId(11L).productId(1L).colorId(9L)
                .size("270").skuCode("OLD-270").price(new BigDecimal("100")).shipping(BigDecimal.ZERO).qty(1).build())));
        stored[0] = cart;

        CartDto dto = service.getCartForCheckout(7L);

        verify(catalog, times(1)).getColorsInfo(List.of(9L));
        assertThat(dto.getProducts()).singleElement()
                .satisfies(p -> assertThat(p.getColor().getColor()).isEqualTo("옛 색상"));
    }
}
