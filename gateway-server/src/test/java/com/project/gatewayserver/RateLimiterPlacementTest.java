package com.project.gatewayserver;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * B-84: 유입 제한은 라우트마다 정확히 하나, JWT 필터 뒤 — 그리고 Redis 가 끊겨도 게이트웨이가 멈추지 않는다.
 *
 * <p>🐛 예전: default-filters 에 하나 + 로그인 라우트에 하나. RedisRateLimiter 는 설정을 라우트 id 로 저장하고 Redis 키도 라우트 id 라,
 * 한 라우트의 두 필터가 같은 버킷에서 요청마다 토큰 두 개를 썼다 — 같은 라우트의 리뷰 보기 · 토큰 갱신이 버킷을 비워 갱신이 429 →
 * 화면이 로그아웃시켰다. Redis 명령 타임아웃도 없어(기본 60초) Redis 가 잠깐 끊기면 모든 요청이 멈췄다.
 *
 * <p>[JA] B-84: 流入制限はルートごとにちょうど一つ、JWT フィルターの後 — そして Redis が切れてもゲートウェイは止まらない。
 *
 * <p>[JA] 以前: default-filters に一つ + ログインルートに一つ。RedisRateLimiter は設定をルート id で保存し Redis キーもルート id なので、
 * 一つのルートの二つのフィルターが同じバケットからリクエストごとにトークンを二つ使った — 同じルートのレビュー閲覧 · トークン更新がバケットを空にして更新が 429 →
 * 画面がログアウトさせた。Redis コマンドのタイムアウトもなく(既定 60 秒)、Redis が一瞬切れるとすべてのリクエストが止まった。
 *
 * <p>[JA] 流入制限はルートごとにちょうど一つ、JWT フィルターの後 — Redis が切れてもゲートウェイは止まらない。
 *
 * <p>[JA] 流入制限はルートごとにちょうど一つ、JWT フィルターの後 — Redis が切れてもゲートウェイは止まらない。
 *
 * <p>[JA] 流入制限はルートごとにちょうど一つ、JWT フィルターの後 — Redis が切れてもゲートウェイは止まらない。
 */
@DisplayName("B-84: 게이트웨이 유입 제한 — 라우트마다 하나 · JWT 뒤 · Redis 타임아웃")
class RateLimiterPlacementTest {

