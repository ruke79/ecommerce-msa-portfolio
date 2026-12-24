package com.project.catalog_service.model;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.hibernate.annotations.BatchSize;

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
import jakarta.persistence.ManyToMany;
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


@Entity
@Getter
@Setter
@SuperBuilder // @Builder 대신 @SuperBuilder 사용 [JA] @Builder の代わりに @SuperBuilder を使う
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name="product",  schema="product",
       indexes = {
        @Index(columnList = "name, brand, slug, category_id", name = "idx_product") })
// 삭제된 상품은 **모든 JPA 조회에서** 자동으로 빠진다 — frontpage·페이지네이션·검색·
// slug 상세까지 수십 개의 파생 쿼리를 하나씩 고치는 대신 여기 한 줄로 막는다.
// 대가: DELETED 행은 JPA 로 읽을 수 없어 애플리케이션에서 복구가 불가능하다(의도 —
// V8 마이그레이션 주석 참조. 복구는 SQL 로만 한다).
// [JA] 削除された商品はすべての JPA 照会から自動的に除外される — frontpage・ページネーション・検索・slug 詳細まで、
//      数十の派生クエリを一つずつ直す代わりにここ一行で塞ぐ。
//      代償: DELETED 行は JPA で読めないため、アプリケーションからは復旧できない(意図的 — V8 マイグレーションのコメント参照。復旧は SQL でのみ行う)。
@org.hibernate.annotations.SQLRestriction("status <> 'DELETED'")
// 합성 상품(docs/133 §5-4)은 **질의로 읽는 모든 곳에서** 빠진다 — 목록 · 검색 · slug 상세 · findAllById. 늘 켜진 필터라 새 목록
// 질의도 따로 손대지 않고 숨긴다. id 로 하나를 읽는 것(findById — 상세 · 재고 · 관리)은 그대로 읽는다(applyToLoadByKey 기본값).
// 네이티브 질의에는 걸리지 않는다 — 그쪽은 synthetic = false 를 직접 쓴다(가드 SyntheticProductGuardTest).
// [JA] 合成商品はクエリで読むすべての場所から外れる(常時有効のフィルター)。id で一件読む findById はそのまま読める。
//      ネイティブクエリには効かないので、そちらは synthetic = false を直接書く。
@org.hibernate.annotations.FilterDef(name = Product.REAL_ONLY_FILTER, defaultCondition = "synthetic = false", autoEnabled = true)
@org.hibernate.annotations.Filter(name = Product.REAL_ONLY_FILTER)
public class Product extends BaseEntity {

