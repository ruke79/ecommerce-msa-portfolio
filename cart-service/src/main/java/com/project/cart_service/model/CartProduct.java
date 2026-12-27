package com.project.cart_service.model;

import java.math.BigDecimal;

import com.fasterxml.jackson.annotation.JsonBackReference;

import io.hypersistence.utils.hibernate.id.Tsid;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.AccessLevel;

@Builder
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
@Getter
@Setter
@Entity
@Table(name="cart_product", schema = "cart",              
      indexes = {
        // 줄은 늘 장바구니로 읽는다(V8). 예전 (_uid, name, size, style) 인덱스는 그 열로 찾는 질의가 없어 V9 가 지웠다.
        // [JA] 行は常にカートで読む(V8)。以前の (_uid, name, size, style) インデックスは使うクエリがなく V9 で消した。
        @Index(columnList = "cart_id", name = "idx_cart_product_cart") }
      )
public class CartProduct extends BaseEntity {

    @Id @Tsid
    @Column(name = "cartproduct_id")
    private Long cartproductId;

    // 이름을 적어 둔다 — Jackson 3 은 밑줄로 시작하는 필드에서 속성 이름을 다르게 뽑아 "_uid" 가 응답에서 사라진다(docs/104 §2-3).
    // [JA] 名前を明記する — Jackson 3 は下線で始まるフィールドの名前の導き方が違い、"_uid" が応答から消える。
    @com.fasterxml.jackson.annotation.JsonProperty("_uid")
    private String _uid;

    private String name;

    private String image;

    private String size;

    /**
     * 이 줄의 SKU — 사이즈 한 줄의 재고 단위 코드(catalog V17). 식별자가 아니라 기록이다: 줄은 여전히
     * (상품, 색상, 사이즈 이름)으로 찾는다. 담을 때 catalog 가 준 값을 적고, 주문 품목이 그대로 가져간다(V4).
     *
     * <p>[JA] この行の SKU — サイズ 1 行の在庫単位コード(catalog V17)。識別子ではなく記録である: 行は依然として
     *      (商品, 色, サイズ名)で探す。追加時に catalog がくれた値を書き、注文品目がそのまま持っていく(V4)。
     */
    @Column(name = "sku_code", length = 96)
    private String skuCode;

    private int style;

    private int qty;

    private Long productId;

    private Long colorId;

    @JsonBackReference
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "cart_id", nullable = true)
    private Cart cart;

    private BigDecimal price;    

    private BigDecimal shipping;    

    /**
     * 체크아웃에 고른 줄인가 — 주문(/checkout)은 고른 줄로만 만든다. 체크아웃이 줄을 지우지 않고 이 표시만 바꾼다(V3).
     *
     * <p>[JA] チェックアウトで選んだ行か — 注文(/checkout)は選んだ行だけで作る。チェックアウトは行を消さずにこの印だけを変える(V3)。
     */
    @Builder.Default
    @Column(nullable = false)
    private boolean selected = true;
    
}
