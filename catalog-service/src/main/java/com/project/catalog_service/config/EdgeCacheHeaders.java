package com.project.catalog_service.config;

import java.time.Duration;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.http.server.PathContainer;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import org.springframework.web.util.UrlPathHelper;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * 앞단(Cloudflare) 캐시 표시 — 사용자를 보지 않는 공개 GET 의 200 만 {@code public}, 나머지는 모두 {@code no-store}(docs/91 §2-9).
 *
 * <p>왜 서버가 정하나: 앞단 규칙만으로 {@code /catalog-service/api/*} 를 캐시하면 재고 · 장바구니용 조회까지 섞이고, 표시가 없는 응답은
 * 앞단의 기본 수명(200 이면 몇 시간)으로 남는다. 그래서 <b>기본은 no-store</b> 이고, 아래 목록의 경로가 200 으로 답할 때만 바꾼다.
 * 목록의 엔드포인트는 {@code User-Id} · 쿠키 · 언어를 보지 않는다(가드 {@code EdgeCacheHeadersTest} 가 컨트롤러 시그니처를 본다).
 *
 * <ul>
 *   <li>{@code max-age=0} — 브라우저는 지금처럼 매번 받는다(관리자가 고친 것 · 재고가 새로고침에 바로 보인다).</li>
 *   <li>{@code s-maxage} — 앞단만 짧게(기본 30초 — 첫 화면의 파드 메모리 캐시 {@code HomeViewCache} 와 같은 크기). 재고 표시는 그만큼
 *       늦을 수 있다 — 주문 · 결제는 서버가 재고를 다시 본다.</li>
 *   <li>{@code stale-while-revalidate} — 만료 직후에는 옛 응답을 주며 뒤에서 새로 받는다(원본이 잠깐 느려도 손님은 기다리지 않는다).</li>
 *   <li>{@code probe} 쿼리가 있으면 no-store — 바깥 탐침(site-probe)이 캐시가 아니라 원본을 재게. 쿼리가 다르면 앞단의 캐시 키도 다르다.</li>
 *   <li>오류(200 밖)는 no-store — 드문 필터 조합의 503 을 30초 동안 모두에게 돌려주지 않는다.</li>
 * </ul>
 *
 * <p>끄기: {@code catalog.edge-cache.enabled=false}(모두 no-store) 또는 앞단의 캐시 규칙을 끈다.
 *
 * <p>[JA] エッジ(Cloudflare)キャッシュの指示 — 利用者を見ない公開 GET の 200 だけ {@code public}、ほかはすべて {@code no-store}(docs/91 §2-9)。
 *
 * <p>[JA] なぜサーバーが決めるのか: エッジのルールだけで {@code /catalog-service/api/*} をキャッシュすると在庫 · カート用の照会まで混ざり、指示のない
 * 応答はエッジの既定の寿命(200 なら数時間)で残る。だから<b>既定は no-store</b> で、下のリストのパスが 200 で答えるときだけ変える。
 * リストのエンドポイントは {@code User-Id} · Cookie · 言語を見ない(ガード {@code EdgeCacheHeadersTest} がコントローラーのシグネチャを見る)。
 *
 * <ul>
 *   <li>[JA] {@code max-age=0} — ブラウザーはこれまでどおり毎回取得する(管理者が直したもの · 在庫が再読み込みですぐ見える)。</li>
 *   <li>{@code s-maxage} — エッジだけ短く(既定 30 秒 — 最初の画面の Pod メモリキャッシュ {@code HomeViewCache} と同じ長さ)。在庫表示はその分
 *       遅れうる — 注文 · 決済ではサーバーが在庫を見直す。</li>
 *   <li>{@code stale-while-revalidate} — 期限切れ直後は古い応答を返しつつ裏で取り直す(オリジンが一瞬遅くても客は待たない)。</li>
 *   <li>{@code probe} クエリがあれば no-store — 外部プローブ(site-probe)がキャッシュではなくオリジンを測るように。クエリが違えばエッジのキャッシュキーも違う。</li>
 *   <li>エラー(200 以外)は no-store — まれなフィルター組み合わせの 503 を 30 秒間全員に返さない。</li>
 * </ul>
 *
 * <p>[JA] 無効化: {@code catalog.edge-cache.enabled=false}(すべて no-store)またはエッジのキャッシュルールを切る。
 *
 * <p>[JA] エッジ(Cloudflare)キャッシュの指示 — 利用者を見ない公開 GET の 200 だけ public、ほかはすべて no-store。ブラウザーは
 * max-age=0 でこれまでどおり毎回取得し、エッジだけが短く(既定 30 秒)持つ。probe クエリ付きと 200 以外は no-store。
 *
 * <p>[JA] エッジ(Cloudflare)キャッシュの指示 — 利用者を見ない公開 GET の 200 だけ public、ほかはすべて no-store。ブラウザーは
 * max-age=0 でこれまでどおり毎回取得し、エッジだけが短く(既定 30 秒)持つ。probe クエリ付きと 200 以外は no-store。
 */
@ControllerAdvice
public class EdgeCacheHeaders implements HandlerInterceptor, ResponseBodyAdvice<Object> {

    static final String NO_STORE = "no-store";
    /** 바깥 탐침이 붙이는 쿼리 — 이 이름이 있으면 캐시하지 않는다(prometheus.oci.yml 의 site-probe 대상). */
    // [JA] 外部プローブが付けるクエリ — この名前があればキャッシュしない(prometheus.oci.yml の site-probe 対象)。
    static final String PROBE_PARAM = "probe";

    /**
     * 캐시해도 되는 공개 GET(게이트웨이의 RewritePath 뒤 경로). 화면이 부르는 것만 — 서비스 사이 호출(/api/{id} · products/info ·
     * cart/* · stock · color*)과 관리자(/api/content/admin/**) · 내부(/api/internal/**)는 넣지 않는다.
     *
     * <p>[JA] キャッシュしてよい公開 GET(ゲートウェイの RewritePath 後のパス)。画面が呼ぶものだけ — サービス間呼び出し(/api/{id} · products/info ·
     *      cart/* · stock · color*)と管理者(/api/content/admin/**) · 内部(/api/internal/**)は入れない。
     */
    static final List<String> PUBLIC_GET = List.of(
            "/api/content/home",
            "/api/content/banners",
            "/api/content/notices",
            "/api/content/notices/{id}",
            "/api/content/events",
            "/api/content/events/{slug}",
            "/api/category/categories",
            "/api/category/product/allsubcategories",
            "/api/category/product/subcategories",
            "/api/product/frontpage",
            "/api/product/products",
            "/api/product/{slug}",
            "/api/search");

    private static final List<PathPattern> PATTERNS = PUBLIC_GET.stream()
            .map(PathPatternParser.defaultInstance::parse).toList();
    private static final UrlPathHelper PATHS = new UrlPathHelper();

    private final boolean enabled;
    private final String publicValue;

    public EdgeCacheHeaders(@Value("${catalog.edge-cache.enabled:true}") boolean enabled,
                            @Value("${catalog.edge-cache.s-maxage:30s}") Duration sMaxAge,
                            @Value("${catalog.edge-cache.stale-while-revalidate:30s}") Duration staleWhileRevalidate) {
        if (sMaxAge.isNegative() || sMaxAge.isZero() || staleWhileRevalidate.isNegative()) {
            throw new IllegalArgumentException("catalog.edge-cache: s-maxage 는 0 보다 커야 하고 stale-while-revalidate 는 0 이상");
        }
        this.enabled = enabled;
        this.publicValue = "public, max-age=0, s-maxage=" + sMaxAge.toSeconds()
                + (staleWhileRevalidate.isZero() ? "" : ", stale-while-revalidate=" + staleWhileRevalidate.toSeconds());
    }

    /** 응답을 시작하기 전에 기본값 no-store — 예외 · 빈 본문 · 목록 밖은 이대로 나간다. */
    // [JA] 応答を始める前に既定値 no-store — 例外 · 空本文 · 一覧外はこのまま出る。
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_STORE);
        return true;
    }

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    /** 본문을 쓰기 직전 — 상태 코드가 정해진 뒤다. 목록의 GET 이 200 이면 public 으로 바꾼다. */
    // [JA] 本文を書く直前 — ステータスコードが決まった後である。一覧の GET が 200 なら public に変える。
    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
                                  Class<? extends HttpMessageConverter<?>> converterType,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        if (request instanceof ServletServerHttpRequest req && response instanceof ServletServerHttpResponse res) {
            HttpServletResponse servlet = res.getServletResponse();
            // JSON 응답만 앞단에 맡긴다. 🐛 2026-11-25 Cloudflare 규칙을 켜며 확인: Accept 가 없거나 '*/*' 면 CBOR 로 답한다(aws-sdk 를 따라
            // jackson-dataformat-cbor 가 들어와 Spring 이 CBOR 변환기를 먼저 둔다). 앞단 캐시 키는 URL 뿐이라 탐침 · 봇의 CBOR 가 먼저
            // 캐시되면 30초 동안 손님 브라우저(Accept: application/json)도 CBOR 를 받아 화면이 깨진다 — 그 응답은 no-store.
            // [JA] JSON の応答だけ前段に任せる。Accept なし · '*/*' だと CBOR で答え、前段のキーは URL だけなので CBOR が先にキャッシュ
            //      されるとブラウザも CBOR を受けて画面が壊れる — その応答は no-store。
            String value = isJson(contentType) ? decide(req.getServletRequest(), servlet.getStatus()) : NO_STORE;
            // setHeader 는 덮어쓴다 — preHandle 의 no-store 와 두 줄이 되지 않게(getHeaders().set 은 add 로 쓰인다)
            // [JA] setHeader は上書きする — preHandle の no-store と 2 行にならないように(getHeaders().set は add として使われる)
            servlet.setHeader(HttpHeaders.CACHE_CONTROL, value);
        }
        return body;
    }

    /** 이 요청 · 상태 코드에 붙일 Cache-Control. */
    // [JA] このリクエスト · ステータスコードに付ける Cache-Control。
    String decide(HttpServletRequest request, int status) {
        if (!enabled || status != 200 || request.getParameter(PROBE_PARAM) != null) {
            return NO_STORE;
        }
        String method = request.getMethod();
        if (!"GET".equals(method) && !"HEAD".equals(method)) {
            return NO_STORE;
        }
        return isPublicPath(PATHS.getPathWithinApplication(request)) ? publicValue : NO_STORE;
    }

    /** application/json 또는 +json. 형식이 정해지지 않았거나 다른 형식(CBOR · XML …)이면 거짓. [JA] application/json または +json。形式が決まっていないか別形式(CBOR · XML …)なら偽。 */
    static boolean isJson(MediaType contentType) {
        return contentType != null && (MediaType.APPLICATION_JSON.isCompatibleWith(contentType)
                || (contentType.getSubtype() != null && contentType.getSubtype().endsWith("+json")));
    }

    static boolean isPublicPath(String path) {
        PathContainer container = PathContainer.parsePath(path);
        return PATTERNS.stream().anyMatch(p -> p.matches(container));
    }
}
