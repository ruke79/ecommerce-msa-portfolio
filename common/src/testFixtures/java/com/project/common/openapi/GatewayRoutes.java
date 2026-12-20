package com.project.common.openapi;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPatternParser;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * 게이트웨이 라우트 설정을 그대로 읽어 "바깥에서 닿는가 · 로그인이 필요한가" 를 답한다 — API 명세(docs/128)의 공개 여부와 인증 표시를
 * 손으로 적지 않기 위해서다. 손으로 적으면 라우트가 바뀐 날부터 명세가 거짓말을 한다.
 *
 * <p>[JA] ゲートウェイのルート設定をそのまま読み、「外から届くか · ログインが要るか」に答える。API 仕様の公開範囲と認証表示を手で
 * 書かないため — 手書きだとルートが変わった日から仕様が嘘をつく。
 */
final class GatewayRoutes {

    static final String CONFIG = "gateway-server/src/main/resources/application-local.yml";

    record Route(String id, int order, List<String> paths, List<String> methods, boolean jwt, boolean breaker) {

        boolean matches(String method, String path) {
            return (methods.isEmpty() || methods.contains(method)) && paths.stream().anyMatch(p ->
                    PathPatternParser.defaultInstance.parse(p).matches(PathContainer.parsePath(path)));
        }
    }

    private final List<Route> routes;

    private GatewayRoutes(List<Route> routes) {
        this.routes = routes;
    }

    static GatewayRoutes load(Path repoRoot) {
        try (var in = Files.newInputStream(repoRoot.resolve(CONFIG))) {
            LoaderOptions options = new LoaderOptions();
            options.setMaxAliasesForCollections(1000);   // 라우트마다 *rate-default · *retry-connect 를 쓴다   ／ [JA] ルートごとに *rate-default · *retry-connect を使う
            List<Route> found = new ArrayList<>();
            for (Object doc : new Yaml(new SafeConstructor(options)).loadAll(in)) {
                collect(doc, found);
            }
            if (found.isEmpty()) {
                throw new IllegalStateException(CONFIG + " 에서 라우트를 하나도 못 읽었다");
            }
            // 게이트웨이와 같은 순서 — order 가 작은 것부터, 같으면 적힌 순서(안정 정렬)
            // [JA] ゲートウェイと同じ順序 — order の小さい順、同じなら書かれた順(安定ソート)
            found.sort(Comparator.comparingInt(Route::order));
            return new GatewayRoutes(found);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 이 요청을 받는 첫 라우트 — 없으면 바깥에서 닿지 않는다.
     *  [JA] このリクエストを受ける最初のルート — なければ外から届かない。 */
    Optional<Route> match(String method, String path) {
        // 경로 변수 자리({id})는 아무 조각 하나로 본다
        // [JA] パス変数の位置({id})は任意の一区切りとして見る
        String concrete = path.replaceAll("\\{[^/}]+}", "x");
        return routes.stream().filter(r -> r.matches(method, concrete)).findFirst();
    }

    /** 설정 트리에서 {@code routes:} 목록을 찾는다 — 위치(spring.cloud.gateway…)가 판마다 달라도 되게.
     *  [JA] 設定ツリーから routes: の一覧を探す — 位置がバージョンごとに違ってもよいように。 */
    private static void collect(Object node, List<Route> out) {
        if (!(node instanceof Map<?, ?> map)) {
            return;
        }
        map.forEach((key, value) -> {
            if ("routes".equals(key) && value instanceof List<?> list) {
                list.forEach(r -> out.add(route((Map<?, ?>) r)));
            } else {
                collect(value, out);
            }
        });
    }

    private static Route route(Map<?, ?> r) {
        List<String> paths = new ArrayList<>();
        List<String> methods = new ArrayList<>();
        for (Object p : (List<?>) r.get("predicates")) {
            String s = String.valueOf(p);
            if (s.startsWith("Path=")) {
                paths.addAll(split(s.substring(5)));
            } else if (s.startsWith("Method=")) {
                methods.addAll(split(s.substring(7)));
            } else {
                throw new IllegalStateException("모르는 조건 — 명세의 공개 여부를 계산할 수 없다: " + s);
            }
        }
        List<?> filters = (List<?>) r.get("filters");
        boolean jwt = filters.stream().anyMatch("JwtAuthorization"::equals);
        boolean breaker = filters.stream().anyMatch(f -> f instanceof Map<?, ?> m && "CircuitBreaker".equals(m.get("name")));
        int order = r.get("order") instanceof Number n ? n.intValue() : 0;
        return new Route(String.valueOf(r.get("id")), order, paths, methods, jwt, breaker);
    }

    private static List<String> split(String csv) {
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
