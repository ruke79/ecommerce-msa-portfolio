package com.project.common.dto.catalog.request;

import java.io.Serializable;
import java.math.BigDecimal;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

@ToString
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED) 
public class SearchParamsRequest implements Serializable{

    private String search;

    /**
     * 검색어는 받을 때 NFKC 로 맞춘다 — 전각 `ＴＳＨＩＲＴ` · 반각 `ｼｬﾂ` 가 `TSHIRT` · `シャツ` 와 같은 검색이 된다(캐시 키 · ES · DB 모두).
     * 상품 이름 쪽은 DB 의 {@code product.search_key}(catalog V23)가 같은 NFKC 로 비교한다.
     * [JA] 検索語は受け取り時に NFKC で揃える — 全角 · 半角カナが同じ検索になる(キャッシュキー · ES · DB すべて)。
     */
    public void setSearch(String search) {
        this.search = com.project.common.text.Nfkc.searchKey(search);
    }

    private String category;

    /**
     * 하위 카테고리 id.
     *
     * <p>화면이 그리는 하위 카테고리 목록(서버가 {@code subCategories} 를 함께 내려 준다)을 누르면
     * URL 파라미터를 거쳐 이 필드로 온다.
     *
     * <p>{@code category} 와 <b>함께</b> 쓸 수 있다(AND). 상위를 고르고 그 안에서 좁히는
     * 것이 화면의 모양이기 때문이다.
     *
     * <p>[JA] サブカテゴリ id。
     * 🐛 このフィールドが<b>なかった</b>: 画面にはサブカテゴリ一覧が<b>描かれていた</b>(サーバーが {@code subCategories} を一緒に返す)。ところがその項目には
     * {@code onClick} がなく — 唯一のハンドラーがコメントアウトされていた — URL パラメータも、このフィールドも、検索条件もなかった。つまり<b>一覧だけあって
     * 機能はどこにもなかった。</b>押しても何の反応もなかった理由である。
     * {@code category} と<b>一緒に</b>使える(AND)。上位を選んでその中で絞り込むのが画面の形だからである。
     */
    private String subCategory;

    private String style;

    private String size;

    private String color;

    /**
     * 색 계열 이름({@code Red|Blue} — Red · Orange · Yellow · Green · Blue · Purple · Pink · Brown · Black · White · Gray). 상품의 색은 hex 라
     * 이름으로는 찾을 수 없어, 서버가 그 계열의 hex 들로 펼친다. {@code color} 와 함께면 둘 중 하나에 맞는 상품.
     * [JA] 色の系統の名前。商品の色は hex なので、サーバーがその系統の hex に広げる。color と一緒ならどちらかに合う商品。
     */
    private String colorFamily;

    /** 펼친 색 값(소문자) — 요청으로 받지 않는다(이름이 set · get 이 아니다). 캐시 키(toString)에도 넣지 않는다. [JA] 広げた色の値(小文字) — リクエストでは受け取らない。キャッシュのキー(toString)にも入れない。 */
    @lombok.Getter(AccessLevel.NONE)
    @lombok.Setter(AccessLevel.NONE)
    @ToString.Exclude
    private java.util.List<String> familyColors;

    public void expandColorFamily(java.util.List<String> colors) {
        this.familyColors = java.util.List.copyOf(colors);
    }

    /** 아직 펼치지 않았으면 null. [JA] まだ広げていなければ null。 */
    public java.util.List<String> familyColors() {
        return familyColors;
    }

    private String brand;

    private String material;

    private String gender;

    private BigDecimal lowPrice;

    private BigDecimal highPrice;

    private BigDecimal shipping;

    private float rating;

    private int page;

    private int pageSize;

    /**
     * 필터 메뉴 데이터(카테고리·하위 카테고리·색상·사이즈·상세·브랜드)를 함께 줄지.
     *
     * <p>필터 메뉴는 카테고리 전체와 하위 카테고리 전체를 읽어 만든다. 화면은 <b>첫 페이지 것만 쓰고
     * 나머지는 버리므로</b>(browse.jsx 가 `pages[0]` 에서만 필터를 읽는다) 무한 스크롤의 2·3·4페이지는
     * false 를 보내 그것을 받지 않는다.
     *
     * <p>기본값은 {@code true} — 이 필드를 모르는 호출부도 필터를 받는다. 필요 없는 쪽만 false 를 보낸다.
     * [JA] フィルタメニューのデータ(カテゴリ・サブカテゴリ・色・サイズ・詳細・ブランド)を一緒に返すか。フィルタメニューはカテゴリ全体と
     *      サブカテゴリ全体を読んで作る。画面は<b>最初のページの分だけ使い残りは捨てる</b>(browse.jsx は `pages[0]` からだけフィルタを読む)ので、
     *      無限スクロールの 2・3・4 ページは false を送ってそれを受け取らない。既定値は {@code true} — このフィールドを知らない呼び出し側もフィルタを受け取る。不要な側だけ false を送る。
     */
    private boolean includeFilters = true;

    /**
     * 검색어를 해석하지 말고 그대로 찾는다 — 손님이 '다음 조건으로 찾았어요' 를 껐다(docs/103 단계 1). 0건 재시도만 읽는다(결과 캐시와 무관).
     * [JA] 検索語を解釈せずそのまま探す — 客が「次の条件で探しました」を切った。0 件の再試行だけが読む。
     */
    @ToString.Exclude
    private boolean exact;

    /**
     * 검색어를 해석한 상품 종류(docs/103 단계 1) — 요청으로 받지 않는다. ES 경로만 읽고 그 경로는 캐시하지 않으므로 캐시 키에도 없다.
     * [JA] 検索語を解釈した商品種類(docs/103 段階 1) — リクエストでは受け取らない。ES 経路だけが読み、その経路はキャッシュしないのでキャッシュキーにもない。
     */
    @lombok.Getter(AccessLevel.NONE)
    @lombok.Setter(AccessLevel.NONE)
    @ToString.Exclude
    private java.util.List<String> understoodTypes = java.util.List.of();

    /** 해석한 상품 종류 — 해석하지 않은 검색이면 빈 목록. [JA] 解釈した商品種類 — 解釈していなければ空。 */
    public java.util.List<String> understoodTypes() {
        return understoodTypes;
    }

    /**
     * 검색어의 해석을 얹은 복사본 — 이 요청은 바꾸지 않는다(필터 메뉴 · 응답이 원래 조건을 읽는다). 나머지 칸은 모두 그대로 옮긴다.
     * [JA] 検索語の解釈を載せたコピー — この要求は変えない。残りの欄はすべてそのまま移す。
     */
    public SearchParamsRequest understoodAs(java.util.List<String> types, String colorFamily, String size, BigDecimal lowPrice,
            BigDecimal highPrice) {
        SearchParamsRequest c = new SearchParamsRequest();
        c.search = search;
        c.category = category;
        c.subCategory = subCategory;
        c.style = style;
        c.size = size;
        c.color = color;
        c.colorFamily = colorFamily;
        c.brand = brand;
        c.material = material;
        c.gender = gender;
        c.lowPrice = lowPrice;
        c.highPrice = highPrice;
        c.shipping = shipping;
        c.rating = rating;
        c.page = page;
        c.pageSize = pageSize;
        c.includeFilters = includeFilters;
        c.exact = exact;
        c.understoodTypes = java.util.List.copyOf(types);
        return c;
    }
}
