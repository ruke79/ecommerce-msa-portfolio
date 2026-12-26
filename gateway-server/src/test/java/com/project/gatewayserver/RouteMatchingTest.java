package com.project.gatewayserver;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.handler.predicate.MethodRoutePredicateFactory;
import org.springframework.cloud.gateway.handler.predicate.PathRoutePredicateFactory;
import org.springframework.boot.webflux.autoconfigure.WebFluxProperties;
import org.springframework.cloud.gateway.handler.predicate.PredicateDefinition;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

/**
 * 게이트웨이 라우트 — 경로 패턴이 깨끗하고, 겹치는 라우트는 order 로 순서가 정해져 있고, 실제 요청이 의도한 라우트로 간다.
 *
 * <p>🐛 예전: {@code user-service-public} 의 Path 를 여러 줄에 {@code , \} 로 이어 써, YAML 이 {@code \} 를 글자 그대로 남겼다 —
 * {@code "\ /user-service/registrationConfirm"} · {@code "\ /user-service/oauth2/**"} 가 아무것도 맞지 않아 가입 확인 메일 링크와 소셜
 * 로그인 시작이 게이트웨이에서 404 였다(2026-09-28 부터). 또 웹훅 · 공개 인증 라우트는 넓은 라우트에 덮이는데 선언 순서에만 기댔다.
 * <p>[JA] ゲートウェイのルート — 経路パターンがきれいで、重なるルートは order で順序が決まり、実際のリクエストが意図したルートに行く。
 * 🐛 以前: {@code user-service-public} の Path を複数行に {@code , \} でつないで書き、YAML が {@code \} を文字のまま残した —
 * {@code "\ /user-service/registrationConfirm"} · {@code "\ /user-service/oauth2/**"} が何にも一致せず、登録確認メールのリンクとソーシャル
 * ログインの開始がゲートウェイで 404 だった(2026-09-28 から)。また Webhook · 公開認証ルートは広いルートに覆われるのに、宣言順だけに頼っていた。
 * <p>[JA] ゲートウェイのルート — 経路パターンがきれいで、重なるルートは order で順序が決まり、実際のリクエストが意図したルートに行く。
 */
@DisplayName("게이트웨이 라우트 — 패턴 · 순서 · 실제 매칭")
class RouteMatchingTest {

