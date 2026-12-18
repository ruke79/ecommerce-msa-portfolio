package com.project.catalog_service.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonBackReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonManagedReference;

import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Lob;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

@Getter
@Setter
@Entity
@SuperBuilder // @Builder 대신 @SuperBuilder 사용 [JA] @Builder の代わりに @SuperBuilder を使う
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name="product_sku",  schema="product",
       indexes = {
        @Index(columnList = "sku, sold", name = "idx_product_sku"),
        // color_id 는 @ManyToOne 이라 UNIQUE 제약이 없으므로 인덱스를 명시해야 한다 — PostgreSQL 은
        // FK 컬럼에 인덱스를 자동으로 만들지 않는다. 신규 스키마는 여기서, 기존 스키마는 V4 에서.
        // [JA] color_id は、以前 @OneToOne が作っていた UNIQUE 制約がインデックスの役割を兼ねていた。
        //      @ManyToOne に直すとその制約が消えるのでインデックスを明示する必要がある — PostgreSQL は FK カラムにインデックスを自動では作らない。
        //      新規スキーマはここで、既存スキーマは V4 で。
        @Index(columnList = "color_id", name = "idx_product_sku_color_id") })
public class ProductSku extends BaseEntity {

    

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "skuproduct_id")
    private Long skuproductId;

    private String sku;

    
    @Column(length = 256)
    private List<String> images;

    @Builder.Default 
    private int discount = 0;

    @Builder.Default 
    private int sold = 0;

    @JsonManagedReference // ProductSize로의 순환 참조를 관리합니다. [JA] ProductSize への循環参照を管理する。
    @OneToMany(mappedBy="sku", fetch = FetchType.LAZY,
            cascade = CascadeType.PERSIST,targetEntity = ProductSize.class)
    // ES 색인 쿼리(ElasticsearchBatchConfig.productReader)가 bag 두 개를 동시에 JOIN FETCH 할 수
    // 없어 이 컬렉션은 패치 대상에서 뺐다. N+1 을 피하려면 배치 로딩이 필요하다(docs/16 B-26).
    // [JA] ES インデックスのクエリ(ElasticsearchBatchConfig.productReader)が bag 二つを同時に JOIN FETCH できないため、
    //      このコレクションはフェッチ対象から外した。N+1 を避けるにはバッチロードが必要だ(docs/16 B-26)。
    @org.hibernate.annotations.BatchSize(size = 100)
    // 순서를 정한다 — 화면·장바구니·catalog 가 사이즈를 **인덱스**로 주고받는다(?size=1). 순서가 없으면 DB 가 돌려주는 대로라
    // 같은 인덱스가 경로마다 다른 행을 가리킬 수 있다. 같은 이름의 사이즈가 여럿이면(사이즈 없는 상품의 빈 이름) "첫 행" 도
    // 이 순서다(ProductSizeRepository.findFirst…).
    // [JA] 順序を決める — 画面・カート・catalog はサイズをインデックスでやり取りする(?size=1)。順序がなければ DB が返すままなので、
    //      同じインデックスが経路ごとに別の行を指しうる。同じ名前のサイズが複数あれば(サイズのない商品の空の名前)「最初の行」もこの順序だ
    //      (ProductSizeRepository.findFirst…)。
    @jakarta.persistence.OrderBy("sizeId ASC")
    @Builder.Default
    private List<ProductSize> sizes = new ArrayList<>();

    // ⚠️ @OneToOne 으로 바꾸지 않는다. JPA 규약상 @OneToOne 의 소유측 FK 에는 **UNIQUE 제약**이
    // 붙으므로, 색상 행 하나를 오직 한 SKU 만 참조할 수 있게 된다. 그러면:
    //   · 카탈로그 전체의 SKU 수가 **색상 행 수로 상한**이 걸린다.
    //   · 색상 필터 패싯이 무의미해진다 — 색상 1개당 상품이 정확히 1개뿐이다.
    // 색상은 여러 SKU 가 함께 쓰는 **공유 어휘**다:
    //   · ProductSkuRepository.findColorsByCategoryId 가 select DISTINCT b.color (공유 전제)
    //   · ProductColorRepository.findByColor → Optional (색상명이 행을 식별)
    //   · frontend/ColorsFilter.jsx 가 색상 필터 패싯
    // 그래서 @ManyToOne 이다(docs/19 §5.1, V4 마이그레이션).
    // [JA] ⚠️ @OneToOne に変えない。JPA 規約上 @OneToOne の所有側 FK には UNIQUE 制約が付き、色行一つを一 SKU しか参照できなくなる —
    //     カタログ全体の SKU 数が色行数で頭打ちになり、色フィルタのファセットが無意味になる。色は複数 SKU が共有する語彙
    //     (findColorsByCategoryId の DISTINCT・findByColor → Optional・ColorsFilter.jsx)なので @ManyToOne(docs/19 §5.1、V4 マイグレーション)。
    @ManyToOne(fetch=FetchType.LAZY, cascade=CascadeType.PERSIST, targetEntity=ProductColor.class)
    @JoinColumn(name="color_id", referencedColumnName = "color_id", nullable = true)
    private ProductColor color;


    @JsonBackReference // Product로의 순환 참조를 끊습니다. [JA] Product への循環参照を断つ。
    @ManyToOne(fetch=FetchType.LAZY)
    @JoinColumn(name="product_id", referencedColumnName = "product_id", nullable=false)
    private Product product;

    /**
     * 같음은 <b>id</b> 로만 — 이 엔티티는 {@code Product.skus}(Set) 의 원소다.
     *
     * <p>감사 필드 · version 으로 비교하면 재고가 바뀔 때마다 hashCode 가 달라지고, HashSet 의 순서가 로드마다 달라진다 — 그런데 화면과
     * 장바구니는 SKU 를 <b>인덱스</b>(?style=1)로 주고받는다. 감사 필드가 같은 두 SKU 는 아예 하나로 합쳐질 수도 있다.
     * hashCode 는 상수다 — 저장 전(id 없음)과 후에 바뀌면 Set 이 원소를 잃는다.
     *
     * <p>[JA] 等価性は id だけで — このエンティティは Product.skus(Set)の要素である。
     * 🐛 以前は宣言がなく、BaseEntity の @Data が作った equals/hashCode(監査フィールド・version)を継承していた。在庫が変わると version・updatedAt が
     * 変わって hashCode が変わり、HashSet の順序がロードごとに変わった — ところが画面とカートは SKU をインデックス(?style=1)でやり取りする。
     * 監査フィールドが同じ二つの SKU はそもそも一つに合わさることもありえた。hashCode は定数 — 保存前(id なし)と後で変わると Set が要素を失う。
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ProductSku other)) {
            return false;
        }
        return skuproductId != null && skuproductId.equals(other.getSkuproductId());
    }

    @Override
    public int hashCode() {
        return ProductSku.class.hashCode();
    }

}