    private static StandardEnvironment env(Map<String, Object> overrides) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("overrides", overrides));
        new YamlPropertySourceLoader().load("application-local", new ClassPathResource("application-local.yml"))
                .forEach(env.getPropertySources()::addLast);
        return env;
    }

    private static GatewayProperties gateway() throws Exception {
        return gateway(Map.of());
    }

    /** 앱과 같이 ${…} 를 풀어 묶는다(환경 변수 · 기본값). */
    // [JA] アプリと同じく ${…} を解決してバインドする(環境変数 · デフォルト値)。
    private static GatewayProperties gateway(Map<String, Object> overrides) throws Exception {
        StandardEnvironment env = env(overrides);
        return new Binder(org.springframework.boot.context.properties.source.ConfigurationPropertySources.get(env),
                new PropertySourcesPlaceholdersResolver(env))
                .bind("spring.cloud.gateway.server.webflux", Bindable.of(GatewayProperties.class)).get();
    }

    private static long limiters(List<FilterDefinition> filters) {
        return filters.stream().filter(f -> "RequestRateLimiter".equals(f.getName())).count();
    }

    private static RouteDefinition route(GatewayProperties g, String id) {
        return g.getRoutes().stream().filter(r -> r.getId().equals(id)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("🔴 default-filters 에 유입 제한이 없고, 모든 라우트에 정확히 하나 — 둘이면 같은 버킷에서 토큰을 두 번 쓴다")
    void exactlyOneLimiterPerRoute() throws Exception {
        GatewayProperties g = gateway();
        assertThat(limiters(g.getDefaultFilters())).isZero();
        assertThat(g.getRoutes()).allSatisfy(r -> assertThat(limiters(r.getFilters())).as(r.getId()).isEqualTo(1));
    }

    @Test
    @DisplayName("🔴 JWT 라우트의 유입 제한은 JwtAuthorization 뒤 — 앞이면 User-Id 가 없어 로그인 사용자도 IP 버킷에 묶인다")
    void limiterRunsAfterJwt() throws Exception {
        for (RouteDefinition r : gateway().getRoutes()) {
            List<String> names = r.getFilters().stream().map(FilterDefinition::getName).toList();
            int jwt = names.indexOf("JwtAuthorization");
            if (jwt >= 0) {
                assertThat(names.indexOf("RequestRateLimiter")).as(r.getId()).isGreaterThan(jwt);
            }
        }
    }

    @Test
    @DisplayName("🔴 JwtAuthorization 은 RemoveRequestHeader=Cookie 보다 앞 — ACCESS 쿠키로 오는 토큰을 지운 뒤 찾지 않는다")
    void jwtRunsBeforeCookieRemoval() throws Exception {
        // 라우트 필터의 order 는 목록 위치 + 1 이고 default-filters 에는 Dedupe 하나뿐이라, 목록 순서가 곧 실행 순서다.
        // 🐛 예전: 7개 라우트가 쿠키를 먼저 지웠다. 지금 spring-web 은 변형한 요청의 getCookies() 를 원래 요청에 맡겨 우연히 읽혔다 —
        //    그 내부 동작이 바뀌는 날 브라우저(ACCESS 쿠키) 경로가 로그인해도 401 이 된다.
        // [JA] ルートフィルターの order はリスト位置 + 1 で、default-filters には Dedupe 一つだけなので、リストの順序がそのまま実行順序である。
        //      以前: 7 ルートが Cookie を先に消していた。今の spring-web は変形したリクエストの getCookies() を元のリクエストに任せていて偶然読めていた —
        //      その内部動作が変わる日、ブラウザ(ACCESS Cookie)の経路はログインしても 401 になる。
        // [JA] 以前は 7 ルートが Cookie を先に消していた。今の spring-web が偶然読ませていただけ。
        // [JA] 以前は 7 ルートが Cookie を先に消していた。今の spring-web が偶然読ませていただけ。
        // [JA] 以前は 7 ルートが Cookie を先に消していた。今の spring-web が偶然読ませていただけ。
        for (RouteDefinition r : gateway().getRoutes()) {
            List<String> args = r.getFilters().stream().map(f -> f.getName() + "=" + String.join(",", f.getArgs().values())).toList();
            int jwt = r.getFilters().stream().map(FilterDefinition::getName).toList().indexOf("JwtAuthorization");
            int cookie = args.indexOf("RemoveRequestHeader=Cookie");
            if (jwt >= 0 && cookie >= 0) {
                assertThat(jwt).as(r.getId()).isLessThan(cookie);
            }
        }
    }

    @Test
    @DisplayName("🔴 로그인 라우트만 강한 제한(1/s) — 리뷰 보기 · 토큰 갱신은 그 버킷을 쓰지 않는다")
    void loginBucketIsSeparateFromReadsAndRefresh() throws Exception {
        GatewayProperties g = gateway();
        RouteDefinition login = route(g, "user-service-public");
        RouteDefinition read = route(g, "user-service-public-read");

        assertThat(limiterArg(login, "redis-rate-limiter.replenishRate")).isEqualTo("1");
        assertThat(limiterArg(read, "redis-rate-limiter.replenishRate")).isEqualTo("20");
        assertThat(read.getPredicates().get(0).getArgs().values())
                .contains("/user-service/api/token/refresh", "/user-service/api/review/**");
        assertThat(login.getPredicates().get(0).getArgs().values())
                .doesNotContain("/user-service/api/token/refresh", "/user-service/api/review/**")
                .contains("/user-service/api/auth/public/**");
        // 읽기 라우트가 로그인 라우트보다 앞이어도 뒤여도 겹치지 않는다 — 경로가 서로 다르다
        // [JA] 読み取りルートがログインルートより前でも後でも重ならない — パスが互いに異なる
        assertThat(IntStream.range(0, g.getRoutes().size()).filter(i -> g.getRoutes().get(i).getId().startsWith("user-service-public")).count())
                .isEqualTo(2);
    }

    @Test
    @DisplayName("🔴 기본 제한(20/s · 버스트 40)은 환경 변수로만 바뀐다 — 실습 클러스터 용량 측정(docs/83). 로그인(1/s)은 그대로")
    void defaultLimitIsOverridableButLoginIsNot() throws Exception {
        GatewayProperties def = gateway();
        GatewayProperties load = gateway(Map.of("GATEWAY_RATE_LIMIT_REPLENISH", "500", "GATEWAY_RATE_LIMIT_BURST", "1000"));
        for (RouteDefinition r : def.getRoutes()) {
            if (r.getId().equals("user-service-public") || r.getId().equals("catalog-service-search-log")) {
                continue;
            }
            assertThat(limiterArg(r, "redis-rate-limiter.replenishRate")).as("기본 " + r.getId()).isEqualTo("20");
            assertThat(limiterArg(r, "redis-rate-limiter.burstCapacity")).as("기본 " + r.getId()).isEqualTo("40");
            RouteDefinition changed = route(load, r.getId());
            assertThat(limiterArg(changed, "redis-rate-limiter.replenishRate")).as("변수 " + r.getId()).isEqualTo("500");
            assertThat(limiterArg(changed, "redis-rate-limiter.burstCapacity")).as("변수 " + r.getId()).isEqualTo("1000");
        }
        RouteDefinition login = route(load, "user-service-public");
        assertThat(limiterArg(login, "redis-rate-limiter.replenishRate")).as("로그인은 변수와 상관없이").isEqualTo("1");
        assertThat(limiterArg(login, "redis-rate-limiter.burstCapacity")).isEqualTo("10");
        // 검색 비컨(docs/103 §3)도 고정 — 손님 IP 마다 초당 1 · 버스트 5, 측정 변수로 풀리지 않는다(위조 검색을 많이 보내지 못하게)
        // [JA] 検索ビーコン(docs/103 §3)も固定 — 客の IP ごとに毎秒 1 · バースト 5、測定用の変数でも緩まない(偽の検索を多く送れないように)
        RouteDefinition beacon = route(load, "catalog-service-search-log");
        assertThat(limiterArg(beacon, "redis-rate-limiter.replenishRate")).as("검색 비컨은 변수와 상관없이").isEqualTo("1");
        assertThat(limiterArg(beacon, "redis-rate-limiter.burstCapacity")).isEqualTo("5");
        // 운영 · 데모 매니페스트는 이 변수를 두지 않는다 — 측정할 때만 손으로(docs/83 §3)
        // [JA] 本番 · デモのマニフェストはこの変数を置かない — 測定するときだけ手で(docs/83 §3)
        for (String f : List.of("k8s/10-configmap.yaml", "k8s/31-gateway-server.yaml",
                "k8s-overlays/prod/kustomization.yaml")) {
            java.nio.file.Path p = java.nio.file.Path.of("..").resolve(f);
            if (java.nio.file.Files.exists(p)) {
                assertThat(java.nio.file.Files.readString(p)).as(f).doesNotContain("GATEWAY_RATE_LIMIT_");
            }
        }
    }

    private static String limiterArg(RouteDefinition r, String key) {
        return r.getFilters().stream().filter(f -> "RequestRateLimiter".equals(f.getName())).findFirst().orElseThrow()
                .getArgs().get(key);
    }

    @Test
    @DisplayName("🔴 Redis 명령 타임아웃 ≤ 1초 — 기본 60초면 Redis 가 잠깐 끊겨도 모든 요청이 멈춘다(짧으면 fail-open)")
    void redisCommandsTimeOutQuickly() throws Exception {
        Duration timeout = Binder.get(env(Map.of())).bind("spring.data.redis.timeout", Duration.class)
                .orElseThrow(() -> new AssertionError("spring.data.redis.timeout 이 없다 — Lettuce 기본 60초"));
        assertThat(timeout).isLessThanOrEqualTo(Duration.ofSeconds(1));
        assertThat(Binder.get(env(Map.of())).bind("spring.data.redis.connect-timeout", Duration.class).get())
                .isLessThanOrEqualTo(Duration.ofSeconds(2));
    }
}