    private static List<RouteDefinition> routes() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("application-local", new ClassPathResource("application-local.yml"))
                .forEach(env.getPropertySources()::addLast);
        return new Binder(ConfigurationPropertySources.get(env))
                .bind("spring.cloud.gateway.server.webflux", Bindable.of(GatewayProperties.class)).get().getRoutes();
    }

    private static List<String> args(RouteDefinition r, String predicate) {
        return r.getPredicates().stream().filter(p -> p.getName().equals(predicate))
                .flatMap(p -> p.getArgs().values().stream()).toList();
    }

    @Test
    @DisplayName("🔴 모든 Path 패턴은 / 로 시작하고 공백 · 백슬래시가 없다 — 깨진 패턴은 조용히 아무것도 맞지 않는다")
    void pathPatternsAreClean() throws Exception {
        for (RouteDefinition r : routes()) {
            assertThat(args(r, "Path")).as(r.getId()).isNotEmpty()
                    .allSatisfy(p -> assertThat(p).as(r.getId()).startsWith("/").doesNotContain("\\").doesNotContainAnyWhitespaces());
        }
    }

    @Test
    @DisplayName("🔴 라우트 uri 에 ws · wss 스킴이 없다 — 인스턴스가 스킴을 모르면 일반 요청까지 핸드셰이크가 된다(400 · 405 · 평문)")
    void noWebSocketSchemeRoutes() throws Exception {
        // lb:// 면 일반 요청은 https, 업그레이드 요청은 게이트웨이(WebsocketRoutingFilter)가 wss 로 바꾼다 — ChatRouteTlsTest.
        // lb:ws:// 가 운영(Eureka)에서 동작한 것은 인스턴스의 https 가 이겨서였다 — 디스커버리에 기대지 않는다.
        // [JA] lb:// なら通常は https、アップグレードはゲートウェイが wss に変える。
        for (RouteDefinition r : routes()) {
            assertThat(r.getUri().toString()).as(r.getId()).doesNotContainPattern("^(lb:)?wss?:");
        }
    }

    /** a 가 b 보다 좁은가 — b 가 {@code /x/**} 이고 a 가 {@code /x/…} 이면서 같지 않을 때. */
    // [JA] a が b より狭いか — b が {@code /x/**} で a が {@code /x/…} かつ同じでないとき。
    private static boolean narrower(String a, String b) {
        return b.endsWith("/**") && !a.equals(b) && a.startsWith(b.substring(0, b.length() - 2));
    }

    @Test
    @DisplayName("🔴 넓은 라우트에 덮이는 좁은 라우트는 order 가 더 작다 — 선언 순서에 기대지 않는다")
    void overlappingRoutesAreOrdered() throws Exception {
        List<RouteDefinition> all = routes();
        List<String> offenders = new ArrayList<>();
        for (RouteDefinition a : all) {
            for (RouteDefinition b : all) {
                if (a == b) {
                    continue;
                }
                boolean covered = args(a, "Path").stream().anyMatch(pa -> args(b, "Path").stream().anyMatch(pb -> narrower(pa, pb)))
                        // 같은 경로라도 조건(Method)이 더 붙은 쪽이 먼저여야 한다
                        // [JA] 同じパスでも条件(Method)がより多く付いた方が先でなければならない
                        || (args(a, "Path").equals(args(b, "Path")) && a.getPredicates().size() > b.getPredicates().size());
                if (covered && a.getOrder() >= b.getOrder()) {
                    offenders.add(a.getId() + "(" + a.getOrder() + ") ⊂ " + b.getId() + "(" + b.getOrder() + ")");
                }
            }
        }
        assertThat(offenders).isEmpty();
    }

    private static Predicate<ServerWebExchange> matcher(RouteDefinition r) {
        List<Predicate<ServerWebExchange>> parts = new ArrayList<>();
        for (PredicateDefinition p : r.getPredicates()) {
            if (p.getName().equals("Path")) {
                PathRoutePredicateFactory.Config c = new PathRoutePredicateFactory.Config();
                c.setPatterns(new ArrayList<>(p.getArgs().values()));
                parts.add(new PathRoutePredicateFactory(new WebFluxProperties()).apply(c));
            } else if (p.getName().equals("Method")) {
                MethodRoutePredicateFactory.Config c = new MethodRoutePredicateFactory.Config();
                c.setMethods(p.getArgs().values().stream().map(String::trim).map(HttpMethod::valueOf).toArray(HttpMethod[]::new));
                parts.add(new MethodRoutePredicateFactory().apply(c));
            }
        }
        return ex -> parts.stream().allMatch(part -> part.test(ex));
    }

    /** 게이트웨이와 같은 규칙 — order 로 안정 정렬한 뒤 처음 맞는 라우트. */
    // [JA] ゲートウェイと同じ規則 — order で安定ソートした後、最初に一致するルート。
    private static String resolve(List<RouteDefinition> all, HttpMethod method, String path) {
        ServerWebExchange ex = MockServerWebExchange.from(MockServerHttpRequest.method(method, path));
        return all.stream().sorted(Comparator.comparingInt(RouteDefinition::getOrder))
                .filter(r -> matcher(r).test(ex)).map(RouteDefinition::getId).findFirst().orElse("(없음 — 404)");
    }

    @Test
    @DisplayName("🔴 가입 확인 링크 · 소셜 로그인 시작 · 공개 인증 · 웹훅이 의도한 라우트로 간다")
    void requestsReachTheIntendedRoute() throws Exception {
        List<RouteDefinition> all = routes();
        Map<String, String> want = Map.of(
                "/user-service/registrationConfirm", "user-service-public",
                "/user-service/oauth2/authorization/google", "user-service-public",
                "/user-service/login/oauth2/code/google", "user-service-public",
                "/user-service/api/auth/public/signin", "user-service-public",
                "/user-service/api/auth/user", "user-service-auth",
                "/order-service/api/order/payment/stripe/webhook", "order-service-stripe-webhook",
                "/order-service/api/order/payment/portone/webhook", "order-service-portone-webhook",
                "/order-service/api/order/list", "order-service");
        want.forEach((path, id) -> assertThat(resolve(all, HttpMethod.GET, path)).as(path).isEqualTo(id));
        assertThat(resolve(all, HttpMethod.POST, "/catalog-service/api/product")).isEqualTo("catalog-service-write");
        assertThat(resolve(all, HttpMethod.GET, "/catalog-service/api/product")).isEqualTo("catalog-service");
        // 검색 비컨은 로그인 없이 — JWT 가 걸린 write 라우트로 가면 손님 비컨이 모두 401 이다(docs/103 §3).
        // [JA] 検索ビーコンはログイン不要 — JWT の掛かった write ルートに行くと客のビーコンがすべて 401 になる(docs/103 §3)。
        assertThat(resolve(all, HttpMethod.POST, "/catalog-service/api/search-log")).isEqualTo("catalog-service-search-log");
        assertThat(resolve(all, HttpMethod.POST, "/catalog-service/api/search-log/x")).isEqualTo("catalog-service-write");
    }

    @Test
    @DisplayName("🔴 catalog 검색은 첫 화면 · 상품과 다른 회로 차단기(격벽)로 간다 — 느린 검색이 첫 화면 · 상품까지 503 으로 만들지 않게(2026-12-05)")
    void catalogSearchHasItsOwnBulkhead() throws Exception {
        List<RouteDefinition> all = routes();
        for (String path : List.of("/catalog-service/api/search", "/catalog-service/api/search/category")) {
            assertThat(resolve(all, HttpMethod.GET, path)).as(path).isEqualTo("catalog-service-search");
        }
        for (String path : List.of("/catalog-service/api/content/home", "/catalog-service/api/product/some-slug",
                "/catalog-service/api/category/categories", "/catalog-service/api/searchx")) {
            assertThat(resolve(all, HttpMethod.GET, path)).as(path).isEqualTo("catalog-service");
        }
        // 쓰기 · 검색 비컨은 그대로
        // [JA] 書き込み · 検索ビーコンはそのまま
        assertThat(resolve(all, HttpMethod.POST, "/catalog-service/api/search")).isEqualTo("catalog-service-write");
        assertThat(resolve(all, HttpMethod.POST, "/catalog-service/api/search-log")).isEqualTo("catalog-service-search-log");

        java.util.function.Function<String, String> breaker = id -> all.stream().filter(r -> r.getId().equals(id)).findFirst().orElseThrow()
                .getFilters().stream().filter(f -> f.getName().equals("CircuitBreaker")).map(f -> f.getArgs().get("name"))
                .findFirst().orElse("(없음)");
        assertThat(breaker.apply("catalog-service-search")).isEqualTo("catalogSearchCircuitBreaker");
        assertThat(breaker.apply("catalog-service")).isEqualTo("catalogServiceCircuitBreaker");
    }

    @Test
    @DisplayName("🔴 결제사를 부르는 경로(세션 · 확정 · 환불 · 웹훅)는 주문 생성 · 조회와 다른 격벽으로 간다 — 결제사가 느려도 주문 전체가 503 이 되지 않게(2026-12-07)")
    void orderPaymentHasItsOwnBulkhead() throws Exception {
        List<RouteDefinition> all = routes();
        for (String path : List.of("/order-service/api/order/payment/stripe/session", "/order-service/api/order/payment/stripe/confirm",
                "/order-service/api/order/payment/paypal", "/order-service/api/order/payment/paypal/cancel",
                "/order-service/api/order/payment/portone/confirm", "/order-service/api/order/refund")) {
            assertThat(resolve(all, HttpMethod.POST, path)).as(path).isEqualTo("order-service-payment");
        }
        for (String path : List.of("/order-service/api/order/create", "/order-service/api/order/123",
                "/order-service/api/order/payment/stock-hold/t-1", "/order-service/api/order/payment/bank-transfer/start")) {
            assertThat(resolve(all, HttpMethod.POST, path)).as(path).isEqualTo("order-service");
        }
        // 웹훅은 공개 라우트 그대로(JWT 없음) — 격벽만 결제 쪽
        // [JA] Webhook は公開ルートのまま(JWT なし) — バルクヘッドだけ決済側
        assertThat(resolve(all, HttpMethod.POST, "/order-service/api/order/payment/stripe/webhook")).isEqualTo("order-service-stripe-webhook");

        java.util.function.Function<String, String> breaker = id -> all.stream().filter(r -> r.getId().equals(id)).findFirst().orElseThrow()
                .getFilters().stream().filter(f -> f.getName().equals("CircuitBreaker")).map(f -> f.getArgs().get("name"))
                .findFirst().orElse("(없음)");
        for (String id : List.of("order-service-payment", "order-service-stripe-webhook", "order-service-paypal-webhook",
                "order-service-portone-webhook")) {
            assertThat(breaker.apply(id)).as(id).isEqualTo("orderPaymentCircuitBreaker");
        }
        assertThat(breaker.apply("order-service")).isEqualTo("orderServiceCircuitBreaker");
        // 결제 경로도 로그인이 필요하다 — 따로 떼며 JWT 를 빠뜨리면 남의 주문에 결제 확정을 보낼 수 있다
        // [JA] 決済経路もログインが必要だ — 切り出すときに JWT を抜かすと他人の注文に決済確定を送れてしまう
        assertThat(all.stream().filter(r -> r.getId().equals("order-service-payment")).findFirst().orElseThrow()
                .getFilters().stream().map(f -> f.getName())).contains("JwtAuthorization");
    }

    @Test
    @DisplayName("17TRACK 웹훅(POST)은 공개 라우트 — JWT 없음 · 경로 그대로 delivery 로, 같은 경로의 GET 과 다른 배송 경로는 JWT 를 타는 delivery-service")
    void seventeenTrackWebhookIsPublic() throws Exception {
        List<RouteDefinition> all = routes();
        String path = "/delivery-service/api/deliveries/carrier-webhook/17track";
        assertThat(resolve(all, HttpMethod.POST, path)).isEqualTo("delivery-service-17track-webhook");
        assertThat(resolve(all, HttpMethod.GET, path)).isEqualTo("delivery-service");
        assertThat(resolve(all, HttpMethod.POST, "/delivery-service/api/deliveries/order/1")).isEqualTo("delivery-service");
        RouteDefinition hook = all.stream().filter(r -> r.getId().equals("delivery-service-17track-webhook")).findFirst().orElseThrow();
        assertThat(hook.getFilters().stream().map(f -> f.getName())).doesNotContain("JwtAuthorization").contains("RemoveRequestHeader");
        RouteDefinition delivery = all.stream().filter(r -> r.getId().equals("delivery-service")).findFirst().orElseThrow();
        assertThat(delivery.getFilters().stream().map(f -> f.getName())).contains("JwtAuthorization");
    }

    @Test
    @DisplayName("🔴 합성 우편함 읽기(GET)만 공개 라우트 — JWT 없음, 열쇠는 notification 이 본다 · 다른 알림 경로 · 같은 경로의 POST 는 JWT")
    void syntheticMailboxIsTheOnlyPublicNotificationRoute() throws Exception {
        List<RouteDefinition> all = routes();
        String path = "/notification-service/api/notifications/public/synthetic-mailbox";
        assertThat(resolve(all, HttpMethod.GET, path)).isEqualTo("notification-service-synthetic-mailbox");
        assertThat(resolve(all, HttpMethod.POST, path)).isEqualTo("notification-service");
        assertThat(resolve(all, HttpMethod.GET, "/notification-service/api/notifications/public/other")).isEqualTo("notification-service");
        assertThat(resolve(all, HttpMethod.GET, "/notification-service/api/notifications")).isEqualTo("notification-service");
        RouteDefinition box = all.stream().filter(r -> r.getId().equals("notification-service-synthetic-mailbox")).findFirst().orElseThrow();
        assertThat(box.getFilters().stream().map(f -> f.getName())).doesNotContain("JwtAuthorization").contains("RemoveRequestHeader");
        RouteDefinition rest = all.stream().filter(r -> r.getId().equals("notification-service")).findFirst().orElseThrow();
        assertThat(rest.getFilters().stream().map(f -> f.getName())).contains("JwtAuthorization");
    }
}