    public static final String REAL_ONLY_FILTER = "realProductsOnly";

    

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)  
    @Column(name = "product_id")
    private Long productId;

    private String name;

    /**
     * 이름의 한국어 · 일본어 별칭(catalog V27, docs/105 §16) — 이름 검색({@code SearchService.nameMatchesAnyLocale}) · 자동완성 사전만 쓴다.
     * 응답에는 내지 않는다(화면은 지금처럼 {@link #name}). 채우기는 ops/69 names. [JA] 名前の韓国語 · 日本語の別名 — 検索だけが使い、応答には出さない。
     */
    @JsonIgnore
    @Column(name = "name_ko")
    private String nameKo;

    @JsonIgnore
    @Column(name = "name_ja")
    private String nameJa;

    /**
     * 이름 · 별칭의 2글자 조각(catalog V29) — DB 트리거가 채운다(읽기 전용). 이름 검색만 쓴다({@code catalog.search.name-ngrams}).
     * [JA] 名前 · 別名の 2 文字断片 — DB トリガーが埋める(読み取り専用)。名前検索だけが使う。
     */
    @JsonIgnore
    @Column(name = "name_ngrams", insertable = false, updatable = false)
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.ARRAY)
    private String[] nameNgrams;

    /**
     * 필터 키(catalog V31 — 'c:색상' · 's:사이즈' · 'cs:색상|사이즈') — DB 트리거가 채운다(읽기 전용). 필터 검색만 쓴다({@code catalog.search.filter-keys}).
     * [JA] フィルターキー — DB トリガーが埋める(読み取り専用)。フィルター検索だけが使う。
     */
    @JsonIgnore
    @Column(name = "filter_keys", insertable = false, updatable = false)
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.ARRAY)
    private String[] filterKeys;

    /**
     * 화면 가격 범위(catalog V34 — 사이즈 줄마다 정가 × (100 − 상시 할인) / 100 의 최저 · 최고, 기획전은 빼고) — DB 트리거가 채운다(읽기 전용).
     * 가격 필터 검색만 쓴다({@code catalog.search.price-range}).
     * [JA] 表示価格の範囲(企画展を除く最低 · 最高) — DB トリガーが埋める(読み取り専用)。価格フィルター検索だけが使う。
     */
    @JsonIgnore
    @Column(name = "min_price", insertable = false, updatable = false)
    private java.math.BigDecimal minPrice;

    @JsonIgnore
    @Column(name = "max_price", insertable = false, updatable = false)
    private java.math.BigDecimal maxPrice;

    @Column(length = 1000)
    private String description;

    private String brand;

    private String slug;


    @JsonBackReference // Category로의 순환 참조를 끊습니다. [JA] Category への循環参照を断つ。
    @ManyToOne(fetch=FetchType.LAZY)
    @JoinColumn(name="category_id", referencedColumnName = "category_id", nullable=false)
    private Category category;    

    // ⚠️ 배치 페치 — 이 네 컬렉션은 모두 LAZY 이고 ProductMapper.toDto 가 **넷 다** 순회한다.
    // 배치 페치가 없으면 상품 N건 조회가 1 + 4N 쿼리가 된다(20건이면 81번).
    // ProductQueryCountTest 가 선언과 실제 쿼리 수를 함께 검증한다(docs/19 §2).
    // [JA] ⚠️ バッチフェッチ — この四つのコレクションはすべて LAZY で、ProductMapper.toDto が四つすべてを走査する。
    //      バッチフェッチがないと商品 N 件の照会が 1 + 4N クエリになる(20 件なら 81 回)。
    //      以前は @BatchSize がコメントアウトされたまま残っていた — 問題を知りながら有効にしなかった痕跡だ。
    //      ProductQueryCountTest が宣言と実際のクエリ数を一緒に検証する(docs/19 §2)。
    @BatchSize(size = 20)
    @Builder.Default 
    @JsonManagedReference
    @OneToMany(mappedBy="product", fetch = FetchType.LAZY, 
    cascade = CascadeType.PERSIST, targetEntity = ProductSubcategory.class, orphanRemoval = true)    
    private List<ProductSubcategory> subcategories = new ArrayList<>();   

    @Builder.Default
    @BatchSize(size = 20)
    @JsonManagedReference // ProductDetails로의 순환 참조를 관리합니다. [JA] ProductDetails への循環参照を管理する。
    @OneToMany(mappedBy="product", fetch = FetchType.LAZY,
    cascade = CascadeType.PERSIST,targetEntity = ProductDetails.class, orphanRemoval = true)
    private Set<ProductDetails> details = new java.util.HashSet<>();

    // cascade 에 PERSIST 가 있어야 새 상품을 persist 할 때 Q&A 도 저장된다(MERGE 뿐이면 <b>조용히 빠진다</b> — details 와 같다).
    // [JA] cascade に PERSIST がないと新商品の persist 時に Q&A が保存されない(MERGE だけだと黙って抜ける — details と同じ)。
    @Builder.Default
    @BatchSize(size = 20)
    @JsonManagedReference // ProductQA로의 순환 참조를 관리합니다. [JA] ProductQA への循環参照を管理する。
    @OneToMany(mappedBy="product", fetch = FetchType.LAZY,
    cascade = {CascadeType.PERSIST, CascadeType.MERGE}, targetEntity = ProductQA.class, orphanRemoval = true)
    private Set<ProductQA> questions = new java.util.HashSet<>();

    @BatchSize(size = 20)
    @JsonManagedReference // ProductColorAttribute로의 순환 참조를 관리합니다. [JA] ProductColorAttribute への循環参照を管理する。
    @OneToMany(mappedBy="product", fetch = FetchType.LAZY,
            cascade = CascadeType.PERSIST,targetEntity = ProductSku.class, orphanRemoval = true)
    // 순서를 정한다 — 스타일(색상)은 인덱스로 주고받는다(?style=1, 장바구니의 style). 순서 없는 Set 이면 같은 인덱스가 상품
    // 화면(캐시된 DTO)과 장바구니 담기(새로 읽은 엔티티)에서 다른 SKU 를 가리킬 수 있다. @OrderBy 면 Hibernate 가 순서를
    // 지키는 Set 을 쓴다.
    // [JA] 順序を決める — スタイル(色)はインデックスでやり取りする(?style=1、カートの style)。順序のない Set だと、同じインデックスが商品画面(キャッシュされた DTO)と
    //      カート追加(新たに読んだエンティティ)で別の SKU を指しうる。@OrderBy なら Hibernate は順序を保つ Set を使う。
    @jakarta.persistence.OrderBy("skuproductId ASC")
    @Builder.Default
    private Set<ProductSku> skus = new java.util.LinkedHashSet<>();

    /**
     * 상세를 <b>바꿔 넣는다</b> — 컬렉션 객체는 그대로 두고 내용만(orphanRemoval 이 빠진 행을 지운다).
     *
     * <p>{@code setDetails(new HashSet<>())} 로 컬렉션을 통째로 갈아 끼우면 이미 저장된 상품(변형 추가 · 대량 적재의
     * 부모)에서 Hibernate 가 "orphan deletion 컬렉션이 더 이상 참조되지 않는다" 로 flush 를 거절한다.
     */
    // [JA] 詳細を入れ替える — コレクション自体はそのままで中身だけ。丸ごと差し替えると保存済みの商品では flush が拒否される。
    public void replaceDetails(java.util.Collection<ProductDetails> next) {
        if (details == null) {
            details = new java.util.HashSet<>();
        }
        details.clear();
        details.addAll(next);
    }

    /** {@link #replaceDetails} 와 같다 — Q&A. */
    // [JA] replaceDetails と同じ — Q&A。
    public void replaceQuestions(java.util.Collection<ProductQA> next) {
        if (questions == null) {
            questions = new java.util.HashSet<>();
        }
        questions.clear();
        questions.addAll(next);
    }

    @Builder.Default 
    private String refundPolicy = "30 days";

    /**
     * ACTIVE · SOLD_OUT · DELETED (V8). 문자열로 두는 이유: 값 집합이 DB CHECK 와
     * 프론트엔드에도 있어, enum 을 셋이 공유할 방법이 없다 — 한 곳(마이그레이션)을
     * 정본으로 두고 나머지는 문자열을 따른다.
     * <p>[JA] ACTIVE · SOLD_OUT · DELETED(V8)。文字列にする理由: 値の集合が DB の CHECK とフロントエンドにもあり、enum を三者で共有する方法がない —
     * 一か所(マイグレーション)を正本とし、残りは文字列に従う。
     */
    @Builder.Default
    @Column(length = 20, nullable = false)
    private String status = "ACTIVE";

    @Builder.Default 
    private float rating = 0F;

    /**
     * 합성 상품(V36, docs/133 §5-4) — 매일 합성 고객 여정만 산다. 목록 · 검색에 나오지 않고 진짜 손님은 살 수 없다.
     * 값은 관리 경로({@code ProductService.markSynthetic})로만 바뀐다.
     * [JA] 合成商品 — 合成顧客だけが買える。一覧 · 検索に出ず、本物の顧客は買えない。
     */
    @Builder.Default
    @Column(nullable = false)
    private boolean synthetic = false;

    private BigDecimal shipping;
}
