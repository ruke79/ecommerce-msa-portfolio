package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code ops/tools/har-cacheable.py} — 브라우저 HAR 로 '캐시 밖 요청 몫' 을 잰다(앞단 캐시 모델의 {@code --uncacheable}, docs/91 §2-9-2).
 *
 * <p>판정은 운영 응답 머리 그대로 — 200 · {@code public} · {@code s-maxage} > 0 만 앞단 가능, 그 밖의 API 는 캐시 밖, SSE · SockJS 는
 * 오래 열린 연결로 따로, 브라우저 캐시 · API 밖 · 바깥 호스트는 세지 않는다. HAR 에는 쿠키 · 토큰이 그대로 있으니 출력에 새지 않는지도 본다.
 *
 * <p>[JA] HAR で「キャッシュ外のリクエストの割合」を測るツール。判定は本番の応答ヘッダーそのまま。Cookie · トークンが出力に漏れないことも見る。
 */
@DisplayName("ops/tools/har-cacheable — HAR 로 캐시 밖 요청 몫 (docs/91 §2-9-2)")
class HarCacheableToolTest {

    private static final JsonMapper JSON = com.project.common.json.PlainJson.MAPPER;
    private static final String SITE = "https://www.ysyproject.com";
    private static final String SECRET_TOKEN = "eyJhbGciOiJIUzI1NiJ9.SECRET-ACCESS-TOKEN";
    private static final String SECRET_COOKIE = "REFRESH=secret-refresh-cookie-value";

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean python() {
        try {
            return new ProcessBuilder("python3", "--version").start().waitFor(20, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private record Run(int code, String out) {
    }

    private Run run(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("python3", repoRoot().resolve("ops/tools/har-cacheable.py").toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(tmp.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** HAR 항목 하나 — 요청에는 늘 토큰 · 쿠키를 싣는다(출력에 새면 안 된다). [JA] HAR の項目一つ — 要求には常にトークン · クッキーを載せる(出力に漏れてはならない)。 */
    private static String entry(String method, String url, int status, String cacheControl, String cf, String contentType, String extra) {
        String resHeaders = "";
        if (cacheControl != null) {
            resHeaders += "{\"name\":\"Cache-Control\",\"value\":\"" + cacheControl + "\"},";
        }
        if (cf != null) {
            resHeaders += "{\"name\":\"cf-cache-status\",\"value\":\"" + cf + "\"},";
        }
        resHeaders += "{\"name\":\"Content-Type\",\"value\":\"" + contentType + "\"}";
        return "{" + extra + "\"request\":{\"method\":\"" + method + "\",\"url\":\"" + url + "\",\"headers\":["
                + "{\"name\":\"Authorization\",\"value\":\"Bearer " + SECRET_TOKEN + "\"},"
                + "{\"name\":\"Cookie\",\"value\":\"" + SECRET_COOKIE + "\"}]},"
                + "\"response\":{\"status\":" + status + ",\"headers\":[" + resHeaders + "]}}";
    }

    private static final String PUBLIC = "public, max-age=0, s-maxage=30, stale-while-revalidate=30";

    /** 둘러보기: API 10 = 앞단 가능 8(홈 · 배너 · 카테고리 · 검색 1 · 2 · 깊은 쪽 · 상품 둘) + 캐시 밖 2(탐침 · 재고). [JA] 閲覧: API 10 = 前段可能 8(ホーム · バナー · カテゴリー · 検索 1 · 2 · 深いページ · 商品二つ) + キャッシュ外 2(探針 · 在庫)。 */
    private Path browseHar() throws IOException {
        List<String> e = new ArrayList<>();
        e.add(entry("GET", SITE + "/", 200, "no-cache", "DYNAMIC", "text/html", ""));                                 // API 밖 [JA] API 外
        e.add(entry("GET", SITE + "/static/main.84c57b98.bundle.js", 200, "public, max-age=31536000, immutable", "HIT", "application/javascript", ""));
        e.add(entry("GET", SITE + "/static/main.css", 200, null, null, "text/css", "\"_fromCache\":\"memory\","));     // API 밖 [JA] API 外
        e.add(entry("GET", SITE + "/catalog-service/api/content/home", 200, PUBLIC, "HIT", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/content/banners", 200, PUBLIC, "MISS", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/category/categories", 200, PUBLIC, "HIT", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/search?category=3&page=1&pageSize=10&includeFilters=true", 200, PUBLIC, "HIT", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/search?category=3&page=2&pageSize=10&includeFilters=false", 200, PUBLIC, "EXPIRED", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/search?category=3&page=7&pageSize=10&includeFilters=false", 200, PUBLIC, "MISS", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/product/luar-everyday-wool-scarf-s779-2999996", 200, PUBLIC, "MISS", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/product/1410104", 200, PUBLIC, "HIT", "application/json", ""));
        // public 이어도 앞단 수명이 0 이면 캐시 밖 — s-maxage=0 이 max-age 보다 먼저 · 수명이 아예 없으면 앞단은 지나친다
        // [JA] public でも前段の寿命が 0 ならキャッシュ外 — s-maxage=0 が max-age より先 · 寿命がまったくなければ前段は素通りする
        e.add(entry("GET", SITE + "/catalog-service/api/content/home?probe=x", 200, "public, max-age=60, s-maxage=0", "BYPASS", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/stock?items=1", 200, "public", "BYPASS", "application/json", ""));
        // 브라우저 캐시에서 나온 API(앞단에 닿지 않았다) · 바깥 호스트 — 세지 않는다
        // [JA] ブラウザのキャッシュから出た API(前段に届いていない) · 外部ホスト — 数えない
        e.add(entry("GET", SITE + "/catalog-service/api/content/home", 200, PUBLIC, "HIT", "application/json", "\"_fromCache\":\"disk\","));
        e.add(entry("GET", "https://fonts.example.net/a.woff2", 200, "public, max-age=99", null, "font/woff2", ""));
        return write("browse.har", e);
    }

    /** 구매: API 10 = 앞단 가능 2(공지 — s-maxage 없이 max-age 만 · 상품) + 캐시 밖 8(로그인 · 갱신 · SSE · 장바구니 GET/POST · 주문 · 오류 상품 · 채팅). [JA] 購入: API 10 = 前段可能 2(お知らせ — s-maxage なしで max-age だけ · 商品) + キャッシュ外 8(ログイン · 更新 · SSE · カート GET/POST · 注文 · エラー商品 · チャット)。 */
    private Path buyerHar() throws IOException {
        List<String> e = new ArrayList<>();
        // s-maxage 가 없으면 max-age 가 앞단 수명이다(Cloudflare 는 원본의 Cache-Control 을 따른다)
        // [JA] s-maxage がなければ max-age が前段の寿命(Cloudflare は原本の Cache-Control に従う)
        e.add(entry("GET", SITE + "/catalog-service/api/content/notices", 200, "public, max-age=60", "HIT", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/product/merzen-sons-award-winning-epic-fantasy-r471-2999983", 200, PUBLIC, "HIT", "application/json", ""));
        e.add(entry("POST", SITE + "/user-service/api/auth/public/signin", 200, "no-store", "DYNAMIC", "application/json", ""));
        e.add(entry("POST", SITE + "/user-service/api/token/refresh", 204, null, "DYNAMIC", "application/json", ""));
        e.add(entry("GET", SITE + "/user-service/api/sse?x=1", 200, "no-cache", "DYNAMIC", "text/event-stream", ""));
        e.add(entry("GET", SITE + "/cart-service/api/cart/loadcart", 200, "no-store", "DYNAMIC", "application/json", ""));
        e.add(entry("POST", SITE + "/cart-service/api/cart/savecart", 200, "no-store", "DYNAMIC", "application/json", ""));
        e.add(entry("POST", SITE + "/order-service/api/order/create/7000001234", 200, "no-store", "DYNAMIC", "application/json", ""));
        // 오류는 public 이어도 앞단에 남지 않는다(EdgeCacheHeaders 는 200 만 public)
        // [JA] エラーは public でも前段に残らない(EdgeCacheHeaders は 200 だけ public)
        e.add(entry("GET", SITE + "/catalog-service/api/product/999", 404, PUBLIC, "MISS", "application/json", ""));
        e.add(entry("GET", SITE + "/chat-service/chat/123/abcd/xhr_streaming", 200, null, "DYNAMIC", "application/javascript", ""));
        return write("buyer.har", e);
    }

    private Path write(String name, List<String> entries) throws IOException {
        Path p = tmp.resolve(name);
        Files.writeString(p, "{\"log\":{\"entries\":[" + String.join(",", entries) + "]}}", StandardCharsets.UTF_8);
        return p;
    }

    @Test
    @DisplayName("🔴 앞단 가능 = 200 · public · s-maxage — 탐침 · 재고 · 로그인 · 장바구니 · 주문 · 오류 · SSE · SockJS 는 캐시 밖, 브라우저 캐시 · API 밖 · 바깥 호스트는 세지 않는다")
    void classifiesByResponseHeaders() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        Path browse = browseHar();
        Path buyer = buyerHar();
        Run r = run(browse.toString(), buyer.toString(), "--json", "out.json");
        assertThat(r.code()).as(r.out()).isZero();
        JsonNode j = JSON.readTree(tmp.resolve("out.json").toFile());
        JsonNode b = j.get("flows").get(0);
        JsonNode p = j.get("flows").get(1);
        assertThat(List.of(b.get("api").asInt(0), b.get("cacheable").asInt(0), b.get("uncacheable").asInt(0), b.get("long_lived").asInt(0)))
                .as("둘러보기 — API 10 · 앞단 가능 8 · 캐시 밖 2").containsExactly(10, 8, 2, 0);
        assertThat(List.of(p.get("api").asInt(0), p.get("cacheable").asInt(0), p.get("uncacheable").asInt(0), p.get("long_lived").asInt(0)))
                .as("구매 — API 10 · 앞단 가능 2 · 캐시 밖 8(그중 오래 열린 연결 2: SSE · SockJS)").containsExactly(10, 2, 8, 2);
        assertThat(j.get("uncacheable").asDouble(0.0)).as("비중 1:1 → (0.2 + 0.8) / 2").isEqualTo(0.5);
        assertThat(r.out()).contains("--uncacheable 0.500").contains("(1 · 3 · 1)");
        // 모델의 종류로 — 검색 1 · 2 · 깊은 쪽이 갈린다
        // [JA] モデルの種類で — 検索 1 · 2 · 深いページが分かれる
        assertThat(j.get("cacheable_classes").has("search")).isTrue();
        assertThat(j.get("cacheable_classes").has("search2")).isTrue();
        assertThat(j.get("cacheable_classes").has("search_deep")).isTrue();
        assertThat(j.get("uncacheable_endpoints").propertyNames().iterator()).toIterable()
                .contains("GET /user-service/api/sse (長時間接続)", "POST /order-service/api/order/create/{id}", "GET /catalog-service/api/product/{id}");
    }

    @Test
    @DisplayName("🔴 304 도 앞단 몫 — 브라우저(max-age=0)의 다시 묻기에 Cloudflare 가 앞단에서 304 로 답한다, no-store 304 는 캐시 밖")
    void notModifiedFromEdgeIsCacheable() throws Exception {
        // 🐛 2026-11-28 운영 HAR(둘러보기 · 구매): 200 만 세어 HIT 304 를 캐시 밖으로 — search · home · banners · 상품이 캐시 밖 목록에, 몫 52%.
        // [JA] 2026-11-28 本番の HAR(閲覧 · 購入): 200 だけを数え HIT 304 をキャッシュ外に — search · home · banners · 商品がキャッシュ外の一覧に入り、割合 52%。
        assumeTrue(python(), "python3 가 없다");
        List<String> e = new ArrayList<>();
        e.add(entry("GET", SITE + "/catalog-service/api/content/home", 200, PUBLIC, "EXPIRED", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/search?category=3&page=1&pageSize=10&includeFilters=true", 304, PUBLIC, "HIT", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/product/1410104", 304, PUBLIC, "HIT", "application/json", ""));
        e.add(entry("GET", SITE + "/cart-service/api/cart/loadcart", 304, "no-store", "DYNAMIC", "application/json", ""));
        Run r = run(write("revalidate.har", e).toString(), "--json", "out.json");
        assertThat(r.code()).as(r.out()).isZero();
        JsonNode f = JSON.readTree(tmp.resolve("out.json").toFile()).get("flows").get(0);
        assertThat(List.of(f.get("api").asInt(0), f.get("cacheable").asInt(0), f.get("uncacheable").asInt(0)))
                .as("API 4 · 앞단 가능 3(200 하나 · HIT 304 둘) · 캐시 밖 1(no-store 304)").containsExactly(4, 3, 1);
    }

    @Test
    @DisplayName("🔴 5xx 는 캐시 밖이되 따로 세고 뺀 몫도 보인다 — 2026-11-28 운영 HAR 의 검색 503 두 건(원본 문제이지 손님 흐름의 모양이 아니다)")
    void errorsAreCountedSeparately() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        List<String> e = new ArrayList<>();
        e.add(entry("GET", SITE + "/catalog-service/api/content/home", 200, PUBLIC, "EXPIRED", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/search?category=3&page=1", 304, PUBLIC, "HIT", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/product/1410104", 200, PUBLIC, "HIT", "application/json", ""));
        e.add(entry("GET", SITE + "/catalog-service/api/search?category=3&page=1", 503, "no-store", "BYPASS", "application/json", ""));
        e.add(entry("GET", SITE + "/user-service/api/review/reviews/1410104", 200, null, "DYNAMIC", "application/json", ""));
        Run r = run(write("errors.har", e).toString(), "--json", "er.json");
        assertThat(r.code()).as(r.out()).isZero();
        JsonNode j = JSON.readTree(tmp.resolve("er.json").toFile());
        JsonNode f = j.get("flows").get(0);
        assertThat(List.of(f.get("api").asInt(0), f.get("cacheable").asInt(0), f.get("uncacheable").asInt(0), f.get("errors").asInt(0)))
                .as("API 5 · 앞단 가능 3 · 캐시 밖 2(오류 1 · 리뷰 1)").containsExactly(5, 3, 2, 1);
        assertThat(j.get("uncacheable").asDouble(0.0)).isEqualTo(0.4);
        assertThat(j.get("uncacheable_without_errors").asDouble(0.0)).as("오류를 뺀 표본 4 중 리뷰 1").isEqualTo(0.25);
        assertThat(r.out()).contains("エラー応答(5xx) 1件").contains("--uncacheable 0.250").contains("GET /catalog-service/api/search (エラー 503)");
        // 오류가 없으면 그 줄은 없다
        // [JA] エラーがなければその行はない
        assertThat(run(write("ok.har", e.subList(0, 3)).toString()).out()).doesNotContain("エラー応答");
    }

    @Test
    @DisplayName("🔴 흐름의 비중(파일:비중)으로 섞는다 — 둘러보기 9 : 구매 1 이면 0.2·0.9 + 0.8·0.1 = 0.26")
    void weightsFlows() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        Run r = run(browseHar() + ":9", buyerHar() + ":1", "--json", "w.json");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(JSON.readTree(tmp.resolve("w.json").toFile()).get("uncacheable").asDouble(0.0)).isEqualTo(0.26);
        assertThat(r.out()).contains("--uncacheable 0.260");
    }

    @Test
    @DisplayName("🔴 HAR 의 토큰 · 쿠키 · 상품 이름 · 쿼리는 출력에도 JSON 에도 없다 — 경로의 숫자 · 긴 이름은 묶는다")
    void neverPrintsSecretsOrIdentifiers() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        Run r = run(browseHar().toString(), buyerHar().toString(), "--json", "s.json");
        String json = Files.readString(tmp.resolve("s.json"), StandardCharsets.UTF_8);
        for (String leaked : List.of(SECRET_TOKEN, "secret-refresh-cookie-value", "merzen-sons", "7000001234", "category=3", "probe=x")) {
            assertThat(r.out()).as("출력에 " + leaked).doesNotContain(leaked);
            assertThat(json).as("JSON 에 " + leaked).doesNotContain(leaked);
        }
        assertThat(Files.readString(repoRoot().resolve(".gitignore"), StandardCharsets.UTF_8)).as("HAR 은 커밋하지 않는다").contains("\n*.har\n");
    }

    @Test
    @DisplayName("Cloudflare 를 지나지 않은 기록(cf-cache-status 없음)은 알리고, API 가 없는 HAR 은 종료 코드 2")
    void warnsWhenNotThroughCloudflareAndRefusesEmpty() throws Exception {
        assumeTrue(python(), "python3 가 없다");
        Path lab = write("lab.har", List.of(entry("GET", "https://shop.lab/catalog-service/api/content/home", 200, PUBLIC, null, "application/json", "")));
        Run r = run(lab.toString());
        assertThat(r.code()).isZero();
        assertThat(r.out()).contains("cf-cache-status が一つもない HAR");
        Path empty = write("empty.har", List.of(entry("GET", SITE + "/", 200, "no-cache", "DYNAMIC", "text/html", "")));
        Run e = run(empty.toString());
        assertThat(e.code()).isEqualTo(2);
        assertThat(e.out()).contains("API リクエストが一つもない");
    }
}
