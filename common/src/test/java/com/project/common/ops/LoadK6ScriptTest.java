package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * k6 부하 시나리오(ops/k6) · 실행기(ops/53-load-k6.sh) — docs/83.
 *
 * <p>둘을 지킨다. ① 시나리오가 부르는 주소는 <b>화면이 부르는 주소</b>다(frontend/src 에 같은 경로가 있고, 첫 조각은 게이트웨이 라우트) —
 * 화면이 주소를 바꿨는데 시나리오만 옛 주소를 치면 404 · 400 을 재게 된다. ② 실행기는 운영에 걸지 않고, 비밀번호를 명령줄에 올리지 않고,
 * 유입 제한을 운영 클러스터에서 바꾸지 않는다. k6 · kubectl 은 가짜 명령으로 바꿔 돌린다(bash · POSIX 가 없으면 건너뛴다).
 *
 * <p>[JA] k6 負荷シナリオ(ops/k6) · 実行器(ops/53-load-k6.sh) — docs/83。
 * <p>[JA] 二つを守る。① シナリオが呼ぶアドレスは<b>画面が呼ぶアドレス</b>である(frontend/src に同じパスがあり、最初の区切りはゲートウェイのルート) —
 * 画面がアドレスを変えたのにシナリオだけ古いアドレスを叩くと 404 · 400 を測ることになる。② 実行器は本番に掛けず、パスワードをコマンドラインに載せず、
 * 流入制限を本番クラスタで変えない。k6 · kubectl は偽のコマンドに替えて実行する(bash · POSIX がなければスキップ)。
 * <p>[JA] k6 シナリオのアドレスは画面のアドレスと同じ。実行器は本番に掛けず、パスワードをコマンドラインに載せず、本番の流入制限を変えない。
 */
@DisplayName("ops/53 · ops/k6 — 부하 시나리오와 실행기 (docs/83)")
class LoadK6ScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String read(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ── ① 시나리오의 주소 = 화면의 주소 ───────────────────────────────────
    // [JA] ── ① シナリオのアドレス = 画面のアドレス ──

    /** 문자열 · 템플릿 리터럴 안의 API 경로(`${GATEWAY}/…` 포함) — 첫 `${` · `?` 앞까지. */
    // [JA] 文字列 · テンプレートリテラル内の API パス(`${GATEWAY}/…` を含む) — 最初の `${` · `?` の手前まで。
    private static final Pattern API_PATH = Pattern.compile("[\"'`}](/(?:[a-z]+-service|saga-projection)/[^\"'`?$]*)");

    private static TreeSet<String> paths(Stream<Path> files) {
        TreeSet<String> out = new TreeSet<>();
        files.forEach(f -> {
            Matcher m = API_PATH.matcher(read(f));
            while (m.find()) {
                out.add(m.group(1));
            }
        });
        return out;
    }

    private static TreeSet<String> k6Paths() throws IOException {
        try (Stream<Path> s = Files.list(repoRoot().resolve("ops/k6"))) {
            return paths(s.filter(p -> p.toString().endsWith(".js")).sorted());
        }
    }

    @Test
    @DisplayName("🔴 k6 의 검색 주소는 모두 includeFilters 를 적는다 — 빠지면 서버 기본(true)으로 2쪽 · 깊은 쪽도 필터 메뉴를 붙인다(화면은 1쪽만)")
    void k6SearchUrlsAlwaysStateIncludeFilters() throws IOException {
        // 🐛 2026-11-28: browse 의 2쪽 요청에 빠져 있었다 — 화면보다 무거운 요청(메뉴 Redis GET 넷 · 최대 1.5초 대기)으로 천장을 쟀다.
        // [JA] 2026-11-28: browse の 2 ページ目の要求から抜けていた — 画面より重い要求(メニューの Redis GET 四つ · 最大 1.5 秒待ち)で天井を測っていた。
        Pattern searchUrl = Pattern.compile("`[^`]*(?:/api/search\\?|\\$\\{SEARCH\\}\\?)[^`]*`");
        List<String> missing = new ArrayList<>();
        try (Stream<Path> s = Files.list(repoRoot().resolve("ops/k6"))) {
            for (Path f : s.filter(p -> p.toString().endsWith(".js")).sorted().toList()) {
                Matcher m = searchUrl.matcher(Files.readString(f));
                while (m.find()) {
                    if (!m.group().contains("includeFilters=")) {
                        missing.add(f.getFileName() + ": " + m.group());
                    }
                }
            }
        }
        assertThat(missing).as("includeFilters 가 없는 검색 주소").isEmpty();
    }

    /** 화면의 경로 — 앞의 / 없이 부르는 곳도 있다(axios 기준 주소에 붙는다 — Review.jsx 의 `user-service/api/review/add/…`). */
    // [JA] 画面のパス — 先頭の / なしで呼ぶ場所もある(axios の基準アドレスに付く — Review.jsx の `user-service/api/review/add/…`)。
    private static final Pattern FRONTEND_PATH = Pattern.compile("[\"'`}]/?((?:[a-z]+-service|saga-projection)/[^\"'`?$]*)");

    private static TreeSet<String> frontendPaths() throws IOException {
        TreeSet<String> out = new TreeSet<>();
        try (Stream<Path> s = Files.walk(repoRoot().resolve("frontend/src"))) {
            s.filter(p -> p.toString().matches(".*\\.jsx?$") && !p.toString().matches(".*\\.test\\.jsx?$")).forEach(f -> {
                Matcher m = FRONTEND_PATH.matcher(read(f));
                while (m.find()) {
                    out.add("/" + m.group(1));
                }
            });
        }
        return out;
    }

    @Test
    @DisplayName("🔴 시나리오의 모든 API 경로를 화면도 부른다(frontend/src) — 첫 조각은 게이트웨이 라우트")
    void everyK6PathIsOneTheBrowserCalls() throws IOException {
        TreeSet<String> k6 = k6Paths();
        assertThat(k6).as("시나리오의 경로를 읽었다")
                .contains("/order-service/api/order/create", "/cart-service/api/cart/items", "/user-service/api/auth/public/signin");
        TreeSet<String> browser = frontendPaths();
        // 화면이 아니라 결제사가 부르는 경로(서버 간) — payment.js 가 Stripe 대신 웹훅을 보낸다(docs/109 §1 ①)
        // [JA] 画面ではなく決済会社が呼ぶパス(サーバー間) — payment.js が Stripe の代わりに Webhook を送る(docs/109 §1 ①)
        Set<String> serverToServer = Set.of("/order-service/api/order/payment/stripe/webhook");
        // 매일 합성 고객 여정(journey.js, docs/133)만 부르는 경로 — 화면에는 없다: 합성 결제 확인 · 합성 우편함(열쇠로 읽는다) · 메일 속 확인 링크
        // [JA] 毎日の合成顧客の旅だけが呼ぶ経路 — 画面には無い: 合成決済の確認 · 合成メールボックス · メール内の確認リンク
        Set<String> journeyOnly = Set.of("/order-service/api/order/payment/synthetic/confirm",
                "/notification-service/api/notifications/public/synthetic-mailbox", "/user-service/registrationConfirm");
        String journey = read(repoRoot().resolve("ops/k6/journey.js"));
        assertThat(journeyOnly).as("여정만 부르는 경로는 실제로 journey.js 에 있다").allMatch(journey::contains);
        List<String> unknown = k6.stream().filter(p -> !serverToServer.contains(p) && !journeyOnly.contains(p))
                .filter(p -> browser.stream().noneMatch(b -> b.equals(p) || b.startsWith(p) && p.endsWith("/")))
                .toList();
        assertThat(unknown).as("화면이 부르지 않는 경로 — 화면의 주소(util/api.js 등)로 맞춘다").isEmpty();

        TreeSet<String> prefixes = com.project.common.config.EdgeRoutingGuardTest.gatewayPrefixes();
        assertThat(k6).allSatisfy(p -> assertThat(prefixes).as(p).contains(p.replaceFirst("^(/[^/]+).*$", "$1")));
    }

    @Test
    @DisplayName("🔴 응답이 JSON 인지 늘 본다 · 시작 전에 HTML(프론트로 간 API)이면 멈춘다 — 상태 코드만 보면 index.html 200 이 성공이다")
    void scenariosRequireJson() throws IOException {
        String lib = read(repoRoot().resolve("ops/k6/lib.js"));
        assertThat(lib).contains("not_json").contains("application/json").contains("export function homeOrFail");
        for (String s : List.of("browse.js", "order.js", "spike.js")) {
            assertThat(read(repoRoot().resolve("ops/k6/" + s))).as(s).contains("not_json: ['count<1']");
        }
        assertThat(read(repoRoot().resolve("ops/k6/browse.js"))).contains("homeOrFail(");
        assertThat(read(repoRoot().resolve("ops/k6/order.js"))).contains("homeOrFail(")
                // 계정 하나는 VU 하나 — 리프레시 토큰이 회전한다
                // [JA] アカウント一つは VU 一つ — リフレッシュトークンがローテーションする
                .contains("maxVUs: USERS").contains("'Idempotency-Key': idempotencyKey()").contains("paymentMethod: 'cash'");
    }

    @Test
    @DisplayName("🔴 로그인하는 시나리오의 setup 상한은 계정마다 간격 1.1초 + 로그인 응답 — 예전 USERS × 1.2 + 60 은 100명에서 180초로 order 천장이 첫 계단 전에 멈췄다(2026-11-23)")
    void loginSetupTimeoutCoversLoginLatency() throws IOException {
        String lib = read(repoRoot().resolve("ops/k6/lib.js"));
        // 간격은 clients.js loginPlan — 가장 느린 경우(LOGIN_IPS=0, 한 IP)의 값을 덮어야 한다(2026-11-25 로그인 IP 나눔)
        // [JA] 間隔は clients.js の loginPlan — 最も遅い場合(LOGIN_IPS=0、IP 一つ)の値を覆う必要がある(2026-11-25 ログイン IP の分散)
        Matcher pace = Pattern.compile("waitSeconds: i >= per \\? ([0-9.]+) : 0").matcher(read(repoRoot().resolve("ops/k6/clients.js")));
        assertThat(pace.find()).as("loginPlan 의 한 IP 간격").isTrue();
        Matcher per = Pattern.compile("export const LOGIN_SECONDS_PER_USER = ([0-9.]+);").matcher(lib);
        assertThat(per.find()).as("계정마다의 상한").isTrue();
        // 간격 + 로그인 응답(실습 실측 약 0.7초 이상) — 간격만큼만 주면 응답 시간이 그대로 넘친다
        // [JA] 間隔 + ログインの応答(実習の実測で約 0.7 秒以上) — 間隔だけ与えると応答時間の分がそのまま溢れる
        assertThat(Double.parseDouble(per.group(1))).isGreaterThanOrEqualTo(Double.parseDouble(pace.group(1)) + 1.5);
        assertThat(lib).contains("Math.ceil(users * LOGIN_SECONDS_PER_USER) + 60");
        for (String s : k6Files()) {
            String src = read(repoRoot().resolve("ops/k6/" + s));
            Matcher logins = Pattern.compile("loginSessions\\(password, ([A-Za-z_.]+),").matcher(src);
            if (logins.find()) {
                // 상한은 로그인하는 계정 수로 — 그 수 자체(connections 는 PLAN.sessions = 연결 + 탐침 몫) 또는 그보다 큰 USERS
                // [JA] 上限はログインするアカウント数で — その数そのもの(connections は PLAN.sessions = 接続 + 探針の分)か、それより大きい USERS
                Matcher timeout = Pattern.compile("setupTimeout: loginSetupTimeout\\(([A-Za-z_.]+)\\)").matcher(src);
                assertThat(timeout.find()).as(s + " — setup 상한은 loginSetupTimeout 으로").isTrue();
                assertThat(timeout.group(1)).as(s + " — 상한의 계정 수 = 로그인하는 계정 수(또는 USERS)").isIn(logins.group(1), "USERS");
            }
        }
    }

    private static List<String> k6Files() throws IOException {
        try (Stream<Path> s = Files.list(repoRoot().resolve("ops/k6"))) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".js") && !n.equals("lib.js")).sorted().toList();
        }
    }

    @Test
    @DisplayName("🔴 order 는 입금 안내가 성공한 주문만 취소한다 — 실패한 주문의 취소는 400 이라 한 번의 실패가 두 번 세어졌다")
    void orderCancelsOnlyAwaitingDeposit() throws IOException {
        String order = read(repoRoot().resolve("ops/k6/order.js"));
        Matcher start = Pattern.compile("const (\\w+) = ok\\(send\\('POST', '/order-service/api/order/payment/bank-transfer/start'")
                .matcher(order);
        assertThat(start.find()).as("입금 안내의 결과를 담는다").isTrue();
        assertThat(order).as("취소는 그 결과가 참일 때만")
                .containsPattern("if \\(" + start.group(1) + "\\) \\{\\s*ok\\(send\\('POST', '/order-service/api/order/payment/bank-transfer/cancel'");
        assertThat(order.split("bank-transfer/cancel", -1)).as("취소를 부르는 곳은 하나").hasSize(2);
    }

    @Test
    @DisplayName("🔴 데이터 규모 모드의 id 범위 기본값 = ops/44 의 ID_OFFSET 기본값 · 이름 검색어는 생성기 상품 이름에 있다")
    void scaleModeMatchesTheCatalogGenerator() throws IOException {
        Matcher ops44 = Pattern.compile("ID_OFFSET=\"\\$\\{ID_OFFSET:-(\\d+)}\"").matcher(read(repoRoot().resolve("ops/44-bulk-catalog.sh")));
        assertThat(ops44.find()).as("ops/44 의 ID_OFFSET 기본값").isTrue();
        String browse = read(repoRoot().resolve("ops/k6/browse.js"));
        Matcher k6 = Pattern.compile("__ENV\\.PRODUCT_ID_OFFSET \\|\\| (\\d+)").matcher(browse);
        assertThat(k6.find()).as("browse.js 의 PRODUCT_ID_OFFSET 기본값").isTrue();
        assertThat(k6.group(1)).as("어긋나면 상세가 전부 없는 상품(400)").isEqualTo(ops44.group(1));

        Matcher terms = Pattern.compile("NAME_TERMS = \\[([^\\]]+)]", Pattern.DOTALL).matcher(browse);
        assertThat(terms.find()).isTrue();
        String generator = read(repoRoot().resolve("ops/tools/generate-catalog-data.py"));
        Matcher term = Pattern.compile("'([^']+)'").matcher(terms.group(1));
        int n = 0;
        while (term.find()) {
            n++;
            assertThat(generator).as("이름 검색어 %s — 생성기 TAXONOMY 의 명사에 없으면 결과 0건을 잰다", term.group(1))
                    .contains(term.group(1));
        }
        assertThat(n).isGreaterThan(5);
    }

    /** ops/k6 의 순수 모듈 하나를 node 로 돌린다(ESM — .mjs 로 복사해 불러온다, 이름 s). 출력을 돌려준다. */
    // [JA] ops/k6 の純粋なモジュール一つを node で動かす(ESM — .mjs にコピーして読み込む、名前 s)。出力を返す。
    private String node(String body) throws Exception {
        return node("spread", body);
    }

    private String node(String module, String body) throws Exception {
        Path mod = tmp.resolve(module + ".mjs");
        Files.copy(repoRoot().resolve("ops/k6/" + module + ".js"), mod, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        // 모듈이 이웃 모듈을 불러올 수 있게(product-pick → edge-plan) — 순수 모듈 몇 개만 ESM 으로 곁에 둔다
        // [JA] モジュールが隣のモジュールを読み込めるように(product-pick → edge-plan) — 純粋なモジュールいくつかだけ ESM として横に置く
        Files.writeString(tmp.resolve("package.json"), "{\"type\":\"module\"}");
        for (String sibling : List.of("edge-plan")) {
            Files.copy(repoRoot().resolve("ops/k6/" + sibling + ".js"), tmp.resolve(sibling + ".js"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        Path script = tmp.resolve("check.mjs");
        Files.writeString(script, "import * as s from './" + module + ".mjs';\n" + body, StandardCharsets.UTF_8);
        Process p = new ProcessBuilder("node", script.toString()).directory(tmp.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertThat(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0).as(out).isTrue();
        return out;
    }

    private static boolean hasNode() {
        try {
            return new ProcessBuilder("node", "--version").start().waitFor(20, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    @Test
    @DisplayName("🔴 SPREAD — 검색 조합을 넓혀 캐시 밖을 잰다: 이름 검색은 쪽마다 다른 주소 · 필터 검색은 거의 겹치지 않는다 · 끄면 예전 주소 그대로")
    void spreadWidensSearchCombinations() throws Exception {
        // 🐛 2026-10-19 100만 회차(docs/83 §5): 조합이 카테고리 × 50쪽 · 이름 검색어 16개뿐이라 첫 1분 반 뒤로는 search_cache 에서 나왔다
        // [JA] 🐛 2026-10-19 100 万回目(docs/83 §5): 組み合わせがカテゴリ × 50 ページ · 名前の検索語 16 個だけで、最初の 1 分半以降は search_cache から出ていた
        assumeTrue(hasNode(), "node 가 없다");
        String out = node("""
                const terms = Array.from({ length: 16 }, (_, i) => 't' + i);
                const draw = (n, f) => new Set(Array.from({ length: n }, f)).size;
                const name1 = draw(3000, () => s.nameSearchPath(terms[Math.floor(Math.random() * 16)], 1));
                const name50 = draw(3000, () => s.nameSearchPath(terms[Math.floor(Math.random() * 16)], 50));
                const deep50 = draw(3000, () => s.deepSearchPath('c' + Math.floor(Math.random() * 6), 50));
                const deep1000 = draw(3000, () => s.deepSearchPath('c' + Math.floor(Math.random() * 6), 1000));
                const facets = { colors: ['Black', 'Navy Blue', '', null], sizes: ['M', '', 'XL'] };
                const filters = Array.from({ length: 3000 }, () => s.filterSearchPath('c1', facets));
                const bad = filters.filter((u) => {
                  const q = new URLSearchParams(u.split('?')[1]);
                  const low = Number(q.get('lowPrice')), high = Number(q.get('highPrice'));
                  return !(low >= 0 && low <= 200 && high - low >= 20 && high - low <= 500)
                    || (q.has('color') && !['Black', 'Navy Blue'].includes(q.get('color')))
                    || (q.has('size') && !['M', 'XL'].includes(q.get('size')))
                    || q.get('page') !== '1' || q.get('category') !== 'c1';
                }).length;
                const withColor = filters.filter((u) => u.includes('&color=')).length;
                const pages = Array.from({ length: 3000 }, () => Number(new URLSearchParams(s.nameSearchPath('x', 50).split('?')[1]).get('page')));
                const firstOnlyFilters = Array.from({ length: 500 }, () => s.nameSearchPath('x', 50))
                  .every((u) => u.includes('&page=1&') === u.endsWith('includeFilters=true'));
                console.log(JSON.stringify({ name1, name50, deep50, deep1000, filtersDistinct: new Set(filters).size, bad, withColor,
                  minPage: Math.min(...pages), maxPage: Math.max(...pages), firstOnlyFilters,
                  oldName: s.nameSearchPath('Olive Oil', 1), oldDeep: s.deepSearchPath('42', 2, () => 0.99),
                  noFacets: s.filterSearchPath('c1', null, () => 0) }));
                """);
        assertThat(out)
                .as("끄면(쪽 1) 이름 검색 조합은 검색어 수 그대로 — 예전 주소").contains("\"name1\":16")
                .as("예전 이름 검색 주소").contains("\"oldName\":\"/catalog-service/api/search?search=Olive%20Oil&page=1&pageSize=10&includeFilters=true\"")
                .as("깊은 쪽은 화면(browse.jsx)처럼 메뉴를 받지 않는다 — 🐛 2026-10-21 전에는 빠져 서버 기본값(true)으로 메뉴를 기다렸다")
                .contains("\"oldDeep\":\"/catalog-service/api/search?category=42&page=2&pageSize=10&includeFilters=false\"")
                .as("가격대 · 색상 · 사이즈는 범위 · 필터 메뉴 안").contains("\"bad\":0")
                .contains("\"minPage\":1,\"maxPage\":50").contains("\"firstOnlyFilters\":true")
                .as("필터 메뉴가 없으면 가격대만").contains("\"noFacets\":\"/catalog-service/api/search?category=c1&lowPrice=0&highPrice=20&page=1&pageSize=10&includeFilters=true\"");
        Matcher n = Pattern.compile("\"name50\":(\\d+),\"deep50\":(\\d+),\"deep1000\":(\\d+),\"filtersDistinct\":(\\d+),\"bad\":0,\"withColor\":(\\d+)").matcher(out);
        assertThat(n.find()).as(out).isTrue();
        assertThat(Integer.parseInt(n.group(1))).as("이름 검색 3,000번 — 16 × 50쪽 = 800 조합을 거의 다 쓴다").isGreaterThan(700);
        assertThat(Integer.parseInt(n.group(2))).as("깊은 쪽 50 — 6 × 49 = 294 가 상한(예전 회차)").isLessThanOrEqualTo(294);
        assertThat(Integer.parseInt(n.group(3))).as("깊은 쪽 1000 — 6 × 999 조합에 3,000번이면 기대 2,358(겹침은 생일 문제만큼)").isGreaterThan(2200);
        assertThat(Integer.parseInt(n.group(4))).as("필터 검색 3,000번이 거의 겹치지 않는다").isGreaterThan(2900);
        assertThat(Integer.parseInt(n.group(5))).as("색상은 절반쯤").isBetween(1200, 1800);

        String browse = read(repoRoot().resolve("ops/k6/browse.js"));
        assertThat(browse).as("SPREAD 의 기본값 — 깊은 쪽 1000 · 이름 검색 50쪽, 필터 검색은 주어야만")
                .contains("__ENV.DEEP_PAGES || (SPREAD ? 1000 : SCALE ? 50 : 2)")
                .contains("__ENV.NAME_PAGES || (SPREAD ? 50 : 1)")
                .contains("__ENV.FILTER_SEARCH || 0")
                .contains("nameSearchPath(pick(NAME_TERMS), NAME_PAGES)").contains("deepSearchPath(category, DEEP_PAGES)")
                .contains("'http_req_duration{name:filter_search}'").contains("'filter_search', 'product'");
        assertThat(read(repoRoot().resolve("ops/k6/spike.js"))).as("spike 도 엔드포인트별 오류 수에").contains("'filter_search', 'product'");
    }

    @Test
    @DisplayName("🔴 mixed — browse 그대로 + 로그인 사용자의 리뷰 쓰기(화면과 같은 multipart) · 받은 상품만 확인이 켜져 있으면 시작 전에 멈춘다")
    void mixedScenarioWritesReviewsWhileBrowsing() throws Exception {
        // 리뷰마다 catalog 의 updateRating 이 불린다(예전에는 search_cache · 필터 메뉴 캐시를 통째로 비웠다) — 읽기만 하는 browse 는 이 경로를 지나지 않는다
        // [JA] レビューごとに catalog の updateRating が呼ばれる(以前は search_cache · フィルターメニューのキャッシュを丸ごと空にしていた) — 読むだけの browse はこの経路を通らない
        String mixed = read(repoRoot().resolve("ops/k6/mixed.js"));
        assertThat(mixed).as("browse 의 시나리오 · setup 을 그대로")
                .contains("import { browse, setup as browseSetup, options as browseOptions, coldProductId, PRODUCTS } from './browse.js'")
                .contains("browse: Object.assign({}, browseScenario, { exec: 'browse' })")
                .as("리뷰는 일정한 도착률로 browse 가 도는 내내").contains("executor: 'constant-arrival-rate'").contains("rate: REVIEW_RATE")
                .contains("duration: `${totalSeconds(browseScenario.stages)}s`")
                .as("화면(Review.jsx)과 같은 모양 — multipart, 부분 review 는 JSON")
                .contains("`${GATEWAY}/user-service/api/review/add/${encodeURIComponent(productId)}`")
                .contains("{ review: http.file(JSON.stringify(body), 'review.json', 'application/json') }")
                .contains("delete headers['Content-Type']")
                .as("시작 전 확인").contains("probe.status === 403").contains("./ops/53-load-k6.sh reviews open")
                .contains("loginSessions(password, REVIEW_VUS, ID_OFFSET)").contains("not_json: ['count<1']");
        assertThat(read(repoRoot().resolve("ops/k6/lib.js")))
                .as("order 와 같은 로그인").contains("export function loginSessions(password, users, offset)");
        assertThat(read(repoRoot().resolve("ops/k6/order.js"))).contains("loginSessions(password, USERS, ID_OFFSET)");

        // 엔드포인트별 오류 목록 = browse 의 목록 + 리뷰 · 로그인
        // [JA] エンドポイント別のエラー一覧 = browse の一覧 + レビュー · ログイン
        Matcher b = Pattern.compile("errorThresholds\\(\\[(.*?)\\]\\)", Pattern.DOTALL).matcher(read(repoRoot().resolve("ops/k6/browse.js")));
        assertThat(b.find()).isTrue();
        Matcher names = Pattern.compile("BROWSE_NAMES = \\[(.*?)\\]", Pattern.DOTALL).matcher(mixed);
        assertThat(names.find()).isTrue();
        assertThat(matches(names.group(1), "'([a-z_]+)'")).as("browse 의 이름이 늘면 mixed 도").isEqualTo(matches(b.group(1), "'([a-z_]+)'"));
        assertThat(mixed).contains("errorThresholds([...BROWSE_NAMES, 'review_add', 'signin', 'token_refresh'])");

        if (hasNode()) {
            assertThat(node("durations", "console.log(s.totalSeconds([{duration:'1m'},{duration:'2m'},{duration:'1m30s'},{duration:'30s'},{duration:'500ms'}]))"))
                    .as("단계 합 — 1m + 2m + 1m30s + 30s + 0.5s").isEqualTo("301");
        }

        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1000000", "REVIEW_RATE", "2"), "mixed");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).contains("REVIEW_RATE=2").contains("mixed.js");
        assertThat(read(tmp.resolve("k6.env"))).as("데모 비밀번호는 환경 변수로").contains("DEMO_PASSWORD=S3cret-demo-pw!9");
        assertThat(r.out()).as("길이만").contains("パスワード 16文字").doesNotContain("S3cret");
        Run rep = run(Map.of(), "report");
        assertThat(rep.out()).contains("レビュー書き込み: 毎秒 2");
        Run bad = run(Map.of("GATEWAY", "https://shop.lab", "REVIEW_RATE", "1; rm -rf /"), "mixed");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("REVIEW_RATE は数字");
    }

    @Test
    @DisplayName("🔴 evict — 로그인 세션 → browse 로 캐시 압력 → 끝에 세션마다 갱신(400 = 쫓겨남 · 429 는 다시) · 실습에서만")
    void evictScenarioCountsLostSessions() throws Exception {
        // docs/120 §8-1 — 캐시층을 떼기 전후로 같은 압력에 세션이 몇 개 쫓겨나는지. 429(유입 제한)를 쫓겨남으로 세면 재현이 거짓 양성이다
        // [JA] キャッシュ層を分ける前後で同じ圧力にセッションがいくつ追い出されるか。429(流入制限)を追い出しと数えると再現が偽陽性になる
        String evict = read(repoRoot().resolve("ops/k6/evict.js"));
        assertThat(evict)
                .contains("import { browse, setup as browseSetup, options as browseOptions, PRODUCTS } from './browse.js'")
                .contains("loginSessions(password, USERS, ID_OFFSET)")
                .as("쫓겨남 = 400 · 401 만").contains("session.lastStatus === 400 || session.lastStatus === 401")
                .as("429 는 쉬고 다시").contains("if (session.lastStatus !== 429) {")
                .as("판정 — 잃은 세션 · 모르는 세션이 있으면 99").contains("session_lost: ['count<1']").contains("session_unknown: ['count<1']")
                .contains("export function teardown(data)");
        Matcher b = Pattern.compile("errorThresholds\\(\\[(.*?)\\]\\)", Pattern.DOTALL).matcher(read(repoRoot().resolve("ops/k6/browse.js")));
        assertThat(b.find()).isTrue();
        Matcher names = Pattern.compile("BROWSE_NAMES = \\[(.*?)\\]", Pattern.DOTALL).matcher(evict);
        assertThat(names.find()).isTrue();
        assertThat(matches(names.group(1), "'([a-z_]+)'")).as("browse 의 이름이 늘면 evict 도").isEqualTo(matches(b.group(1), "'([a-z_]+)'"));
        String lib = read(repoRoot().resolve("ops/k6/lib.js"));
        assertThat(lib.indexOf("session.lastStatus = res.status;")).as("갱신 결과의 상태 코드를 실패로 돌아가기 전에 남긴다")
                .isPositive().isLessThan(lib.indexOf("if (res.status !== 200 || !access) {\n    return false;"));

        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run prod = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1000000", "FAKE_URL", "https://www.ysyproject.com"), "evict");
        assertThat(prod.code()).isNotZero();
        assertThat(tmp.resolve("k6.calls")).as("운영에서는 k6 를 돌리지 않는다").doesNotExist();
        Run unknown = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1000000", "FAKE_URL", ""), "evict");
        assertThat(unknown.code()).as("실습인지 모르는 클러스터(APP_PUBLIC_URL 빈 값)도 멈춘다").isNotZero();
        assertThat(unknown.out()).contains("APP_PUBLIC_URL が空だ");
        assertThat(tmp.resolve("k6.calls")).doesNotExist();
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1000000", "SPREAD", "1"), "evict");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).contains("SPREAD=1").contains("evict.js");
        assertThat(read(tmp.resolve("k6.env"))).as("데모 비밀번호는 환경 변수로").contains("DEMO_PASSWORD=S3cret-demo-pw!9");
    }

    @Test
    @DisplayName("🔴 reviews open · default — 실습 클러스터에서만 user-service 의 '받은 상품만' 확인을 끄고 되돌린다")
    void reviewsSwitchOnlyOnLabCluster() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "reviews", "open");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタだ");
        assertThat(tmp.resolve("kubectl.log")).as("운영에는 바꾸는 명령을 보내지 않는다").satisfies(p ->
                assertThat(Files.exists(p) ? read(p) : "").doesNotContain("set env"));

        Run open = run(Map.of(), "reviews", "open");
        assertThat(open.code()).as(open.out()).isZero();
        assertThat(read(tmp.resolve("kubectl.log"))).contains("set env deploy/user-service REVIEW_REQUIRE_PURCHASE=false")
                .contains("rollout status deploy/user-service");
        Run back = run(Map.of(), "reviews", "default");
        assertThat(back.code()).as(back.out()).isZero();
        assertThat(read(tmp.resolve("kubectl.log"))).contains("set env deploy/user-service REVIEW_REQUIRE_PURCHASE-");
        assertThat(read(repoRoot().resolve("user-service/src/main/java/com/project/userservice/service/ReviewService.java")))
                .as("끄는 이름이 실제 설정과 같다(REVIEW_REQUIRE_PURCHASE → review.require-purchase)").contains("${review.require-purchase:true}");
    }

    @Test
    @DisplayName("🔴 contention — 모든 VU 가 같은 순간에 주문하고 함께 취소한다 · 받아진 주문 ≤ 재고(회차마다) · 재고 부족 400 은 실패가 아니다")
    void contentionBuysTheSameSkuAtOnce() throws Exception {
        String c = read(repoRoot().resolve("ops/k6/contention.js"));
        assertThat(c).as("계정 하나 = VU 하나, 회차마다 한 번").contains("executor: 'per-vu-iterations'").contains("iterations: ROUNDS")
                .as("초과 판매는 임계값").contains("perRound[`contention_accepted{round:${r}}`] = [`count<=${STOCK}`]")
                .contains("contention_refused: ['count<1']").contains("contention_errors: ['count<1']")
                .as("재고 부족 거절은 http_req_failed 에 넣지 않는다").contains("http.expectedStatuses(200, 400)")
                .as("준비는 회차 전, 몰리는 것은 주문부터").containsSubsequence("'cart_save'", "waitUntil(w.start)", "'order_create'",
                        "'bank_transfer_start'", "waitUntil(w.release)", "'bank_transfer_cancel'", "'cart_remove'")
                .as("해제 뒤에 받아진 것은 늦음 — 남이 돌려준 재고").contains("(Date.now() <= w.release ? accepted : late)")
                .as("재고는 stock set 이 맞춘다").contains("./ops/53-load-k6.sh stock set");
        assertThat(read(repoRoot().resolve("order-service/src/main/java/com/project/order_service/service/OrderService.java")))
                .as("재고 부족 문구가 분류의 근거와 같다").contains("\"재고가 부족해 주문하지 못했습니다: \"");

        if (hasNode()) {
            assertThat(node("contention-plan", """
                    const a = s.roundWindow(1000, 0, 20, 10), b = s.roundWindow(1000, 2, 20, 10);
                    console.log([a.start, a.release, b.start, b.release].join(','));
                    console.log([s.classify(200, ''), s.classify(400, '{"message":"재고가 부족해 주문하지 못했습니다: 셔츠(M) 남은 수량 0개"}'),
                      s.classify(400, '{"message":"입금 대기 주문이 너무 많습니다"}'), s.classify(503, ''), s.classify(0, null),
                      s.classify(400, JSON.stringify({ message: '재고가 부족해' }).replace(/[\\u0080-\\uffff]/g,
                        (ch) => '\\\\u' + ch.charCodeAt(0).toString(16).padStart(4, '0')))].join(','));
                    console.log(JSON.stringify([s.verdict(20, 23), s.verdict(20, 17), s.verdict(20, 20)]));
                    """)).isEqualTo("""
                    1000,21000,61000,81000
                    ok,short,refused,error,error,short
                    [{"oversold":3,"unsold":0},{"oversold":0,"unsold":3},{"oversold":0,"unsold":0}]""");
        }

        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "CONTENTION_PRODUCT", "1000123", "STOCK", "20", "ROUNDS", "2", "USERS", "50"), "contention");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).contains("CONTENTION_PRODUCT=1000123").contains("STOCK=20").contains("ROUNDS=2")
                .contains("contention.js");
        assertThat(read(tmp.resolve("k6.env"))).as("로그인한다 — 데모 비밀번호는 환경 변수로").contains("DEMO_PASSWORD=S3cret-demo-pw!9");
        Run bad = run(Map.of("GATEWAY", "https://shop.lab", "CONTENTION_PRODUCT", "1;drop", "STOCK", "20"), "contention");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("CONTENTION_PRODUCT は数字");
    }

    @Test
    @DisplayName("🔴 report — 재고 경합 회차는 회차마다 받아진 주문을 재고와 견준다(초과 판매 · 덜 팔림)")
    void reportComparesAcceptedWithStock() throws Exception {
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        Path run1 = Files.createDirectories(tmp.resolve("results").resolve("contention-20261020T100000Z"));
        Files.writeString(run1.resolve("meta.txt"), """
                scenario=contention
                git=cccc3333
                users=50 id_offset=0 rate=default stages=default duration=default
                contention_product=1000123 stock=20 rounds=3 hold_seconds=20
                exit=99
                """);
        Files.writeString(run1.resolve("summary.json"), """
                {"metrics":{"http_reqs":{"count":900,"rate":10},"http_req_failed":{"value":0},
                "contention_accepted{round:0}":{"count":20},"contention_accepted{round:1}":{"count":23},"contention_accepted{round:2}":{"count":18},
                "contention_short_create{round:0}":{"count":30},"contention_short_create{round:1}":{"count":27},
                "contention_late{round:2}":{"count":1},"contention_short_start":{"count":2},"contention_refused":{"count":0}}}
                """);
        Run rep = run(Map.of(), "report");
        assertThat(rep.code()).as(rep.out()).isZero();
        assertThat(rep.out()).contains("在庫の競合: 商品 1000123 · 在庫 20 · ユーザー 50 · 回 3")
                .contains("回 0: 受付 20 = 在庫 · 在庫不足の拒否 30 · 遅れ 0")
                .contains("回 1: 受付 23 ← 過剰販売 3 · 在庫不足の拒否 27")
                .contains("回 2: 受付 18 (売れ残り 2) · 在庫不足の拒否 0 · 遅れ 1")
                .contains("入金案内での在庫不足 2").contains("order_stock_hold_total");
    }

    @Test
    @DisplayName("🔴 stock set · restore — 실습 클러스터에서만, SKU 하나인 상품의 수량을 맞추고 처음 값을 남겼다가 되돌린다")
    void stockOnlyOnLabClusterAndRestorable() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path dir = tmp.resolve("stock");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com", "STOCK_DIR", dir.toString()), "stock", "set", "20");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタだ");
        assertThat(tmp.resolve("kubectl.log")).satisfies(p -> assertThat(Files.exists(p) ? read(p) : "").doesNotContain("UPDATE"));

        Run set = run(Map.of("STOCK_DIR", dir.toString()), "stock", "set", "20");
        assertThat(set.code()).as(set.out()).isZero();
        String log = read(tmp.resolve("kubectl.log"));
        assertThat(log).as("상품을 고르지 않으면 SKU 하나인 것").contains("HAVING count(*) = 1")
                .contains("UPDATE product.product_size s SET quantity = 20").contains("k.product_id = 1000123")
                .doesNotContain("UPDATE product.stock_reservation");
        assertThat(read(dir.resolve("1000123.saved"))).isEqualTo("11=7\n12=3\n");
        assertThat(set.out()).contains("CONTENTION_PRODUCT=1000123 STOCK=20 USERS=50 ./ops/53-load-k6.sh contention")
                .contains("stock restore 1000123");

        Run held = run(Map.of("STOCK_DIR", dir.toString(), "FAKE_HELD", "3"), "stock", "set", "15", "1000123");
        assertThat(held.out()).contains("生きている予約が 3個");
        assertThat(read(dir.resolve("1000123.saved"))).as("두 번 set 해도 처음 값").isEqualTo("11=7\n12=3\n");
        Run release = run(Map.of("STOCK_DIR", dir.toString(), "FAKE_HELD", "3", "RELEASE_HELD", "1"), "stock", "set", "15", "1000123");
        assertThat(release.code()).as(release.out()).isZero();
        assertThat(read(tmp.resolve("kubectl.log"))).contains("UPDATE product.stock_reservation SET status = 'RELEASED'");

        Run two = run(Map.of("STOCK_DIR", dir.toString(), "FAKE_SKUS", "2"), "stock", "set", "20", "1000999");
        assertThat(two.code()).isNotZero();
        assertThat(two.out()).contains("SKU が 2個");
        Run inject = run(Map.of("STOCK_DIR", dir.toString()), "stock", "set", "20", "1;drop table x");
        assertThat(inject.code()).isNotZero();
        assertThat(inject.out()).contains("商品 id は数字");

        Run back = run(Map.of("STOCK_DIR", dir.toString()), "stock", "restore", "1000123");
        assertThat(back.code()).as(back.out()).isZero();
        assertThat(read(tmp.resolve("kubectl.log"))).contains("SET quantity = 7 WHERE size_id = 11").contains("SET quantity = 3 WHERE size_id = 12");
        assertThat(dir.resolve("1000123.saved")).doesNotExist();
    }

    /** {@code http.<메서드>(} 부터 짝이 맞는 {@code )} 까지 — 여러 줄 호출의 인자 전체. [JA] 呼び出しの引数全体(括弧の対応で切る)。 */
    private static List<String> httpCalls(String js) {
        List<String> calls = new ArrayList<>();
        Matcher m = Pattern.compile("\\bhttp\\.(get|post|put|del|patch|request|batch|asyncRequest)\\(").matcher(js);
        while (m.find()) {
            int depth = 1, i = m.end();
            while (i < js.length() && depth > 0) {
                char c = js.charAt(i++);
                if (c == '(') depth++;
                else if (c == ')') depth--;
            }
            calls.add(js.substring(m.start(), i));
        }
        return calls;
    }

    @Test
    @DisplayName("🔴 합성 요청 표시 — k6 · limit-run · blackbox 의 모든 요청에 X-Synthetic(지표 태그 traffic=synthetic 으로 손님과 가른다, docs/118)")
    void everySyntheticRequestCarriesTheMarker() throws Exception {
        String lib = read(repoRoot().resolve("ops/k6/lib.js"));
        assertThat(lib).as("공통 머리에 표시 — 이름은 SYNTHETIC(기본 k6)").contains("export const SYNTHETIC = __ENV.SYNTHETIC || 'k6';")
                .containsPattern("export const BASE_HEADERS = \\{\\n  'X-Synthetic': SYNTHETIC,");
        int checked = 0;
        try (Stream<Path> files = Files.list(repoRoot().resolve("ops/k6"))) {
            for (Path f : files.filter(x -> x.toString().endsWith(".js")).sorted().toList()) {
                String js = read(f);
                // 머리 객체를 그 자리에서 만들면 표시가 그 안에 있어야 한다 · 파일의 머리 상수도
                // [JA] ヘッダーオブジェクトをその場で作るなら印がその中になければならない · ファイルのヘッダー定数も
                Matcher lit = Pattern.compile("headers: \\{[^}]*\\}|const HEADERS = \\{[^}]*\\}").matcher(js);
                while (lit.find()) {
                    assertThat(lit.group()).as(f.getFileName() + " — 머리를 새로 만들면서 X-Synthetic 을 빠뜨렸다").contains("'X-Synthetic'");
                }
                // 모든 호출은 머리를 싣는다 — 공통 머리(baseHeaders · authHeaders · HEADERS)를 거친 headers · params · 미리 만든 요청 묶음
                // [JA] すべての呼び出しはヘッダーを載せる — 共通ヘッダーを通した headers · params · 先に作ったリクエストの束
                for (String call : httpCalls(js)) {
                    checked++;
                    assertThat(call).as(f.getFileName() + " — 머리 없는 요청은 손님으로 집계된다: " + call.lines().findFirst().orElse(""))
                            .containsAnyOf("headers", "params", "reqs");
                }
            }
        }
        assertThat(checked).as("호출을 찾았다").isGreaterThan(15);
        assertThat(read(repoRoot().resolve("ops/tools/limit-run.py"))).contains("\"X-Synthetic\": \"limit-run\"");
        assertThat(read(repoRoot().resolve("ops/tools/search-eval.py"))).as("골든 셋 36질의도 손님이 아니다").contains("\"X-Synthetic\": \"search-eval\"");
        String blackbox = read(repoRoot().resolve("observability/blackbox.yml"));
        assertThat(Pattern.compile("(?m)^        X-Synthetic: [a-z-]+").matcher(blackbox).results().count())
                .as("blackbox 모듈마다(탐침은 손님이 아니다)").isEqualTo(Pattern.compile("(?m)^    prober: http$").matcher(blackbox).results().count());
    }

    /** 게이트웨이 · 서비스를 치는 셸 curl 의 대상(액추에이터만 치는 것은 SLI 밖). [JA] ゲートウェイ · サービスを叩く curl の宛先 */
    private static final Pattern SHELL_TARGET = Pattern.compile("\\$\\{?GATEWAY|localhost:8000|-service/api/|\\$\\{?SYNC_URL|localhost:\\$port");

    @Test
    @DisplayName("🔴 셸 스크립트의 curl 도 표시(docs/118 2단계) — 게이트웨이 · 서비스를 치는 curl 은 X-Synthetic 을 싣거나 그것을 단 CURL 배열을 쓴다")
    void shellCurlsToGatewayCarryTheMarker() throws IOException {
        List<String> missing = new ArrayList<>();
        int checked = 0;
        List<Path> scripts = new ArrayList<>();
        try (Stream<Path> a = Files.list(repoRoot().resolve("ops")); Stream<Path> b = Files.list(repoRoot().resolve("ops/tools"))) {
            Stream.concat(a, b).filter(f -> f.toString().endsWith(".sh")).sorted().forEach(scripts::add);
        }
        for (Path f : scripts) {
            String sh = read(f);
            boolean arrayMarked = Pattern.compile("(?m)^\\s*CURL=\\(curl [^)]*-H 'X-Synthetic: ops'").matcher(sh).find();
            String[] lines = sh.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                StringBuilder stmt = new StringBuilder(lines[i]);
                int j = i;
                while (lines[j].stripTrailing().endsWith("\\") && j + 1 < lines.length) {
                    stmt.append(' ').append(lines[++j]);
                }
                String st = stmt.toString();
                i = j;
                if (st.stripLeading().startsWith("#") || st.contains("/actuator/") || !SHELL_TARGET.matcher(st).find()) {
                    continue;
                }
                boolean rawCurl = Pattern.compile("(^|[\\s(|$\"'])curl\\s").matcher(st).find();
                boolean arrayCurl = st.contains("${CURL[@]}");
                if (!rawCurl && !arrayCurl) {
                    continue;
                }
                checked++;
                boolean ok = st.contains("X-Synthetic: ops") || (arrayCurl && !rawCurl && arrayMarked);
                if (!ok) {
                    missing.add(repoRoot().relativize(f) + ":" + (i + 1));
                }
            }
        }
        assertThat(missing).as("머리 없는 curl 은 손님으로 집계된다 — -H 'X-Synthetic: ops'").isEmpty();
        assertThat(checked).as("curl 을 찾았다").isGreaterThanOrEqualTo(8);
        // 파이썬이 만들어 원격에서 돌리는 curl(ops/66) — 실습 장비 스크립트라 없는 사본(포트폴리오)도 있다
        // [JA] Python が作ってリモートで回す curl(ops/66)— 実習機材のスクリプトなので無いコピーもある
        Path fleet = repoRoot().resolve("ops/66-aws-edge-fleet.sh");
        if (Files.exists(fleet)) {
            assertThat(read(fleet)).contains("-H \"X-Synthetic: ops\" ' + q(e['GATEWAY']");
        }
    }

    @Test
    @DisplayName("🔴 보내는 X-Synthetic 값은 모두 허용 목록(SyntheticTraffic.ALLOWED)에 — 오타는 조용히 손님으로 집계된다")
    void everySentMarkerValueIsAllowlisted() throws IOException {
        java.util.Set<String> sent = new TreeSet<>();
        Matcher k6 = Pattern.compile("SYNTHETIC \\|\\| '([a-z0-9-]+)'").matcher(read(repoRoot().resolve("ops/k6/lib.js")) + read(repoRoot().resolve("ops/k6/edge-cache.js")));
        while (k6.find()) {
            sent.add(k6.group(1));
        }
        for (String f : List.of("ops/tools/limit-run.py", "ops/tools/search-eval.py")) {
            Matcher m = Pattern.compile("\"X-Synthetic\": \"([a-z0-9-]+)\"").matcher(read(repoRoot().resolve(f)));
            while (m.find()) {
                sent.add(m.group(1));
            }
        }
        Matcher bb = Pattern.compile("(?m)^        X-Synthetic: ([a-z0-9-]+)").matcher(read(repoRoot().resolve("observability/blackbox.yml")));
        while (bb.find()) {
            sent.add(bb.group(1));
        }
        try (Stream<Path> a = Files.list(repoRoot().resolve("ops"))) {
            for (Path f : a.filter(x -> x.toString().endsWith(".sh")).toList()) {
                Matcher m = Pattern.compile("X-Synthetic: ([a-z0-9-]+)").matcher(read(f));
                while (m.find()) {
                    sent.add(m.group(1));
                }
            }
        }
        // 매일 시험(daily.js)은 'X-Synthetic': PROBE — PROBE 는 daily-plan.js 의 상수
        // [JA] 毎日の試験(daily.js)は 'X-Synthetic': PROBE — PROBE は daily-plan.js の定数
        assertThat(read(repoRoot().resolve("ops/k6/daily.js"))).contains("{ 'X-Synthetic': PROBE }");
        Matcher daily = Pattern.compile("export const PROBE = '([a-z0-9-]+)'").matcher(read(repoRoot().resolve("ops/k6/daily-plan.js")));
        while (daily.find()) {
            sent.add(daily.group(1));
        }
        assertThat(sent).as("찾은 값").contains("k6", "daily-load", "limit-run", "search-eval", "site-probe", "ops");
        assertThat(com.project.common.observability.SyntheticTraffic.ALLOWED).containsAll(sent);
    }

    @Test
    @DisplayName("🔴 손님 IP 흉내 — VU 마다 CF-Connecting-IP(198.18.0.0/15) · 모든 요청 머리가 그것을 거친다 · 흉내 중에는 제한 확인을 건너뛴다")
    void clientIpsReachEveryRequest() throws Exception {
        String lib = read(repoRoot().resolve("ops/k6/lib.js"));
        assertThat(lib).contains("export function baseHeaders()").contains("'CF-Connecting-IP': ip")
                .as("흉내 중에는 기본 제한을 그대로 재는 것이 목적").contains("|| CLIENT_IPS > 0) {");
        // BASE_HEADERS 를 직접 쓰는 줄은 정의 · baseHeaders() 본문 · 제한 확인(limit_probe)뿐 — 나머지 요청은 baseHeaders() 를 거친다
        // [JA] BASE_HEADERS を直接使う行は定義 · baseHeaders() の本文 · 制限確認(limit_probe)だけ — 残りのリクエストは baseHeaders() を通る
        try (Stream<Path> files = Files.list(repoRoot().resolve("ops/k6"))) {
            for (Path f : files.filter(x -> x.toString().endsWith(".js")).toList()) {
                for (String line : read(f).split("\n")) {
                    if (line.contains("BASE_HEADERS") && !line.contains("export const BASE_HEADERS = {")) {
                        assertThat(line).as(f.getFileName() + " — 손님 IP 를 잃는다: " + line.trim())
                                .containsAnyOf("limit_probe", "'CF-Connecting-IP': ip");
                    }
                }
            }
        }
        assertThat(read(repoRoot().resolve("gateway-server/src/main/java/com/project/gatewayserver/resolver/CustomUserKeyResolver.java")))
                .as("게이트웨이의 키가 이 머리를 읽는다").contains("\"CF-Connecting-IP\"");
        if (hasNode()) {
            assertThat(node("clients", """
                    console.log([s.clientIp(1, 100), s.clientIp(100, 100), s.clientIp(101, 100), s.clientIp(258, 1000),
                      s.clientIp(1, 100, 100), s.clientIp(5, 0)].join(','));
                    console.log(JSON.stringify([s.splitPart('1/2'), s.splitPart('2/2'), s.splitPart('3/2'), s.splitPart('1/17'),
                      s.splitPart('0/2'), s.splitPart('1;2')]));
                    """)).isEqualTo("""
                    198.18.0.0,198.18.0.99,198.18.0.0,198.18.1.1,198.18.0.100,
                    [{"part":1,"of":2},{"part":2,"of":2},null,null,null,null]""");
        }
    }

    @Test
    @DisplayName("🔴 로그인만 계정마다 다른 손님 IP(LOGIN_IPS, 기본 = USERS) — IP 마다 버스트 9번까지는 쉬지 않는다 · 0 이면 예전처럼 한 IP · 9개 뒤 1.1초")
    void loginSpreadsAcrossIps() throws Exception {
        // 🐛 2026-11-25 실습: setup() 은 VU 0 이라 계정 200개가 한 IP 로 로그인해 로그인 경로 제한(초당 1 · 버스트 10)에 걸렸다 —
        //    order 천장의 계단마다 약 4분, 넷이면 약 17분이 로그인이었다. [JA] 200 アカウントが一つの IP でログインし段ごとに約 4 分。
        String lib = read(repoRoot().resolve("ops/k6/lib.js"));
        assertThat(lib).contains("const plan = loginPlan(i, loginIps);").contains("login(demoEmail(offset + i), password, plan.ip)")
                .doesNotContain("if (i >= 9) {");
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "RATE", "10", "USERS", "200"), "order");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).as("기본은 계정 수만큼").contains("LOGIN_IPS=200");
        Run off = run(Map.of("GATEWAY", "https://shop.lab", "RATE", "10", "USERS", "200", "LOGIN_IPS", "0"), "order");
        assertThat(off.code()).as(off.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).contains("LOGIN_IPS=0");
        assertThat(run(Map.of("GATEWAY", "https://shop.lab", "LOGIN_IPS", "x"), "order").out()).contains("LOGIN_IPS は 0 ~ 32768");
        if (hasNode()) {
            assertThat(node("clients", """
                    const p = (i, l) => { const x = s.loginPlan(i, l); return (x.ip || '-') + '/' + x.waitSeconds; };
                    console.log([p(0, 200), p(199, 200), p(1799, 200), p(1800, 200), p(0, 2), p(17, 2), p(18, 2),
                      p(0, 0), p(8, 0), p(9, 0)].join(','));
                    """)).isEqualTo("198.18.128.0/0,198.18.128.199/0,198.18.128.199/0,198.18.128.0/0.006,198.18.128.0/0,"
                    + "198.18.128.1/0,198.18.128.0/0.55,-/0,-/0,-/1.1");
        }
    }

    @Test
    @DisplayName("🔴 SPLIT=i/n — VM 마다 RATE/n · 계정과 손님 IP 를 겹치지 않게 · START_AT 까지 기다렸다 시작 · 잘못된 값은 k6 전에 거절")
    void splitAcrossLoadVms() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "RATE", "100", "USERS", "50", "SPLIT", "2/2", "CLIENT_IPS", "200"), "browse");
        assertThat(r.code()).as(r.out()).isZero();
        String args = read(tmp.resolve("k6.args"));
        assertThat(args).contains("RATE=50").contains("ID_OFFSET=50").contains("CLIENT_IPS=200").contains("CLIENT_IP_OFFSET=200")
                .contains("SPLIT=2/2");
        Run rep = run(Map.of(), "report");
        assertThat(rep.out()).contains("負荷 VM の分担: 2/2 — 全体の到着率 100 のうちこの VM 50").contains("客 IP の模擬: 200個");

        for (Map<String, String> bad : List.of(Map.of("SPLIT", "3/2", "RATE", "100"), Map.of("SPLIT", "1/2"),
                Map.of("SPLIT", "1/3", "RATE", "100"), Map.of("SPLIT", "1/2", "RATE", "100", "STAGES", "1m:50"),
                Map.of("CLIENT_IPS", "70000"), Map.of("START_AT", "2020-01-01T00:00:00Z"))) {
            java.util.HashMap<String, String> env = new java.util.HashMap<>(bad);
            env.put("GATEWAY", "https://shop.lab");
            Files.deleteIfExists(tmp.resolve("k6.args"));
            Run b = run(env, "browse");
            assertThat(b.code()).as(bad.toString()).isNotZero();
            assertThat(tmp.resolve("k6.args")).as("k6 를 부르기 전에 " + bad).doesNotExist();
        }

        String at = java.time.Instant.now().plusSeconds(3).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        long t0 = System.nanoTime();
        Run wait = run(Map.of("GATEWAY", "https://shop.lab", "START_AT", at), "browse");
        assertThat(wait.code()).as(wait.out()).isZero();
        assertThat(wait.out()).contains("START_AT " + at + " まで待つ");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)).as("시작 시각까지 기다렸다").isGreaterThanOrEqualTo(1500);
    }

    @Test
    @DisplayName("🔴 report merge — 횟수는 더하고 실패율은 요청 수로 가중, 백분위는 VM 중 가장 나쁜 값(합칠 수 없다고 적는다)")
    void reportMergesSplitRuns() throws Exception {
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        Path results = tmp.resolve("results");
        String[][] vms = { { "browse-20261020T110000Z", "1/2", "1000", "0.01", "40", "90" }, { "browse-20261020T110001Z", "2/2", "3000", "0.03", "55", "120" } };
        for (String[] v : vms) {
            Path d = Files.createDirectories(results.resolve(v[0]));
            Files.writeString(d.resolve("meta.txt"), "scenario=browse\ngit=dddd4444\nusers=50 id_offset=0 rate=50 stages=default duration=default\n"
                    + "split=" + v[1] + " total_rate=100 start_at=2026-10-20T11:00:00Z\nexit=0\n");
            Files.writeString(d.resolve("summary.json"), "{\"metrics\":{\"http_reqs\":{\"count\":" + v[2] + ",\"rate\":10},"
                    + "\"http_req_failed\":{\"value\":" + v[3] + "},\"errors_5xx\":{\"count\":7},"
                    + "\"http_req_duration\":{\"p(95)\":" + v[4] + ",\"p(99)\":" + v[5] + "}}}");
        }
        Run m = run(Map.of(), "report", "merge", vms[0][0], vms[1][0]);
        assertThat(m.code()).as(m.out()).isZero();
        assertThat(m.out()).contains("合計: リクエスト 4,000 (毎秒 20.0").as("(10 + 90) / 4000").contains("失敗 2.50%").contains("5xx 14")
                .contains("最悪の値 — パーセンタイルは要約からまとめられない): 55 · 120ms").doesNotContain("重なるかない");
        Run one = run(Map.of(), "report", "merge", vms[0][0]);
        assertThat(one.code()).isNotZero();
        assertThat(one.out()).contains("二つ以上");
    }

    @Test
    @DisplayName("🔴 search es · default — 실습 클러스터에서만, ConfigMap 은 그대로 · 되돌릴 때 플래그 파일 경로를 매니페스트 값으로 · ES 가 없으면 거절")
    void searchSwitchOnlyOnLabCluster() throws Exception {
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "search", "es");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタだ");
        assertThat(tmp.resolve("kubectl.log")).satisfies(p -> assertThat(Files.exists(p) ? read(p) : "").doesNotContain("set env"));

        Run noEs = run(Map.of("FAKE_ES_READY", ""), "search", "es");
        assertThat(noEs.code()).isNotZero();
        assertThat(noEs.out()).contains("Elasticsearch が立ち上がっていない");
        assertThat(read(tmp.resolve("kubectl.log"))).doesNotContain("set env");

        Run es = run(Map.of(), "search", "es");
        assertThat(es.code()).as(es.out()).isZero();
        assertThat(read(tmp.resolve("kubectl.log"))).contains("set env deploy/catalog-service SEARCH_ENGINE=es FEATURE_FLAGS_FILE=")
                .contains("rollout status deploy/catalog-service").doesNotContain("patch configmap");
        assertThat(es.out()).as("색인이 비었으면 알린다").contains("インデックス(products-read)が空だ");
        Run counted = run(Map.of("FAKE_ES_COUNT", "10000000"), "search", "es");
        assertThat(counted.out()).contains("インデックス文書数: 10000000");

        Run back = run(Map.of(), "search", "default");
        assertThat(back.code()).as(back.out()).isZero();
        String manifest = read(repoRoot().resolve("k8s/41-catalog-service.yaml"));
        Matcher flagsFile = Pattern.compile("name: FEATURE_FLAGS_FILE\\s+value: \"([^\"]+)\"").matcher(manifest);
        assertThat(flagsFile.find()).isTrue();
        assertThat(read(tmp.resolve("kubectl.log"))).as("지우지 않고 매니페스트 값으로 — 지우면 플래그가 영영 꺼진다")
                .contains("SEARCH_ENGINE- FEATURE_FLAGS_FILE=" + flagsFile.group(1));
        assertThat(manifest).as("SEARCH_ENGINE 은 ConfigMap 에서만 — 지우면 그 값으로 돌아간다").doesNotContain("name: SEARCH_ENGINE");
        assertThat(read(repoRoot().resolve("k8s/10-configmap.yaml"))).contains("SEARCH_ENGINE:");

        Run label = run(Map.of("GATEWAY", "https://shop.lab", "ENGINE", "es"), "browse");
        assertThat(label.code()).as(label.out()).isZero();
        assertThat(run(Map.of(), "report").out()).contains("検索エンジン: es");
        Run bad = run(Map.of("GATEWAY", "https://shop.lab", "ENGINE", "es; rm"), "browse");
        assertThat(bad.code()).isNotZero();
    }

    // ── ② 실행기 ──────────────────────────────────────────────────────────
    // [JA] ── ② 実行器 ──

    private record Run(int code, String out) {}

    private static String gunzip(Path gz) throws IOException {
        try (java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(Files.newInputStream(gz))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix") && Files.isExecutable(Path.of("/bin/bash"));
    }

    private void exe(Path file, String body) throws IOException {
        Files.writeString(file, "#!/bin/bash\n" + body, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /** 가짜 k6(인자 · 환경을 남기고 K6_EXIT 로 끝난다) · 가짜 kubectl(APP_PUBLIC_URL · 호출을 남긴다)로 ops/53 을 돌린다. */
    // [JA] 偽の k6(引数 · 環境を残して K6_EXIT で終わる) · 偽の kubectl(APP_PUBLIC_URL · 呼び出しを残す)で ops/53 を動かす。
    private Run run(Map<String, String> env, String... args) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        exe(bin.resolve("k6"), """
                printf '%s\\n' "$@" > "$FAKE/k6.args"
                { echo "DEMO_PASSWORD=${DEMO_PASSWORD:-}"; echo "SSL_CERT_FILE=${SSL_CERT_FILE:-}"; echo "K6_TIMEOUT_SECONDS=${K6_TIMEOUT_SECONDS:-}"; echo "STRIPE_WEBHOOK_SECRET=${STRIPE_WEBHOOK_SECRET:-}"; } > "$FAKE/k6.env"
                echo "$*" >> "$FAKE/k6.calls"
                # FAKE_SUMMARY=1 이면 요약을 쓴다(ceiling 시험) — p99 = 도착률 × FAKE_MS_PER_RATE, order_create 는 그 세 배,
                # FAKE_5XX_FROM · FAKE_DROP_FROM 이상의 도착률에서 5xx 50건 · 버린 반복 500
                out=""; prev=""; rate=0
                for a in "$@"; do [ "$prev" = "--summary-export" ] && out="$a"; case "$a" in RATE=*) rate="${a#RATE=}" ;; esac; prev="$a"; done
                if [ -n "${FAKE_SUMMARY:-}" ] && [ -n "$out" ]; then
                  p99=$(( rate * ${FAKE_MS_PER_RATE:-1} )); e5=0; drop=0
                  [ "$rate" -ge "${FAKE_5XX_FROM:-999999}" ] && e5="${FAKE_5XX_COUNT:-50}"
                  [ "$rate" -ge "${FAKE_DROP_FROM:-999999}" ] && drop=500
                  printf '{"metrics":{"http_reqs":{"count":%d,"rate":%d},"http_req_duration":{"p(95)":%d,"p(99)":%d},"http_req_duration{name:order_create}":{"p(99)":%d},"errors_5xx{name:product}":{"count":%d},"errors_4xx{name:product}":{"count":7},"iterations":{"count":5000},"dropped_iterations":{"count":%d},"vus_max":{"value":%d,"min":1,"max":%d},"iteration_duration":{"avg":%d}}}' \
                    "${FAKE_COUNT:-$(( rate * 5 * 220 ))}" "$(( rate * 5 / 2 ))" "$p99" "$p99" "$(( p99 * 3 ))" "$e5" "$drop" \
                    "${FAKE_VUS_MAX:-0}" "${FAKE_VUS_MAX:-0}" "${FAKE_ITER_MS:-0}" > "$out"
                fi
                echo "k6 fake run"
                exit "${K6_EXIT:-0}"
                """);
        Files.copy(bin.resolve("k6"), bin.resolve("k6-job.sh"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        exe(bin.resolve("kubectl"), """
                echo "kubectl $*" >> "$FAKE/kubectl.log"
                case "$*" in
                  *"get deploy "*" -o json") [ -f "$FAKE/deploy.json" ] && cat "$FAKE/deploy.json" ;;
                  *"HAVING count(*) = 1"*) printf '1000123' ;;
                  *"get deploy elasticsearch"*) printf '%s' "${FAKE_ES_READY-1}" ;;
                  *"products-read/_count"*) printf '{"count":%s}' "${FAKE_ES_COUNT:-0}" ;;
                  *"count(*) FROM product.product_sku WHERE product_id"*) printf '%s' "${FAKE_SKUS:-1}" ;;
                  *"s.size_id || '=' || s.quantity"*) printf '11=7\n12=3\n' ;;
                  *"coalesce(sum(qty), 0)"*) printf '%s' "${FAKE_HELD:-0}" ;;
                  *"'size ' || s.size_id"*) printf 'size 11 (S) 수량 20 · 예약 0\n' ;;
                  *"get configmap ecommerce-config"*"SEARCH_ENGINE"*) printf '%s' "${FAKE_SEARCH_ENGINE:-postgres}" ;;
                  *"get configmap ecommerce-config"*"DELIVERY_SIMULATED_ENABLED"*) printf '%s' "${FAKE_SIM-true}" ;;
                  *"get configmap ecommerce-config"*"DELIVERY_SIMULATED_STEP_MS"*) printf '%s' "${FAKE_STEP-60000}" ;;
                  *"-d orderdb"*"WITH t AS"*) n=$(cat "$FAKE/orders.reads" 2>/dev/null || echo 0); echo $(( n + 1 )) > "$FAKE/orders.reads"
                     # orders.next.tsv 가 있으면 두 번째 읽기부터 그것 — 배송 꼬리가 끝난 뒤의 DB
                     if [ "$n" -ge 1 ] && [ -f "$FAKE/orders.next.tsv" ]; then cat "$FAKE/orders.next.tsv"; else cat "$FAKE/orders.tsv"; fi ;;
                  *"get deploy order-service"*"STRIPE_API_BASE_URL"*) printf '%s' "${FAKE_STRIPE_BASE:-}" ;;
                  *"get deploy delivery-service"*"DELIVERY_17TRACK_BASE_URL"*) printf '%s' "${FAKE_17TRACK_BASE:-}" ;;
                  *"get configmap pg-mock-mappings"*) printf '%s' "${FAKE_PGMOCK_SLOW:-}" ;;
                  *"-d orderdb"*"GROUP BY 1 ORDER BY 1"*) printf 'PAID\t40\nREFUNDED\t4\n' ;;
                  *"-d orderdb"*"HAVING count(*) > 1"*) printf '%s' "${FAKE_PAID_TWICE:-0}" ;;
                  *"-d orderdb"*"provider_payment_id IS NULL"*) printf '1' ;;
                  *"-d deliverydb"*"delivery.delivery d"*) cat "$FAKE/deliveries.tsv" ;;
                  *"-d orderdb"*"outbox_status = 'STARTED'"*) printf '0' ;;
                  *"-d deliverydb"*"outbox_status = 'STARTED'"*) printf '2' ;;
                  *"get configmap feature-flags"*) printf '%s' "${FAKE_FLAGS:-}" ;;
                  *"get configmap ecommerce-config"*"GATEWAY_BULKHEAD"*) printf '%s' "${FAKE_CM_BULKHEAD:-}" ;;
                  *"get configmap ecommerce-config"*) printf '%s' "${FAKE_URL-https://shop.lab}" ;;
                  *"exec "*" -- java -version"*) printf 'openjdk version "%s" 2026-10-21\nOpenJDK Runtime Environment Temurin\n' "${FAKE_JAVA:-21.0.13}" ;;
                  *"get pods -l app=catalog-service -o json") [ -f "$FAKE/pods.json" ] && cat "$FAKE/pods.json" ;;
                  *"logs catalog-service-"*) printf '%s\n' "2026-11-30 INFO c.p.c.CatalogServiceApplication - Started CatalogServiceApplication in 41.237 seconds (process running for 43.1)" ;;
                  *"get pods -l app="*"startTime"*) [ -n "${FAKE_POD_START:-}" ] && printf '%s\n' "$FAKE_POD_START" ;;
                  *"get pods -l app=gateway-server"*) printf '%s' "${FAKE_GW_PODS-gw-a
                gw-b
                }" ;;
                  *"logs gw-"*"--previous"*) exit 1 ;;
                  *"logs gw-a --tail=-1"*) printf '%s\n' "t1 WARN Fallback triggered. Exception: io.github.resilience4j.bulkhead.BulkheadFullException: Bulkhead 'catalogServiceCircuitBreaker' is full" \
                      "t2 WARN Fallback triggered. Exception: io.github.resilience4j.bulkhead.BulkheadFullException: Bulkhead 'catalogServiceCircuitBreaker' is full" \
                      "t3 INFO ok" "t4 WARN Fallback triggered. Exception: java.util.concurrent.TimeoutException: Did not observe" ;;
                  *"logs gw-b --tail=-1"*) printf '%s\n' "t1 WARN Fallback triggered. Exception: io.github.resilience4j.bulkhead.BulkheadFullException: full" ;;
                  *"get deploy "*"-o jsonpath={.spec.replicas}"*) printf '2' ;;
                  *"requests.cpu}"*) printf '250m' ;;
                  *"requests.memory}"*) printf '512Mi' ;;
                  *"get nodes,pods -A -o json"*) printf '%s' "${FAKE_CLUSTER}" ;;
                  *"get hpa "*"{.spec.minReplicas} {.spec.maxReplicas}"*) [ -n "${FAKE_NO_HPA:-}" ] || printf '2 3' ;;
                  *"get deploy gateway-server"*) printf '%s' "${FAKE_ENV:-}" ;;
                  *"get hpa catalog-service"*) printf '3' ;;
                  *"get hpa gateway-server"*) echo ok ;;
                  *"show max_connections"*) printf '%s\n' "${FAKE_MAX-300}" ;;
                  *"pg_stat_activity"*) printf '%s\n' "${FAKE_USED:-120}" ;;
                  *"users.outbox_event"*) printf 'STARTED %s\nFAILED %s\n' "${FAKE_OUTBOX_STARTED:-0}" "${FAKE_OUTBOX_FAILED:-0}" ;;
                  *"get deploy catalog-service -o jsonpath"*) printf '%s' "${FAKE_POOL:-}" ;;
                  *"get deploy catalog-service"*) echo ok ;;
                  *"get deploy"*) echo "" ;;
                  *"rollout status"*) echo "rolled out" ;;
                  *) : ;;
                esac
                """);
        // 가짜 Prometheus 질의 API — 측정 중 최대(max_over_time)와 지금 값을 따로 돌려준다. FAKE_PROM_FAIL=1 이면 응답 없음
        // [JA] 偽の Prometheus 照会 API — 測定中の最大(max_over_time)と現在値を別々に返す。FAKE_PROM_FAIL=1 なら応答なし
        exe(bin.resolve("curl"), """
                echo "curl $*" >> "$FAKE/curl.log"
                case "$*" in
                  *"/api/v2/silences"*) [ "${FAKE_SILENCE_FAIL:-0}" = "1" ] && exit 7; printf '{"silenceID":"sil-1"}'; exit 0 ;;
                  *"/api/v2/silence/"*) exit 0 ;;
                esac
                [ "${FAKE_PROM_FAIL:-0}" = "1" ] && exit 7
                case "$*" in
                  *spring_cloud_gateway_requests*) printf '%s' "${FAKE_PROM_GW5XX:-}" ;;
                  *resilience4j_bulkhead_available*) printf '%s' "${FAKE_PROM_BHMIN:-}" ;;
                  *resilience4j_bulkhead_max_allowed*) printf '%s' "${FAKE_PROM_BHMAX:-}" ;;
                  *jvm_gc_overhead*) printf '%s' "${FAKE_PROM_GC:-}" ;;
                  *jvm_gc_pause_seconds_max*) printf '%s' "${FAKE_PROM_PAUSE:-}" ;;
                  *jvm_gc_memory_allocated*) printf '%s' "${FAKE_PROM_ALLOC:-}" ;;
                  *jvm_memory_usage_after_gc*) printf '%s' "${FAKE_PROM_OLDGEN:-}" ;;
                  *jvm_gc_pause_seconds_count*) printf '%s' "${FAKE_PROM_GCTYPE:-}" ;;
                  *max_over_time*) printf '%s' "${FAKE_PROM_MAX:-}" ;;
                  *) printf '%s' "${FAKE_PROM_UP:-}" ;;
                esac
                """);
        Path pw = tmp.resolve("pw");
        Files.writeString(pw, "S3cret-demo-pw!9");
        Path ca = tmp.resolve("ca.crt");
        Files.writeString(ca, "-----BEGIN CERTIFICATE-----\n");
        List<String> cmd = new ArrayList<>(List.of("bash", repoRoot().resolve("ops/53-load-k6.sh").toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(tmp.toFile()).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().put("FAKE", tmp.toString());
        pb.environment().put("PASSWORD_FILE", pw.toString());
        pb.environment().put("CA_FILE", ca.toString());
        pb.environment().put("OUT", tmp.resolve("results").toString());
        pb.environment().put("FAKE_CLUSTER", cluster(3000));
        // ceiling 은 PROM 이 없으면 시작하지 않는다(2026-11-25) — 서버 쪽 숫자를 보지 않는 시험은 k6 쪽만으로 돈다. 그 검사 자체는 아래 시험이
        // 빈 값으로 덮어 본다. [JA] PROM なしの ceiling は始まらない — サーバー側を見ない試験は k6 側だけで回す。
        if (!env.containsKey("PROM")) {
            pb.environment().put("CEILING_NO_PROM", "1");
        }
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    @Test
    @DisplayName("🔴 delivery 단계 모양(docs/108 §2) — a 1건 · b 초당 1 · 30분 · c 초당 10 · 3분 · d 초당 20 · COUNT 건, 뜻 없는 값 · 상한 밖은 거절")
    void deliveryStagePlan() throws Exception {
        assumeTrue(hasNode(), "node 가 없다");
        assertThat(node("delivery-plan", """
                const show = (...a) => { try { const p = s.stagePlan(...a); return `${p.kind}:${p.rate}:${p.seconds}:${p.orders}`; } catch (e) { return 'ERR'; } };
                console.log([show('a'), show('b'), show('c'), show('d'), show('d', '25', '', '1000'), show('c', '5', '2m'),
                  show('a', '2'), show('b', '', '', '10'), show('d', '', '5m'), show('c', '51'), show('b', '1', '3h'), show('e'), show('c', '', 'xx')].join(' '))
                """).trim()).isEqualTo("once:0:0:1 rate:1:1800:1800 rate:10:180:1800 rate:20:500:10000 rate:25:40:1000 rate:5:120:600 "
                + "ERR ERR ERR ERR ERR ERR ERR");
    }

    @Test
    @DisplayName("🔴 delivery 입금 대기 상한 거절은 errors_4xx 와 따로(deposit_cap_rejected) — 문구는 order 의 한국어 · 일본어와 같다, 다른 400 은 그대로 오류")
    void deliveryDepositCapCountedSeparately() throws Exception {
        // 2026-12-07 실습 D: bank_transfer_start 4xx 525건이 모두 손님마다 입금 대기 상한(3) — 보호 장치가 도는 것인데 오류로 보였다
        // [JA] 2026-12-07 実習 D: bank_transfer_start 4xx 525件がすべて客ごとの入金待ち上限(3) — 保護装置が動いているのにエラーに見えた
        String java = read(repoRoot().resolve("order-service/src/main/java/com/project/order_service/service/BankTransferService.java"));
        assertThat(java).contains("TOO_MANY_PENDING_MESSAGE = \"입금을 기다리는 주문이 너무 많습니다.");
        assertThat(read(repoRoot().resolve("order-service/src/main/resources/i18n/client-text.ja.txt"))).contains("= 入金待ちの注文が多すぎます。");
        String js = read(repoRoot().resolve("ops/k6/delivery.js"));
        String buy = js.substring(js.indexOf("export function buy("), js.indexOf("export function operate("));
        assertThat(buy).contains("http.expectedStatuses(200, 400)").contains("if (depositCapRejected(startRes.status, startRes.body)) {")
                .contains("depositCapRejectedCount.add(1);").contains("ok(startRes, 'bank_transfer_start');");
        assertThat(js).contains("deposit_cap_rejected: ['count>=0']");
        assumeTrue(hasNode(), "node 가 없다");
        assertThat(node("delivery-plan", """
                const ko = JSON.stringify({ message: '입금을 기다리는 주문이 너무 많습니다. 기존 주문을 입금하거나 취소한 뒤 다시 시도해 주세요.' });
                const ja = JSON.stringify({ message: '入金待ちの注文が多すぎます。' });
                console.log([s.depositCapRejected(400, ko), s.depositCapRejected(400, ja), s.depositCapRejected(400, '{"message":"재고가 부족합니다"}'),
                  s.depositCapRejected(403, ko), s.depositCapRejected(200, ko), s.depositCapRejected(400, null)].join(' '))
                """).trim()).isEqualTo("true true false false false false");
    }

    @Test
    @DisplayName("🔴 k6 실패 문구 — 4xx · 5xx 본문의 message 를 VU 마다 3줄까지 화면에, 이메일은 가린다(429 · 기대한 상태는 빼고)")
    void failureNotesKeepServerMessage() throws Exception {
        // 2026-12-08 실습 D: 주문 생성 4xx 10건 — 실습 order 로그가 부하 중 회전해 회차 앞부분이 없었고 Loki 에도 없었다
        // [JA] 2026-12-08 実習 D: 注文作成 4xx 10件 — 実習 order ログが負荷中にローテートして回の前半がなく、Loki にもなかった
        String lib = read(repoRoot().resolve("ops/k6/lib.js"));
        String ok = lib.substring(lib.indexOf("export function ok("), lib.indexOf("export function homeOrFail("));
        assertThat(ok).contains("res.status >= 400 && res.status !== 429 && res.status !== expected && failureNotes < FAILURE_NOTES_PER_VU")
                .contains("failureNotes += 1;").contains("console.warn(failureNote(name, res.status, res.body));");
        assertThat(lib).contains("import { failureNote, FAILURE_NOTES_PER_VU } from './failure-note.js';");
        assertThat(read(repoRoot().resolve("ops/k6/failure-note.js"))).contains("export const FAILURE_NOTES_PER_VU = 3;");
        assumeTrue(hasNode(), "node 가 없다");
        assertThat(node("failure-note", """
                console.log(s.failureNote('order_create', 400, JSON.stringify({ message: '장바구니가 비어 있습니다.\\n다시', token: 'eyJsecret' })));
                console.log(s.failureNote('cart_add', 503, '<html>bad gateway for a@b.example</html>'));
                console.log(s.failureNote('checkout', 400, null));
                console.log(s.failureNote('x', 500, 'y'.repeat(300)).length);
                """)).isEqualTo(String.join("\n",
                "[失敗] order_create 400 장바구니가 비어 있습니다. 다시",
                "[失敗] cart_add 503 <html>bad gateway for <email>",
                "[失敗] checkout 400 (本文なし)",
                String.valueOf("[失敗] x 500 ".length() + 120)));
    }

    @Test
    @DisplayName("🔴 delivery.js — 손님은 입금 안내까지(입금자명 '부하시험' · 취소 없음), 운영자는 데모 이메일 주문 · 그 손님의 배송만 · 주문 번호로 나눠 한 번씩")
    void deliveryScenarioShape() throws IOException {
        String js = read(repoRoot().resolve("ops/k6/delivery.js"));
        assertThat(js).contains("export const DEPOSITOR = '부하시험';").contains("depositorName: DEPOSITOR")
                .doesNotContain("bank-transfer/cancel")
                .contains("endsWith('@demo.invalid')")
                .contains("const CARRIER = (__ENV.CARRIER || 'SIMULATED').toUpperCase()").contains("operator_errors: ['count<1']");
        // 운영자 자리는 시나리오마다(VU 하나 · env OPERATOR_SLOT) — VU 번호(idInTest)는 손님 VU 와 함께 매겨져 두 운영자가 같은
        // 나머지를 받았다(2026-12-07 실습 C: 나머지 0 주문 120건을 아무도 확인하지 않음 → 입금 안내 1,572건 실패)
        // [JA] 運用者の席はシナリオごと(VU 一つ · env OPERATOR_SLOT) — VU 番号(idInTest)は客 VU と一緒に振られ、二人の運用者が同じ
        //      余りを受け取っていた(2026-12-07 実習 C: 余り 0 の注文 120件を誰も確認せず → 入金案内 1,572件失敗)
        assertThat(js).contains("scenarios: Object.assign({ buyer }, operatorScenarios())")
                .contains("out[`operator${i}`] = {").contains("executor: 'constant-vus', vus: 1, exec: 'operate', env: { OPERATOR_SLOT: String(i) }")
                .contains("n % OPERATORS === operatorSlot()").contains("data.admins[operatorSlot() % data.admins.length]");
        // 송장은 그 VU 가 입금 확인한 주문 번호로 바로 — 관리자 '송장 대기' 목록(오래된 순 100개)은 옛 배송이 채우면 새 주문에 닿지 못한다
        // (2026-12-07 실습 D: 결제 실습이 남긴 10,515건 → 송장 0건). 배송이 아직 없는 400 은 다시 시도(오류 아님 · 상한 뒤 오류)
        // [JA] 送り状はその VU が入金確認した注文番号ですぐに — 管理者『送り状待ち』一覧(古い順 100件)は古い配送で埋まると新しい注文に届かない
        //      (2026-12-07 実習 D: 決済実習が残した 10,515件 → 送り状 0件)。配送がまだない 400 は再試行(エラーではない · 上限後はエラー)
        String operate = js.substring(js.indexOf("export function operate("));
        assertThat(operate).contains("awaitingTracking.set(String(o.orderId), Date.now())")
                // 이미 확인한 주문은 다시 확인하지 않는다 — PAID 전까지 UNPAID 목록에 남고 확인은 멱등 200 이라 송장을 두 번 걸었다(2026-12-07 D 재실행 46건)
                // [JA] 確認済みの注文は再確認しない — PAID まで UNPAID 一覧に残り、確認は冪等 200 なので送り状を二度付けていた(2026-12-07 D 再実行 46件)
                .contains("if (!mine(o.orderId) || depositConfirmed.has(String(o.orderId))) {").contains("depositConfirmed.add(String(o.orderId));")
                .contains("for (const [orderId, confirmedAt] of awaitingTracking)")
                .contains("http.expectedStatuses(200, 400)").contains("r.status === 400 && age < TRACKING_GIVE_UP_MS")
                .doesNotContain("awaiting=true");
        String mine = js.substring(js.indexOf("function mine("), js.indexOf("export function operate("));
        assertThat(mine).doesNotContain("idInTest");
        // ops/53 delivery-report 가 같은 입금자명으로 시험 주문을 고른다
        // [JA] ops/53 delivery-report が同じ入金者名で試験注文を選ぶ
        assertThat(read(repoRoot().resolve("ops/53-load-k6.sh"))).contains("depositor_name = '부하시험'");
    }

    @Test
    @DisplayName("🔴 ops/53 delivery — 실습만 · ADMIN_ID 는 손님 범위 밖 · 시뮬레이션 택배가 켜져 있어야 · 단계 · 관리자 번호를 k6 에 넘기고 meta 에 남긴다")
    void deliveryRunGuards() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run noAdmin = run(Map.of("USERS", "5"), "delivery");
        assertThat(noAdmin.code()).isNotZero();
        assertThat(noAdmin.out()).contains("ADMIN_ID が無い");
        Run inRange = run(Map.of("USERS", "5", "ADMIN_ID", "3"), "delivery");
        assertThat(inRange.code()).isNotZero();
        assertThat(inRange.out()).contains("客の範囲");
        Run simOff = run(Map.of("USERS", "5", "ADMIN_ID", "99", "FAKE_SIM", "false"), "delivery");
        assertThat(simOff.code()).isNotZero();
        assertThat(simOff.out()).contains("DELIVERY_SIMULATED_ENABLED");
        Run badStage = run(Map.of("USERS", "5", "ADMIN_ID", "99", "DELIVERY_STAGE", "z"), "delivery");
        assertThat(badStage.code()).isNotZero();
        Run prod = run(Map.of("USERS", "5", "ADMIN_ID", "99", "FAKE_URL", "https://www.ysyproject.com"), "delivery");
        assertThat(prod.code()).isNotZero();
        assertThat(tmp.resolve("k6.args")).doesNotExist();

        Run r = run(Map.of("USERS", "5", "ADMIN_ID", "99", "DELIVERY_STAGE", "c", "OPERATORS", "3"), "delivery");
        assertThat(r.code()).as(r.out()).isZero();
        String args = Files.readString(tmp.resolve("k6.args"));
        assertThat(args).contains("ADMIN_ID=99").contains("OPERATORS=3").contains("DELIVERY_STAGE=c").endsWith("delivery.js\n");
        assertThat(Files.readString(tmp.resolve("k6.env"))).contains("DEMO_PASSWORD=S3cret-demo-pw!9");
        try (Stream<Path> dirs = Files.list(tmp.resolve("results"))) {
            Path dir = dirs.filter(d -> d.getFileName().toString().startsWith("delivery-")).findFirst().orElseThrow();
            assertThat(Files.readString(dir.resolve("meta.txt"))).contains("delivery_stage=c admin_id=99 operators=3").contains("carrier=SIMULATED sim_step_ms=60000");
        }
        assertThat(args).doesNotContain("CARRIER=");

        // 17TRACK 셋 — 모의 서버를 가리킬 때만(진짜 17TRACK 이면 시작하지 않는다), 시뮬레이터 스위치는 보지 않는다
        // [JA] 17TRACK の三つ — モックサーバーを指すときだけ(本物の 17TRACK なら開始しない)、シミュレータのスイッチは見ない
        Run noMock = run(Map.of("USERS", "5", "ADMIN_ID", "99", "CARRIER", "YAMATO", "FAKE_SIM", "false"), "delivery");
        assertThat(noMock.code()).isNotZero();
        assertThat(noMock.out()).contains("carriermock on");
        Run badCarrier = run(Map.of("USERS", "5", "ADMIN_ID", "99", "CARRIER", "FEDEX"), "delivery");
        assertThat(badCarrier.code()).isNotZero();
        Run yamato = run(Map.of("USERS", "5", "ADMIN_ID", "99", "CARRIER", "YAMATO", "CARRIER_STEP_SECONDS", "30", "FAKE_SIM", "false",
                "FAKE_17TRACK_BASE", "http://carrier-mock.ecommerce.svc.cluster.local:8080/track/v2.4"), "delivery");
        assertThat(yamato.code()).as(yamato.out()).isZero();
        assertThat(Files.readString(tmp.resolve("k6.args"))).contains("CARRIER=YAMATO").contains("CARRIER_STEP_SECONDS=30");
        // k6 운영자는 그 택배사 · 모의 서버 번호로 송장을 단다
        // [JA] k6 の運用者はその宅配業者 · モックサーバーの番号で送り状を付ける
        assertThat(read(repoRoot().resolve("ops/k6/delivery.js"))).contains("carrierCode: CARRIER, trackingNumber: trackingFor(orderId)")
                .contains("`CM-${Math.floor(Date.now() / 1000)}-${CARRIER_STEP_SECONDS}-${orderId}`");
    }

    @Test
    @DisplayName("🔴 delivery-report — 입금 확인 → 배송 생성 · 송장 → DISPATCHED · 택배 완료 → DELIVERED 를 DB 시각으로, 멈춘 주문이 있으면 종료 1")
    void deliveryReport() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path dir = Files.createDirectories(tmp.resolve("results/delivery-20261206T100000Z"));
        Files.writeString(dir.resolve("meta.txt"), "scenario=delivery\nstarted_utc=20261206T100000Z\n");
        // 주문 셋: 1 끝까지 · 2 배송 생성까지(송장 전) · 3 결제됐는데 배송 없음(멈춤)
        // [JA] 注文三つ: 1 最後まで · 2 配送作成まで(送り状前) · 3 決済済みなのに配送なし(停止)
        Files.writeString(tmp.resolve("orders.tsv"), String.join("\n",
                "1\tDELIVERED\t1000\t1030\t1200", "2\tPAID\t1000\t\t", "3\tPAID\t1000\t\t", ""));
        Files.writeString(tmp.resolve("deliveries.tsv"), String.join("\n",
                "1\t1004\t1020\t1190\t0", "2\t1008\t\t\t0", ""));
        Run r = run(Map.of("REPORT_SETTLE_STEP", "1"), "delivery-report", dir.toString());
        assertThat(r.code()).as(r.out()).isEqualTo(1);
        assertThat(r.out()).contains("試験注文 3件").contains("DELIVERED 1 · PAID 2")
                .contains("| 入金確認 → 配送作成 | 2 | 4.0 | 8.0 | 8.0 |")
                .contains("| 送り状 → 注文 DISPATCHED | 1 | 10.0 | 10.0 | 10.0 |")
                .contains("| 宅配完了 → 注文 DELIVERED | 1 | 10.0 | 10.0 | 10.0 |")
                .contains("止まった注文 1").contains("3: 決済済みなのに配送がない")
                .contains("outbox_delivery_started 2");
        assertThat(dir.resolve("delivery-report.md")).exists();
        assertThat(Files.readString(tmp.resolve("orders.reads")).trim()).as("멈춘 주문 수가 그대로면(진짜 멈춤) 한 번 더 세고 끝낸다").isEqualTo("2");
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).contains("-d orderdb").contains("-d deliverydb")
                .contains("depositor_name = '부하시험' AND created_at >= '2026-12-06 10:00:00'")
                // 송장 시각은 송장을 건 상자의 dispatched_at 만 — 상자 생성 시각으로 메우면 송장 0건 회차가 '송장 있음' 으로 보였다(2026-12-07 실습 D)
                // [JA] 送り状時刻は送り状を付けた箱の dispatched_at だけ — 箱の作成時刻で埋めると送り状 0件の回が『送り状あり』に見えた(2026-12-07 実習 D)
                .contains("min(s.dispatched_at)").doesNotContain("coalesce(s.dispatched_at, s.created_at)");

        // 앱 로그를 파드마다 받아 둔다 — 게이트웨이 폴백 예외가 HPA 가 지운 파드와 함께 사라졌다(2026-12-08 실습 D, docs/108 §8-3-11)
        // [JA] アプリログをポッドごとに取っておく — ゲートウェイのフォールバック例外が HPA が消したポッドと一緒に消えた(2026-12-08 実習 D, docs/108 §8-3-11)
        assertThat(r.out()).contains("アプリログ 2個を取得した");
        assertThat(gunzip(dir.resolve("logs/gw-a.log.gz"))).contains("Fallback triggered. Exception: io.github.resilience4j.bulkhead.BulkheadFullException");
        assertThat(dir.resolve("logs/gw-b.log.gz")).exists();
        assertThat(dir.resolve("logs/gw-a.previous.log.gz")).as("재시작 없는 파드는 앞 로그 파일을 남기지 않는다").doesNotExist();
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).contains("get pods -l app=cart-service -o name")
                .contains("logs gw-a --tail=-1 --timestamps");
        Run again = run(Map.of("REPORT_SETTLE_STEP", "1"), "delivery-report", dir.toString());
        assertThat(again.out()).as("한 번만 — 회차 끝에 받은 것을 덮지 않는다").contains("アプリログは既に取得した");
        // 회차 끝(k6 직후 · HPA 축소 전)에 쓰기 시나리오는 스스로 받는다
        // [JA] 回の終わり(k6 直後 · HPA 縮小前)に書き込みシナリオは自分で取る
        String ops53 = read(repoRoot().resolve("ops/53-load-k6.sh"));
        assertThat(ops53).contains("case \"$SCENARIO\" in delivery|payment|order|mixed|contention) save_run_logs \"$dir\" || true ;; esac")
                .contains("RUN_LOG_APPS=\"${RUN_LOG_APPS:-gateway-server cart-service catalog-service order-service delivery-service}\"");
        Path off = Files.createDirectories(tmp.resolve("results/delivery-20261206T110000Z"));
        Files.writeString(off.resolve("meta.txt"), "scenario=delivery\nstarted_utc=20261206T110000Z\n");
        run(Map.of("RUN_LOGS", "0", "REPORT_SETTLE_STEP", "1"), "delivery-report", off.toString());
        assertThat(off.resolve("logs")).as("RUN_LOGS=0 이면 받지 않는다").doesNotExist();


        // 배송 꼬리 — 회차 직후에는 배달 완료인데 주문이 아직(멈춘 주문 1), 다시 세면 DELIVERED(2026-12-08 실습 D: 644 → 0)
        // [JA] 配送の尻尾 — 回の直後は配達完了なのに注文がまだ(停止注文 1)、数え直すと DELIVERED(2026-12-08 実習 D: 644 → 0)
        Path tail = Files.createDirectories(tmp.resolve("results/delivery-20261206T120000Z"));
        Files.writeString(tail.resolve("meta.txt"), "scenario=delivery\nstarted_utc=20261206T120000Z\n");
        Files.writeString(tmp.resolve("orders.tsv"), String.join("\n", "1\tDISPATCHED\t1000\t1030\t", ""));
        Files.writeString(tmp.resolve("orders.next.tsv"), String.join("\n", "1\tDELIVERED\t1000\t1030\t1200", ""));
        Files.writeString(tmp.resolve("deliveries.tsv"), String.join("\n", "1\t1004\t1020\t1190\t0", ""));
        Files.deleteIfExists(tmp.resolve("orders.reads"));
        Run settled = run(Map.of("REPORT_SETTLE_STEP", "1", "RUN_LOGS", "0"), "delivery-report", tail.toString());
        assertThat(settled.code()).as(settled.out()).isZero();
        assertThat(settled.out()).contains("止まった注文 1 — 配送の尾を待って数え直す").contains("## 止まった注文 0")
                .contains("| 宅配完了 → 注文 DELIVERED | 1 | 10.0 | 10.0 | 10.0 |");
        Files.deleteIfExists(tmp.resolve("orders.reads"));
        Run noWait = run(Map.of("REPORT_SETTLE_SECONDS", "0", "RUN_LOGS", "0"), "delivery-report", tail.toString());
        assertThat(noWait.code()).as("REPORT_SETTLE_SECONDS=0 이면 기다리지 않는다").isEqualTo(1);
        assertThat(noWait.out()).doesNotContain("配送の尾を待って");
        Files.delete(tmp.resolve("orders.next.tsv"));

        // 운영 클러스터에서는 읽기도 하지 않는다(lab_cluster_or_die)
        // [JA] 本番クラスタでは読み取りもしない(lab_cluster_or_die)
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "delivery-report", dir.toString());
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタ");
    }

    @Test
    @DisplayName("🔴 payment-plan — 확정 경로 몫(복귀 · 웹훅 · 동시 · 두 번) · Stripe 서명이 StripeWebhookVerifier 규칙(키 = whsec_ 그대로, 본문 = t.payload)과 같다")
    void paymentPlanSignature() throws Exception {
        assumeTrue(hasNode(), "node 가 없다");
        String out = node("payment-plan", """
                const c = require('crypto');
                const hex = (k, m) => c.createHmac('sha256', k).update(m).digest('hex');
                const body = s.completedEvent('cs_mock_1500_jpy_x', 'evt_1');
                console.log([s.payMode(0), s.payMode(0.39), s.payMode(0.4), s.payMode(0.59), s.payMode(0.6), s.payMode(0.89), s.payMode(0.9),
                  s.payMode(0.999)].join(' '));
                console.log(body);
                console.log(s.stripeSignature(body, 'whsec_test', 1700000000, hex));
                """.replace("const c = require('crypto');", "import c from 'crypto';"));
        String[] lines = out.trim().split("\n");
        assertThat(lines[0]).isEqualTo("return return webhook webhook both both dup dup");
        assertThat(lines[1]).contains("\"type\":\"checkout.session.completed\"").contains("\"id\":\"cs_mock_1500_jpy_x\"");
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec("whsec_test".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = java.util.HexFormat.of().formatHex(mac.doFinal(("1700000000." + lines[1]).getBytes(StandardCharsets.UTF_8)));
        assertThat(lines[2]).isEqualTo("t=1700000000,v1=" + expected);
    }

    @Test
    @DisplayName("🔴 payment.js — 400 이 정상인 흔들기(다른 창 · 틀린 서명)는 요청 실패에 넣지 않는다 · 결제 유실 · 다른 창 통과 · 틀린 서명 통과는 0 이어야")
    void paymentScenarioShape() throws IOException {
        String js = read(repoRoot().resolve("ops/k6/payment.js"));
        assertThat(js).contains("tags: { name: 'second_tab' }, responseCallback: http.expectedStatuses(400)")
                .contains("bad.params.responseCallback = http.expectedStatuses(400)")
                .contains("payment_not_paid: ['count<1']").contains("second_tab_allowed: ['count<1']")
                .contains("bad_signature_accepted: ['count<1']").contains("paymentMethod: 'stripe'")
                // 통과는 2xx 만 — 과부하의 5xx 는 따로(2026-12-07 실습: 400 아닌 것을 모두 통과로 세어 5xx 9건이 보안 결함처럼 보였다)
                // [JA] 合格は 2xx だけ — 過負荷の 5xx は別(2026-12-07 実習: 400 以外をすべて合格と数え、5xx 9件がセキュリティ欠陥のように見えた)
                .contains("if (r.status >= 200 && r.status < 300) {\n      badSignatureAccepted.add(1);")
                .contains("} else if (r.status !== 400) {\n      badSignatureOther.add(1);")
                .contains("{ 'Payment-Attempt': attempt }").contains("http.batch(reqs)")
                // Stripe 처럼 2xx 를 받을 때까지 웹훅을 다시 — 'return' 경로도 결제됨이 안 보이면 웹훅이 온다
                // [JA] Stripe のように 2xx を受けるまで Webhook を再送 — 'return' パスも決済済みが見えなければ Webhook が来る
                .contains("const WEBHOOK_RETRY_SECONDS = [2, 4, 8, 8, 8, 8, 8, 8];").contains("!paid && i < WEBHOOK_RETRY_SECONDS.length")
                // 실패 흉내가 아니면 확정 · 웹훅 · 환불 실패도 0 · 지연 문턱, 실패 흉내면 결제 유실 0 만
                // [JA] 失敗模倣でなければ確定 · Webhook · 返金の失敗も 0 · 遅延しきい値、失敗模倣なら決済消失 0 だけ
                .contains("...(FAULTS ? {} : {").contains("confirm_failed: ['count<1'], webhook_failed: ['count<1'], refund_failed: ['count<1']");
    }

    @Test
    @DisplayName("🔴 ops/53 payment — order-service 가 모의 PG 를 가리킬 때만(진짜 Stripe 면 k6 전에 멈춤) · 웹훅 비밀은 k6 의 환경 변수로만 · 운영 거절")
    void paymentRunGuards() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path env = tmp.resolve("stripe-test.env");
        Files.writeString(env, "STRIPE_SECRET_KEY=sk_test_abc\nSTRIPE_WEBHOOK_SECRET=whsec_lab123\n");
        Run real = run(Map.of("USERS", "5", "STRIPE_ENV_FILE", env.toString()), "payment");
        assertThat(real.code()).isNotZero();
        assertThat(real.out()).contains("模擬サーバーではない").contains("paymock on");
        Run other = run(Map.of("USERS", "5", "STRIPE_ENV_FILE", env.toString(), "FAKE_STRIPE_BASE", "https://api.stripe.com"), "payment");
        assertThat(other.code()).isNotZero();
        Run prod = run(Map.of("USERS", "5", "STRIPE_ENV_FILE", env.toString(), "FAKE_URL", "https://www.ysyproject.com",
                "FAKE_STRIPE_BASE", "http://pg-mock.ecommerce.svc.cluster.local:8080"), "payment");
        assertThat(prod.code()).isNotZero();
        assertThat(tmp.resolve("k6.args")).doesNotExist();

        Run r = run(Map.of("USERS", "5", "STRIPE_ENV_FILE", env.toString(), "REFUND_SHARE", "0.2",
                "FAKE_STRIPE_BASE", "http://pg-mock.ecommerce.svc.cluster.local:8080"), "payment");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("Webhook 署名シークレット 12文字").doesNotContain("whsec_lab123");
        String args = Files.readString(tmp.resolve("k6.args"));
        assertThat(args).contains("REFUND_SHARE=0.2").doesNotContain("whsec_").endsWith("payment.js\n");
        assertThat(Files.readString(tmp.resolve("k6.env"))).contains("STRIPE_WEBHOOK_SECRET=whsec_lab123");
        try (Stream<Path> dirs = Files.list(tmp.resolve("results"))) {
            Path dir = dirs.filter(d -> d.getFileName().toString().startsWith("payment-")).findFirst().orElseThrow();
            assertThat(Files.readString(dir.resolve("meta.txt"))).contains("payment_pg=http://pg-mock.").doesNotContain("whsec_");
        }
        assertThat(args).contains("FAULTS=0");
        Run slow = run(Map.of("USERS", "5", "STRIPE_ENV_FILE", env.toString(), "FAKE_PGMOCK_SLOW", "{...}",
                "FAKE_STRIPE_BASE", "http://pg-mock.ecommerce.svc.cluster.local:8080"), "payment");
        assertThat(slow.code()).as(slow.out()).isZero();
        assertThat(slow.out()).contains("失敗模倣=1");
        assertThat(Files.readString(tmp.resolve("k6.args"))).contains("FAULTS=1");
    }

    @Test
    @DisplayName("🔴 paymock on · off — 실습에서만, 모의 서버를 띄우고 order-service 의 Stripe 주소를 그리로 · off 는 주소를 지우고 내린다")
    void paymockOnOff() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run on = run(Map.of(), "paymock", "on");
        assertThat(on.code()).as(on.out()).isZero();
        String log = Files.readString(tmp.resolve("kubectl.log"));
        assertThat(log).contains("create configmap pg-mock-mappings --from-file=").contains("pg-mock/pg-mock.yaml")
                .contains("set env deploy/order-service STRIPE_API_BASE_URL=http://pg-mock.ecommerce.svc.cluster.local:8080");
        assertThat(log).doesNotContain("pg-mock/faults").contains("rollout restart deploy/pg-mock");
        Run slow = run(Map.of(), "paymock", "on", "slow");
        assertThat(slow.code()).as(slow.out()).isZero();
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).contains("--from-file=" + repoRoot().resolve("ops/pg-mock/faults"));
        assertThat(run(Map.of(), "paymock", "on", "fast").code()).isNotZero();
        Run off = run(Map.of(), "paymock", "off");
        assertThat(off.code()).as(off.out()).isZero();
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).contains("set env deploy/order-service STRIPE_API_BASE_URL-")
                .contains("delete configmap pg-mock-mappings");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "paymock", "on");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタ");
        // 매니페스트는 실습 전용 표시 · 요청 기록 끔 · 같은 네임스페이스 허용 포트(k8s/95 의 8080)
        // [JA] マニフェストは実習専用の印 · リクエスト記録オフ · 同じネームスペースの許可ポート(k8s/95 の 8080)
        String manifest = read(repoRoot().resolve("ops/pg-mock/pg-mock.yaml"));
        assertThat(manifest).contains("ecommerce.io/lab-only: \"true\"").contains("--no-request-journal").contains("containerPort: 8080");
        assertThat(read(repoRoot().resolve("k8s/95-network-policy.yaml"))).contains("port: 8080 }");
    }

    @Test
    @DisplayName("🔴 carriermock on · off — 실습에서만, 17TRACK 모의 서버를 띄우고 delivery 의 17TRACK 주소 · 모의 키를 그리로 · off 는 셋을 지우고 내린다 (docs/108 §8-1)")
    void carriermockOnOff() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run on = run(Map.of(), "carriermock", "on");
        assertThat(on.code()).as(on.out()).isZero();
        String log = Files.readString(tmp.resolve("kubectl.log"));
        assertThat(log).contains("create configmap carrier-mock-mappings --from-file=").contains("carrier-mock/carrier-mock.yaml")
                .contains("set env deploy/delivery-service DELIVERY_17TRACK_BASE_URL=http://carrier-mock.ecommerce.svc.cluster.local:8080/track/v2.4"
                        + " DELIVERY_17TRACK_MOCK_KEY=carrier-mock DELIVERY_17TRACK_POLL_INTERVAL_CAP_SECONDS=60");
        assertThat(log).doesNotContain("carrier-mock/faults").doesNotContain("DELIVERY_17TRACK_RATE_PER_SECOND=")
                .doesNotContain("DELIVERY_17TRACK_API_KEY")   // 진짜 키 자리(Secret 참조)는 건드리지 않는다
                // [JA] 本物のキーの場所(Secret 参照)は触らない
                .contains("rollout restart deploy/carrier-mock");
        Run slow = run(Map.of("CARRIER_RATE", "1"), "carriermock", "on", "slow");
        assertThat(slow.code()).as(slow.out()).isZero();
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).contains("--from-file=" + repoRoot().resolve("ops/carrier-mock/faults"))
                .contains("DELIVERY_17TRACK_RATE_PER_SECOND=1 DELIVERY_17TRACK_POLL_INTERVAL_CAP_SECONDS=60");
        Run step = run(Map.of("CARRIER_STEP_SECONDS", "30"), "carriermock", "on");
        assertThat(step.code()).as(step.out()).isZero();
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).contains("DELIVERY_17TRACK_POLL_INTERVAL_CAP_SECONDS=30");
        assertThat(run(Map.of("CARRIER_STEP_SECONDS", "0"), "carriermock", "on").code()).isNotZero();
        assertThat(run(Map.of(), "carriermock", "on", "fast").code()).isNotZero();
        Run off = run(Map.of(), "carriermock", "off");
        assertThat(off.code()).as(off.out()).isZero();
        assertThat(Files.readString(tmp.resolve("kubectl.log")))
                .contains("set env deploy/delivery-service DELIVERY_17TRACK_BASE_URL- DELIVERY_17TRACK_MOCK_KEY- DELIVERY_17TRACK_RATE_PER_SECOND-"
                        + " DELIVERY_17TRACK_POLL_INTERVAL_CAP_SECONDS-")
                .contains("delete configmap carrier-mock-mappings");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "carriermock", "on");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタ");
        String manifest = read(repoRoot().resolve("ops/carrier-mock/carrier-mock.yaml"));
        assertThat(manifest).contains("ecommerce.io/lab-only: \"true\"").contains("--no-request-journal").contains("containerPort: 8080");
        // 모의 키는 진짜 키가 없을 때만 — 진짜 키가 있으면 그쪽이 이긴다
        // [JA] モックキーは本物のキーがないときだけ — 本物のキーがあればそちらが勝つ
        assertThat(read(repoRoot().resolve("delivery-service/src/main/resources/application-local.yml")))
                .contains("api-key: ${DELIVERY_17TRACK_API_KEY:${DELIVERY_17TRACK_MOCK_KEY:}}");
    }

    @Test
    @DisplayName("🔴 payment-report — 모의 결제 주문의 상태 · PAID 로 두 번 바뀐 주문 · 결제가 붙지 않은 카드 주문, 두 번이면 종료 1")
    void paymentReport() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path dir = Files.createDirectories(tmp.resolve("results/payment-20261206T100000Z"));
        Files.writeString(dir.resolve("meta.txt"), "scenario=payment\nstarted_utc=20261206T100000Z\n");
        Run r = run(Map.of(), "payment-report", dir.toString());
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("PAID 40 · REFUNDED 4").contains("PAID に二回変わった注文: 0").contains("決済が付かなかったカード注文: 1");
        assertThat(dir.resolve("payment-report.md")).exists();
        assertThat(Files.readString(tmp.resolve("kubectl.log"))).contains("provider_payment_id LIKE 'cs_mock_%' AND created_at >= '2026-12-06 10:00:00'");
        Run twice = run(Map.of("FAKE_PAID_TWICE", "2"), "payment-report", dir.toString());
        assertThat(twice.code()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = { "https://www.ysyproject.com", "https://ysyproject.com/", "HTTPS://WWW.YSYPROJECT.COM:443/x" })
    @DisplayName("🔴 운영 주소에는 걸지 않는다 — k6 를 부르기 전에 멈춘다")
    void refusesProduction(String gateway) throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", gateway), "browse");
        assertThat(r.code()).isNotZero();
        assertThat(r.out()).contains("本番のアドレス");
        assertThat(tmp.resolve("k6.args")).doesNotExist();
    }

    @Test
    @DisplayName("🔴 비밀번호는 k6 의 환경 변수로만 — 명령줄 · 결과 파일에 없다. 데모 CA 를 믿게 한다(검증을 끄지 않는다)")
    void passwordOnlyInEnvAndCaTrusted() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "USERS", "3"), "order");
        assertThat(r.code()).as(r.out()).isZero();
        String argv = read(tmp.resolve("k6.args"));
        assertThat(argv).doesNotContain("S3cret-demo-pw!9").contains("USERS=3").contains("GATEWAY=https://shop.lab")
                .doesNotContain("insecure");
        assertThat(read(tmp.resolve("k6.env"))).contains("DEMO_PASSWORD=S3cret-demo-pw!9")
                .contains("SSL_CERT_FILE=" + tmp.resolve("ca.crt"));
        assertThat(r.out()).doesNotContain("S3cret-demo-pw!9").contains("パスワード 16文字");
        try (Stream<Path> s = Files.walk(tmp.resolve("results"))) {
            for (Path f : s.filter(Files::isRegularFile).toList()) {
                // 회차 끝 앱 로그(logs/*.gz — save_run_logs)도 풀어서 본다
                // [JA] 回の終わりのアプリログ(logs/*.gz — save_run_logs)も展開して見る
                assertThat(f.toString().endsWith(".gz") ? gunzip(f) : read(f)).as(f.toString()).doesNotContain("S3cret-demo-pw!9");
            }
        }
    }

    @Test
    @DisplayName("🔴 데이터 규모 변수(PRODUCTS · PRODUCT_ID_OFFSET · DEEP_PAGES · NAME_SEARCH)를 k6 에 넘기고 meta.txt 에 남긴다 · 숫자만")
    void scaleVariablesReachK6AndMeta() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1000000", "DEEP_PAGES", "200", "NAME_SEARCH", "0.3",
                "SPREAD", "1", "NAME_PAGES", "20", "FILTER_SEARCH", "0.1"), "browse");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).contains("PRODUCTS=1000000").contains("DEEP_PAGES=200").contains("NAME_SEARCH=0.3")
                .contains("SPREAD=1").contains("NAME_PAGES=20").contains("FILTER_SEARCH=0.1")
                .doesNotContain("PRODUCT_ID_OFFSET=");
        Path meta;
        try (Stream<Path> s = Files.walk(tmp.resolve("results"))) {
            meta = s.filter(p -> p.getFileName().toString().equals("meta.txt")).findFirst().orElseThrow();
            assertThat(read(meta)).contains("products=1000000").contains("deep_pages=200").contains("name_search=0.3")
                    .contains("spread=1 name_pages=20 filter_search=0.1");
        }
        Run rep = run(Map.of(), "report");
        assertThat(rep.out()).as("넓힌 회차는 캐시를 잰 회차와 견주지 않게 따로 보인다").contains("1000000·拡散")
                .contains("検索の組み合わせ: 拡散=1 · 深いページ 200 · 名前検索のページ 20 · フィルター検索の比率 0.1");
        Run badSpread = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1000", "SPREAD", "yes"), "browse");
        assertThat(badSpread.code()).isNotZero();
        assertThat(badSpread.out()).contains("SPREAD は数字");
        Run bad = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1e6; rm -rf /"), "browse");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("PRODUCTS は数字");
    }

    @Test
    @DisplayName("🔴 PRODUCT_PICK — uniform(기본 · 예전 그대로) · zipf(인기 상위 HOT_SHARE 에 조회가 몰린다 — s=1 · 1% 면 약 62%, 순위 → id 는 흩어진 순열) · ops/53 이 넘기고 meta 에 남긴다")
    void productPickZipfConcentratesOnHotProducts() throws Exception {
        assumeTrue(hasNode(), "node 가 없다");
        String out = node("product-pick", """
                let x = 12345; const rnd = () => { x = (x * 1103515245 + 12345) % 2147483648; return x / 2147483648; };
                const r = [];
                r.push(s.parseProductPick(undefined), s.parseProductPick('ZIPF'));
                try { s.parseProductPick('pareto'); r.push('ok'); } catch (e) { r.push(e.message.split(' ')[0]); }
                const n = 100000, off = 1000000;
                const u = s.productPicker({ products: n, offset: off, mode: 'uniform', rnd });
                const z = s.productPicker({ products: n, offset: off, mode: 'zipf', zipf: 1.0, hotShare: 0.01, rnd });
                r.push(z.hotCount, Math.round(z.hotMass * 100));
                const hot = new Set(Array.from({ length: z.hotCount }, (_, i) => z.rankToId(i)));
                let inHot = 0, top = 0, uHot = 0, outOfRange = 0;
                const draws = 200000;
                for (let i = 0; i < draws; i++) {
                  const id = z(); if (hot.has(id)) inHot++; if (id === z.rankToId(0)) top++;
                  const v = Number(id); if (v <= off || v > off + n) outOfRange++;
                  if (hot.has(u())) uHot++;
                }
                r.push(Math.round(inHot / draws * 100), Math.round(top / draws * 100), Math.round(uHot / draws * 100), outOfRange);
                // 인기 상위가 id 앞쪽에 몰리지 않는다 — 앞 10개 순위의 id 가 이어져 있지 않다
                // [JA] 人気上位が id の前方に偏らない — 上位 10 順位の id が連続していない
                const firstIds = Array.from({ length: 10 }, (_, i) => Number(z.rankToId(i))).sort((a, b) => a - b);
                r.push(firstIds[9] - firstIds[0] > 1000);
                r.push(new Set(Array.from({ length: n }, (_, i) => z.rankToId(i))).size === n);
                console.log(r.join('|'));
                """);
        assertThat(out).isEqualTo("uniform|zipf|PRODUCT_PICK|1000|62|63|8|1|0|true|true");
        String browse = read(repoRoot().resolve("ops/k6/browse.js"));
        assertThat(browse).as("상세의 상품은 고르기 함수로 — 기본 uniform")
                .contains("export const PRODUCT_PICK = parseProductPick(__ENV.PRODUCT_PICK);")
                .contains("return pickProduct();").contains("console.log(`詳細の商品選び: ${pickProduct.describe}`);");

        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "2000000", "PRODUCT_PICK", "zipf", "ZIPF", "1.2", "HOT_SHARE", "0.005"), "browse");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).contains("PRODUCT_PICK=zipf").contains("ZIPF=1.2").contains("HOT_SHARE=0.005");
        try (Stream<Path> st = Files.walk(tmp.resolve("results"))) {
            Path meta = st.filter(x -> x.getFileName().toString().equals("meta.txt")).findFirst().orElseThrow();
            assertThat(read(meta)).contains("product_pick=zipf zipf=1.2 hot_share=0.005");
        }
        Run bad = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1000", "PRODUCT_PICK", "pareto"), "browse");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("PRODUCT_PICK は uniform または zipf");
    }

    @Test
    @DisplayName("🔴 BROWSE_MIX — 반복 한 번 = 비중대로 요청 하나 · origin = 원본에 남는 모양(긴 꼬리 · 깊은 쪽) · 규모 모드 밖 · 모르는 종류 · 합 0 은 거절 (docs/91 §4-1-2)")
    void browseMixPicksOneRequestPerIteration() throws Exception {
        assumeTrue(hasNode(), "node 가 없다");
        String out = node("browse-mix", """
                const r = [];
                r.push(s.parseBrowseMix('', true) === null);
                const o = s.parseBrowseMix('origin', true);
                r.push(JSON.stringify(o));
                const err = (t, scale) => { try { s.parseBrowseMix(t, scale); return 'ok'; } catch (e) { return e.message.split(' ')[0] + ':' + (e.message.includes('PRODUCTS') ? 'scale' : e.message.includes('未知') ? 'kind' : e.message.includes('合計') ? 'zero' : 'other'); } };
                r.push(err('origin', false), err('home:1,bogus:1', true), err('home:0', true), err('home:1,product:1', false));
                let x = 0; const seq = () => { x = (x + 0.0137) % 1; return x; };
                const n = { product_cold: 0, search_deep: 0, product: 0, search: 0, search2: 0 };
                for (let i = 0; i < 10000; i++) n[s.pickKind(o, seq)]++;
                r.push(Math.round(n.product_cold / 100), Math.round(n.search_deep / 100), Math.round(n.product / 100), Math.round(n.search / 100), Math.round(n.search2 / 100));
                console.log(r.join('|'));
                """);
        assertThat(out).isEqualTo("true|{\"product_cold\":81,\"search_deep\":14,\"product\":3,\"search\":1,\"search2\":1}|BROWSE_MIX:scale|BROWSE_MIX:kind|BROWSE_MIX:zero|ok|81|14|3|1|1");
        String browse = read(repoRoot().resolve("ops/k6/browse.js"));
        assertThat(browse).as("비중이 있으면 그 반복은 요청 하나로 끝난다 — 예전 순서(홈 → 배너 → 목록 → 상세)를 이어 돌지 않는다")
                .contains("export const MIX = parseBrowseMix(__ENV.BROWSE_MIX, SCALE);")
                .contains("  if (MIX) {\n    oneRequest(pickKind(MIX));\n    return;\n  }");
    }

    @Test
    @DisplayName("🔴 connections — 연결 수 · 늘리기 · 쥐기의 상한(토큰 15분 안) · 탐침 VU 몫까지 계정 · 연결 전 토큰 갱신 · 끝 판정 (docs/91 §4-1-3)")
    void connectionPlanKeepsTokensAliveAndAccountsDistinct() throws Exception {
        assumeTrue(hasNode(), "node 가 없다");
        String out = node("connections-plan", """
                const r = [];
                const p = s.connectionPlan({});
                r.push([p.users, p.rampSeconds, p.holdSeconds, p.probeRate, p.probeP99Ms, p.probeMaxVUs, p.sessions].join(','));
                const q = s.connectionPlan({ USERS: '2000', RAMP: '3m', HOLD: '10m', PROBE_RATE: '10' });
                r.push([q.users, q.rampSeconds + q.holdSeconds, q.probeMaxVUs, q.sessions].join(','));
                const err = (env) => { try { s.connectionPlan(env); return 'ok'; } catch (e) { return 'x'; } };
                r.push([err({ USERS: '0' }), err({ USERS: '20001' }), err({ RAMP: '5x' }), err({ RAMP: '5m', HOLD: '10m' }),
                        err({ RAMP: '5s' }), err({ PROBE_RATE: '0' }), err({ RAMP: '4m', HOLD: '10m' })].join(''));
                const m = 60 * 1000;
                r.push([s.needsRefresh(1 * m, 10 * m), s.needsRefresh(5 * m, 10 * m), s.needsRefresh(20 * m, 1 * m)].join(','));
                r.push([s.outcome(401, 0, 100000), s.outcome(200, 50000, 100000), s.outcome(0, 50000, 100000), s.outcome(0, 96000, 100000)].join(','));
                console.log(r.join('|'));
                """);
        assertThat(out).isEqualTo("100,120,300,5,300,50,150|2000,780,100,2100|xxxxxxok|false,true,true|rejected,dropped,dropped,held");
        String js = read(repoRoot().resolve("ops/k6/connections.js"));
        assertThat(js).as("VU 번호 = 계정 — 나머지로 돌려 두 연결이 한 계정을 나누면 서로 밀어낸다")
                .contains("const s = data.sessions[exec.vu.idInTest - 1];")
                .contains("loginSessions(password, PLAN.sessions, ID_OFFSET)")
                .doesNotContain("% data.sessions.length")
                .as("SSE 는 끝 시각까지 — k6 시간 상한으로 끊는다").contains("timeout: `${Math.ceil(left / 1000)}s`")
                .as("연결 전 토큰 갱신").contains("needsRefresh(Date.now() - session.at, left) && !refresh(session)");
    }

    @Test
    @DisplayName("🔴 ops/53 connections — 데모 비밀번호를 넘기고 RAMP · HOLD · 탐침을 k6 에 · meta 에 남김 · 꼴이 틀리면 거절 · 운영은 거절")
    void connectionsScenarioThroughOps53() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "USERS", "500", "RAMP", "90s", "HOLD", "5m", "PROBE_RATE", "10"), "connections");
        assertThat(r.code()).as(r.out()).isZero();
        String args = read(tmp.resolve("k6.args"));
        assertThat(args).contains("RAMP=90s").contains("HOLD=5m").contains("PROBE_RATE=10").contains("USERS=500").endsWith("connections.js\n");
        assertThat(read(tmp.resolve("k6.env"))).as("로그인하는 시나리오 — 비밀번호를 넘긴다").doesNotContain("DEMO_PASSWORD=\n");
        try (Stream<Path> s = Files.walk(tmp.resolve("results"))) {
            Path meta = s.filter(p -> p.getFileName().toString().equals("meta.txt")).findFirst().orElseThrow();
            assertThat(read(meta)).contains("connections=500 ramp=90s hold=5m probe_rate=10 probe_p99_ms=300");
        }
        for (Map.Entry<String, String> bad : List.of(Map.entry("RAMP", "1h"), Map.entry("HOLD", "5m;id"), Map.entry("PROBE_RATE", "1.5"))) {
            Run b = run(Map.of("GATEWAY", "https://shop.lab", bad.getKey(), bad.getValue()), "connections");
            assertThat(b.code()).as(bad.toString()).isNotZero();
        }
        Run prod = run(Map.of("GATEWAY", "https://shop.lab", "FAKE_URL", "https://www.ysyproject.com", "USERS", "10"), "connections");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).as("운영에서는 browse(읽기)만").contains("PROD_READONLY=1");
    }

    @Test
    @DisplayName("🔴 ops/53 — BROWSE_MIX 를 k6 에 넘기고 meta.txt 에 남긴다 · report 는 '·비중' 으로 가른다 · 이름/종류:비중 밖은 거절 · 비중에 이름 검색이 없으면 ES 확인 몫 0")
    void browseMixReachesK6AndMeta() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "2000000", "BROWSE_MIX", "origin"), "browse");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).contains("BROWSE_MIX=origin");
        try (Stream<Path> s = Files.walk(tmp.resolve("results"))) {
            Path meta = s.filter(p -> p.getFileName().toString().equals("meta.txt")).findFirst().orElseThrow();
            assertThat(read(meta)).contains("browse_mix=origin");
        }
        assertThat(run(Map.of(), "report").out()).contains("2000000·比重");
        Run custom = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1000", "BROWSE_MIX", "product_cold:60,search_deep:40"), "browse");
        assertThat(custom.code()).as(custom.out()).isZero();
        for (String bad : List.of("origin;id", "product_cold:abc", "home:1 search:1", "Origin")) {
            Run b = run(Map.of("GATEWAY", "https://shop.lab", "PRODUCTS", "1000", "BROWSE_MIX", bad), "browse");
            assertThat(b.code()).as(bad).isNotZero();
            assertThat(b.out()).contains("BROWSE_MIX は origin または");
        }
        String ops53 = read(repoRoot().resolve("ops/53-load-k6.sh"));
        assertThat(ops53).as("BROWSE_MIX 면 NAME_SEARCH 기본값(0.2)으로 ES 색인을 요구하지 않는다")
                .contains("if [[ \",$BROWSE_MIX\" =~ ,name_search:[0-9]*[1-9] ]]; then printf '1'; else printf '0'; fi");
    }

    @Test
    @DisplayName("🔴 종료 코드는 tee 가 아니라 k6 의 것 — 임계값을 넘으면(99) 실패로 끝나고 meta.txt 에 남는다")
    void k6ExitCodeIsKept() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("GATEWAY", "https://shop.lab", "K6_EXIT", "99"), "browse");
        assertThat(r.code()).isEqualTo(99);
        assertThat(r.out()).contains("閾値を超えた");
        try (Stream<Path> s = Files.walk(tmp.resolve("results"))) {
            Path meta = s.filter(p -> p.getFileName().toString().equals("meta.txt")).findFirst().orElseThrow();
            assertThat(read(meta)).contains("scenario=browse").contains("exit=99");
        }
    }

    @Test
    @DisplayName("🔴 측정 시나리오(browse · spike · order)는 시작 전에 유입 제한을 올렸는지 본다 — smoke 는 건너뛰고, ALLOW_RATE_LIMIT=1 은 ops/53 이 넘긴다")
    void scenariosRefuseToMeasureTheDefaultRateLimit() throws Exception {
        // 🐛 2026-10-18 첫 측정: 제한이 기본값(초당 20)인 채 돌아 browse 실패의 99.95% 가 429 — 서비스가 아니라 제한값을 쟀다
        // [JA] 🐛 2026-10-18 初回測定: 制限がデフォルト(毎秒 20)のまま走り、browse の失敗の 99.95% が 429 — サービスではなく制限値を測っていた
        String lib = read(repoRoot().resolve("ops/k6/lib.js"));
        Matcher fn = Pattern.compile("export function limitsRaisedOrFail\\(\\) \\{(.*?)\\n\\}", Pattern.DOTALL).matcher(lib);
        assertThat(fn.find()).as("lib.js 에 limitsRaisedOrFail").isTrue();
        assertThat(fn.group(1)).contains("__ENV.SCENARIO === 'smoke'").contains("__ENV.ALLOW_RATE_LIMIT === '1'")
                .contains("http.batch").contains("429").contains("fail(");
        for (String scenario : List.of("browse", "order", "delivery")) {
            String js = read(repoRoot().resolve("ops/k6/" + scenario + ".js"));
            Matcher setup = Pattern.compile("export function setup\\(\\) \\{(.*?)\\n\\}", Pattern.DOTALL).matcher(js);
            assertThat(setup.find()).as(scenario + " setup").isTrue();
            assertThat(setup.group(1)).as(scenario + " 의 setup 이 확인을 부른다").contains("limitsRaisedOrFail();");
        }
        assertThat(read(repoRoot().resolve("ops/k6/spike.js"))).as("spike 는 browse 의 setup").contains("setup as browseSetup");
        assertThat(read(repoRoot().resolve("ops/k6/smoke.js"))).as("smoke 는 order 의 setup — lib 이 smoke 를 건너뛴다").contains("setup = orderSetup");

        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run allowed = run(Map.of("GATEWAY", "https://shop.lab", "ALLOW_RATE_LIMIT", "1"), "browse");
        assertThat(allowed.code()).as(allowed.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).contains("ALLOW_RATE_LIMIT=1");
        Run plain = run(Map.of("GATEWAY", "https://shop.lab"), "browse");
        assertThat(plain.code()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).doesNotContain("ALLOW_RATE_LIMIT");
    }

    private static TreeSet<String> matches(String text, String regex) {
        TreeSet<String> out = new TreeSet<>();
        Matcher m = Pattern.compile(regex, Pattern.DOTALL).matcher(text);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    @Test
    @DisplayName("🔴 429 가 아닌 실패를 5xx · 4xx · 응답 없음으로 센다 — 시나리오가 부르는 모든 이름이 엔드포인트별 오류 목록에 있다")
    void nonRateLimitFailuresAreCountedPerEndpoint() throws Exception {
        // 🐛 2026-10-18: 요약에 실패율만 남아 cart_add 의 실패 464건 · browse 의 1.06% 가 무엇인지 알 수 없었다
        // [JA] 🐛 2026-10-18: 要約に失敗率だけが残り、cart_add の失敗 464 件 · browse の 1.06% が何なのか分からなかった
        String lib = read(repoRoot().resolve("ops/k6/lib.js"));
        Matcher ok = Pattern.compile("export function ok\\(res, name, expected = 200\\) \\{(.*?)\\n\\}", Pattern.DOTALL).matcher(lib);
        assertThat(ok.find()).isTrue();
        assertThat(ok.group(1)).contains("errors5xx.add(1, { name })").contains("errors4xx.add(1, { name })")
                .contains("noResponse.add(1, { name })").contains("res.status === 0").contains("res.status >= 500");
        TreeSet<String> libNames = matches(lib, "ok\\(res, '([a-z_]+)'\\)");   // signin · token_refresh — order 의 setup 이 부른다
        // [JA] signin · token_refresh — order の setup が呼ぶ
        for (String scenario : List.of("browse", "order", "delivery")) {
            String js = read(repoRoot().resolve("ops/k6/" + scenario + ".js"));
            TreeSet<String> used = matches(js, "(?:\\)|ok\\(\\w+),\\s*'([a-z_]+)'\\)");
            if (!scenario.equals("browse")) {
                used.addAll(libNames);
            }
            Matcher list = Pattern.compile("errorThresholds\\(\\[(.*?)\\]\\)", Pattern.DOTALL).matcher(js);
            assertThat(list.find()).as(scenario + " 의 thresholds 에 errorThresholds").isTrue();
            TreeSet<String> listed = matches(list.group(1), "'([a-z_]+)'");
            assertThat(used).as(scenario + " 가 부르는 이름").hasSizeGreaterThanOrEqualTo(7);
            assertThat(listed).as(scenario + " 의 엔드포인트별 오류 목록 = 부르는 이름").isEqualTo(used);
        }
        assertThat(read(repoRoot().resolve("ops/k6/spike.js"))).contains("...errorThresholds(");
    }

    private static String promVector(String... serviceCount) {
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < serviceCount.length; i += 2) {
            rows.add("{\"metric\":{\"service\":\"" + serviceCount[i] + "\"},\"value\":[1760000000,\"" + serviceCount[i + 1] + "\"]}");
        }
        return "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[" + String.join(",", rows) + "]}}";
    }

    @Test
    @DisplayName("🔴 레플리카를 Prometheus 에서 — 시작 · 측정 중 최대 · 끝을 meta.txt 에, report 가 보인다(kubectl 없는 loadgen)")
    void replicasFromPrometheusReachMetaAndReport() throws Exception {
        // 🐛 2026-10-18: 0.17% 회차가 레플리카 2 인지 3 인지 meta.txt 로는 알 수 없었다 — HPA(2 ~ 3)가 측정 중에 늘리고, loadgen 에는 kubectl 이 없다
        // [JA] 🐛 2026-10-18: 0.17% の回がレプリカ 2 なのか 3 なのか meta.txt では分からなかった — HPA(2 ~ 3)が測定中に増やし、loadgen には kubectl がない
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        Map<String, String> env = Map.of("GATEWAY", "https://shop.lab", "PROM_RW", "http://obs-vm:9090/api/v1/write",
                "FAKE_PROM_UP", promVector("cart-service", "1", "catalog-service", "2", "gateway-server", "2"),
                "FAKE_PROM_MAX", promVector("cart-service", "1", "catalog-service", "3", "gateway-server", "3"));
        Run r = run(env, "browse");
        assertThat(r.code()).as(r.out()).isZero();
        String curl = read(tmp.resolve("curl.log"));
        assertThat(curl).as("PROM_RW(…/api/v1/write) 에서 질의 주소를 만든다").contains("http://obs-vm:9090/api/v1/query")
                .contains("up{environment=\"demo\"} == 1").contains("max_over_time(").contains("[60s:15s]");
        Path meta;
        try (Stream<Path> s = Files.walk(tmp.resolve("results"))) {
            meta = s.filter(p -> p.getFileName().toString().equals("meta.txt")).findFirst().orElseThrow();
        }
        assertThat(read(meta)).contains("replicas_start=cart-service=1 catalog-service=2 gateway-server=2")
                .contains("replicas_max=cart-service=1 catalog-service=3 gateway-server=3")
                .contains("replicas_end=cart-service=1 catalog-service=2 gateway-server=2")
                .contains("exit=0");

        Run rep = run(Map.of(), "report");
        assertThat(rep.code()).as(rep.out()).isZero();
        assertThat(rep.out()).contains("レプリカ(開始 → 測定中の最大 → 終了): catalog-service 2 → 3 → 2 · gateway-server 2 → 3 → 2 · 残り 1個は 1")
                .containsPattern("browse-\\S+ .* 3·3  通過");

        Files.delete(tmp.resolve("curl.log"));
        Run down = run(Map.of("GATEWAY", "https://shop.lab", "PROM", "http://obs-vm:9090", "FAKE_PROM_FAIL", "1"), "browse");
        assertThat(down.code()).as("Prometheus 가 없어도 측정은 k6 의 종료 코드로 끝난다").isZero();
        assertThat(down.out()).contains("レプリカを Prometheus(http://obs-vm:9090)から読めなかった");
        assertThat(run(Map.of(), "report").out()).contains("レプリカ: Prometheus(http://obs-vm:9090)から読めなかった");

        Run bad = run(Map.of("GATEWAY", "https://shop.lab", "PROM", "http://obs-vm:9090", "PROM_ENV", "demo\"} or vector(9) #"), "browse");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("PROM_ENV は");
    }

    @Test
    @DisplayName("🔴 게이트웨이 파드를 바꾸기 전에 로그를 남긴다 — limits · replicas(게이트웨이) · logs, 폴백 예외별 수 요약 · 0700 폴더")
    void gatewayLogsAreSavedBeforePodsAreReplaced() throws Exception {
        // 🐛 2026-10-18: limits default 의 롤링이 측정 때의 게이트웨이 파드를 지워, 503 10,281건의 폴백 로그를 셀 수 없었다
        // [JA] 🐛 2026-10-18: limits default のローリングが測定時のゲートウェイポッドを消し、503 10,281 件のフォールバックログを数えられなかった
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path logs = tmp.resolve("gwlogs");
        Run r = run(Map.of("GATEWAY_LOG_DIR", logs.toString()), "limits", "default");
        assertThat(r.code()).as(r.out()).isZero();
        String calls = read(tmp.resolve("kubectl.log"));
        assertThat(calls.indexOf("logs gw-a --tail=-1")).as("로그가 먼저 — 그다음 롤링").isPositive()
                .isLessThan(calls.indexOf("set env deploy/gateway-server"));
        Path dir;
        try (Stream<Path> st = Files.list(logs)) {
            dir = st.filter(Files::isDirectory).findFirst().orElseThrow();
        }
        assertThat(dir.getFileName().toString()).endsWith("-limits-default");
        assertThat(Files.getPosixFilePermissions(dir)).as("운영자만").isEqualTo(PosixFilePermissions.fromString("rwx------"));
        assertThat(dir.resolve("gw-a.log.gz")).exists();
        assertThat(dir.resolve("gw-b.log.gz")).exists();
        assertThat(dir.resolve("gw-a.previous.log.gz")).as("재시작이 없으면 빈 파일을 두지 않는다").doesNotExist();
        String summary = read(dir.resolve("summary.txt"));
        assertThat(summary).contains("reason=limits-default").contains("pods=gw-a gw-b")
                .containsPattern("== gw-a 行 4 · フォールバック 3")
                .containsPattern("(?s)== すべての Pod.*3 io\\.github\\.resilience4j\\.bulkhead\\.BulkheadFullException.*1 java\\.util\\.concurrent\\.TimeoutException");
        assertThat(r.out()).contains("ゲートウェイのログを残した(limits-default, Pod 2個)").contains("BulkheadFullException");

        Run reps = run(Map.of("GATEWAY_LOG_DIR", logs.toString()), "replicas", "default", "gateway-server");
        assertThat(reps.out()).contains("ゲートウェイのログを残した(replicas-default");
        Run catOnly = run(Map.of("GATEWAY_LOG_DIR", logs.toString()), "replicas", "default", "catalog-service");
        assertThat(catOnly.out()).as("게이트웨이를 바꾸지 않으면 남기지 않는다").doesNotContain("ゲートウェイのログを残した");
        Run manual = run(Map.of("GATEWAY_LOG_DIR", logs.toString()), "logs");
        assertThat(manual.code()).as(manual.out()).isZero();
        assertThat(manual.out()).contains("ゲートウェイのログを残した(manual");
        Run none = run(Map.of("GATEWAY_LOG_DIR", logs.toString(), "FAKE_GW_PODS", ""), "limits", "load");
        assertThat(none.code()).as("파드가 없어도 명령은 계속").isZero();
        assertThat(none.out()).contains("ゲートウェイの Pod がない");
        Run prod = run(Map.of("GATEWAY_LOG_DIR", logs.toString(), "FAKE_URL", "https://www.ysyproject.com"), "logs");
        assertThat(prod.code()).isNotZero();
    }

    @Test
    @DisplayName("🔴 report — 회차를 시각 순으로 한 줄씩 · 가장 최근 회차의 엔드포인트별 응답 시간 · 조건(k6 를 부르지 않는다)")
    void reportSummarizesRuns() throws Exception {
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        Path results = tmp.resolve("results");
        // 이름순(browse < order)과 시각순이 반대 — 가장 최근은 browse 다
        // [JA] 名前順(browse < order)と時刻順が逆 — 最新は browse だ
        Path order = Files.createDirectories(results.resolve("order-20261018T110000Z"));
        Files.writeString(order.resolve("meta.txt"), "scenario=order\ngit=aaaa1111\nusers=200 id_offset=0 rate=20 stages=default duration=default\nexit=99\n");
        Path browse = Files.createDirectories(results.resolve("browse-20261018T120000Z"));
        Files.writeString(browse.resolve("meta.txt"), """
                scenario=browse
                git=bbbb2222
                users=100 id_offset=0 rate=100 stages=default duration=default
                products=홈 상품만 product_id_offset=1000000 deep_pages=default name_search=default
                gateway_limits=GATEWAY_RATE_LIMIT_REPLENISH=2000 GATEWAY_RATE_LIMIT_BURST=4000\s
                db_pool=catalog-service=10\s
                hpa catalog-service cpu:40%/70% 2 3 2
                exit=0
                """);
        Files.writeString(browse.resolve("summary.json"), """
                {"metrics":{"http_reqs":{"count":36000,"rate":60.1},"http_req_failed":{"value":0.0000833},
                "checks":{"value":0.9997},"rate_limited":{"count":7,"rate":0.01},
                "errors_5xx":{"count":12},"errors_4xx":{"count":3},"errors_no_response":{"count":1},
                "errors_5xx{name:search}":{"count":12},"errors_4xx{name:product}":{"count":3},"errors_4xx{name:home}":{"count":0},
                "http_req_duration{name:search_deep}":{"avg":0,"p(50)":0,"p(95)":0,"p(99)":0,"max":0},
                "http_req_duration":{"avg":85.2,"p(50)":60,"p(95)":240.5,"p(99)":610,"max":1800},
                "http_req_duration{name:search}":{"avg":150,"p(50)":120,"p(95)":420,"p(99)":800,"max":1800}}}
                """);

        Run r = run(Map.of(), "report");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out().indexOf("order-20261018T110000Z")).as("시각 순").isLessThan(r.out().indexOf("browse-20261018T120000Z"));
        assertThat(r.out()).contains("── browse-20261018T120000Z")
                .doesNotContain("── order-20261018T110000Z")
                .contains("GATEWAY_RATE_LIMIT_REPLENISH=2000 GATEWAY_RATE_LIMIT_BURST=4000")
                .contains("DB コネクションプール: catalog-service=10")
                .contains("リクエスト 36,000 (毎秒 60.1)").contains("429 7")
                .containsPattern("search\\s+150\\s+120\\s+420\\s+800\\s+1,800")
                .contains("hpa catalog-service")
                .contains("エラー(429 除く): 5xx 12 · 4xx 3 · 応答なし 1")
                .contains("エンドポイント別: product 4xx 3 · search 5xx 12").doesNotContain("home 4xx")
                .as("표본 없는 이름(전부 0)은 줄을 숨긴다").doesNotContain("search_deep");
        assertThat(tmp.resolve("k6.args")).as("k6 를 부르지 않는다").doesNotExist();

        Run one = run(Map.of(), "report", "order-20261018T110000Z");
        assertThat(one.out()).contains("── order-20261018T110000Z").contains("閾値 超過").contains("summary.json がない")
                .as("kubectl 없는 기계(loadgen)의 회차 — 기록이 없는 것을 기본값으로 읽지 않는다")
                .contains("流入制限: 記録なし").doesNotContain("既定値(20 · 40)");
        Run none = run(Map.of(), "report", "nope");
        assertThat(none.code()).isNotZero();
        assertThat(none.out()).contains("そんな回はない");
    }

    @Test
    @DisplayName("🔴 DB 커넥션 풀 — 운영 클러스터는 거절 · max_connections 안에 드는지 먼저 센다(풀 수 × 늘린 만큼 × 최대 레플리카) · 되돌린다")
    void poolOnlyOnLabClusterAndWithinConnectionBudget() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "pool", "load", "10");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタ").contains("DB コネクションプール");
        assertThat(read(log)).doesNotContain("set env");

        Files.delete(log);
        Run load = run(Map.of(), "pool", "load", "10");
        assertThat(load.code()).as(load.out()).isZero();
        assertThat(load.out()).as("catalog 는 데이터소스 2개 · HPA 최대 3").contains("2 プール × (10 − 5) × 最大レプリカ 3 = 30");
        assertThat(read(log)).contains("set env deploy/catalog-service DB_POOL_SIZE=10");

        Files.delete(log);
        Run tight = run(Map.of("FAKE_USED", "270"), "pool", "load", "10");
        assertThat(tight.code()).isNotZero();
        assertThat(tight.out()).contains("足りない");
        assertThat(read(log)).doesNotContain("set env");

        Files.delete(log);
        Run blind = run(Map.of("FAKE_MAX", ""), "pool", "load", "10");
        assertThat(blind.code()).isNotZero();
        assertThat(blind.out()).contains("予算がわからなければ変えない");
        assertThat(read(log)).doesNotContain("set env");

        Run zero = run(Map.of(), "pool", "load", "0");
        assertThat(zero.code()).isNotZero();
        assertThat(zero.out()).contains("サイズは 1 ~ 99");

        Files.delete(log);
        Run back = run(Map.of(), "pool", "default");
        assertThat(back.code()).as(back.out()).isZero();
        assertThat(read(log)).contains("set env deploy/catalog-service DB_POOL_SIZE-");
    }

    @Test
    @DisplayName("🔴 outbox — 운영은 거절 · 실습에서는 user-service 폴러의 간격만 줄이고(묶음 ≤ 1000 — 묶음 하나가 트랜잭션 하나의 잠금 · 실패 범위) 되돌린다 · 기본값 = 설정 파일")
    void outboxPollerOnlyOnLabClusterAndBatchCapped() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "outbox", "load");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタ").contains("アウトボックスのポーラー");
        assertThat(read(log)).doesNotContain("set env");

        Files.delete(log);
        Run load = run(Map.of(), "outbox", "load");
        assertThat(load.code()).as(load.out()).isZero();
        assertThat(read(log)).contains("set env deploy/user-service APP_OUTBOX_FIXED_DELAY_MS=1000 APP_OUTBOX_BATCH_SIZE=100")
                .contains("rollout status deploy/user-service");

        Files.delete(log);
        Run big = run(Map.of(), "outbox", "load", "1000", "1001");
        assertThat(big.code()).isNotZero();
        assertThat(big.out()).contains("バッチは 1 ~ 1000");
        assertThat(read(log)).as("값 검사는 바꾸기 전에").doesNotContain("set env");
        for (String bad : new String[] {"100", "20000", "1s"}) {
            Run r = run(Map.of(), "outbox", "load", bad);
            assertThat(r.code()).as(bad).isNotZero();
            assertThat(r.out()).contains("間隔は 200 ~ 10000 ms");
        }

        Run status = run(Map.of("FAKE_OUTBOX_STARTED", "3000000", "FAKE_OUTBOX_FAILED", "7"), "outbox", "status");
        assertThat(status.code()).as(status.out()).isZero();
        assertThat(status.out()).contains("間隔 10000ms(既定) · バッチ 100(既定)").contains("STARTED 3000000 · FAILED 7")
                .as("300만 건 · 10초 · 100 · 레플리카 2 → 2,500분").contains("約 2500分").contains("retry-failed");

        Files.delete(log);
        Run back = run(Map.of(), "outbox", "default");
        assertThat(back.code()).as(back.out()).isZero();
        assertThat(read(log)).contains("set env deploy/user-service APP_OUTBOX_FIXED_DELAY_MS- APP_OUTBOX_BATCH_SIZE-");

        String yml = read(repoRoot().resolve("user-service/src/main/resources/application-local.yml"));
        String script = read(repoRoot().resolve("ops/53-load-k6.sh"));
        assertThat(yml).as("되돌린 뒤의 값 = 스크립트가 말하는 기본값")
                .contains("${APP_OUTBOX_FIXED_DELAY_MS:10000}").contains("${APP_OUTBOX_BATCH_SIZE:100}");
        assertThat(script).contains("OUTBOX_DEFAULT_DELAY_MS=10000").contains("OUTBOX_DEFAULT_BATCH=100");
    }

    /** 가짜 kubectl 이 {@code get deploy <d> -o json} 에 돌려줄 Deployment — 주석(원래 값)이 있으면 측정 중. */
    // [JA] 偽の kubectl が {@code get deploy <d> -o json} に返す Deployment — アノテーション(元の値)があれば測定中。
    private void deployJson(String javaOpts, String heap, String cpu, String annotation) throws IOException {
        deployJson(javaOpts, heap, cpu, annotation, null);
    }

    private void deployJson(String javaOpts, String heap, String cpu, String annotation, String vt) throws IOException {
        String env = (javaOpts == null ? "" : "{\"name\":\"JAVA_OPTS\",\"value\":\"" + javaOpts + "\"},")
                + (vt == null ? "" : "{\"name\":\"VIRTUAL_THREADS_ENABLED\",\"value\":\"" + vt + "\"},")
                + (heap == null ? "" : "{\"name\":\"JVM_MAX_RAM_PERCENTAGE\",\"value\":\"" + heap + "\"},")
                + "{\"name\":\"DB_PASSWORD\",\"valueFrom\":{\"secretKeyRef\":{\"name\":\"x\",\"key\":\"y\"}}}";
        String ann = annotation == null ? "{}" : "{\"ecommerce.io/jvm-measure\":\"" + annotation + "\"}";
        Files.writeString(tmp.resolve("deploy.json"), """
                {"metadata":{"annotations":%s},"spec":{"template":{"spec":{"containers":[{"env":[%s],
                 "resources":{"limits":{"cpu":"%s","memory":"768Mi"}}}]}}}}""".formatted(ann, env, cpu));
    }

    private static String b64(String s) {
        return java.util.Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("🔴 JVM 측정 설정 — 운영은 거절, 원래 값을 주석에 먼저 적고 한 번의 롤아웃(pause → GC · 힙 · CPU · GC 로그 → resume)")
    void jvmLoadRecordsOriginalsAndChangesInOneRollout() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        deployJson("-XX:+UseSerialGC -Dfoo=1", null, "1000m", null);
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "jvm", "load", "catalog-service", "gc=g1");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタ").contains("JVM 設定");
        assertThat(read(log)).doesNotContain("set env").doesNotContain("annotate");

        Files.delete(log);
        Run load = run(Map.of(), "jvm", "load", "catalog-service", "gc=g1", "heap=60", "cpu=2", "gclog=1");
        assertThat(load.code()).as(load.out()).isZero();
        List<String> calls = read(log).lines().filter(l -> !l.contains(" get ")).toList();
        String ann = "ecommerce.io/jvm-measure=java_opts=" + b64("-XX:+UseSerialGC -Dfoo=1") + ";heap=-;cpu=1000m;vt=-";
        assertThat(calls).as(String.join("\n", calls)).containsSubsequence(
                "kubectl -n ecommerce annotate --overwrite deploy/catalog-service " + ann,
                "kubectl -n ecommerce rollout pause deploy/catalog-service",
                "kubectl -n ecommerce set env deploy/catalog-service JAVA_OPTS=-Dfoo=1 -XX:+UseG1GC "
                        + "-Xlog:gc*,safepoint:file=/var/log/jvm/gc.log:time,uptime,level,tags:filecount=3,filesize=10m",
                "kubectl -n ecommerce set env deploy/catalog-service JVM_MAX_RAM_PERCENTAGE=60",
                "kubectl -n ecommerce set resources deploy/catalog-service --limits=cpu=2",
                "kubectl -n ecommerce rollout resume deploy/catalog-service",
                "kubectl -n ecommerce rollout status deploy/catalog-service --timeout=600s");
        assertThat(load.out()).contains("./ops/60-jvm-facts.sh catalog-service").contains("jvm default catalog-service");
    }

    @Test
    @DisplayName("🔴 coh=1(Compact Object Headers) — 파드의 JRE 가 25 아래면 바꾸기 전에 거절(21 은 모르는 옵션으로 JVM 이 안 뜬다), 25 면 JAVA_OPTS 에")
    void jvmCompactHeadersOnlyOnJre25() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        deployJson("-Dfoo=1", null, "1000m", null);
        Run old = run(Map.of(), "jvm", "load", "gateway-server", "coh=1");
        assertThat(old.code()).isNotZero();
        assertThat(old.out()).contains("JRE が 21 だ").contains("docs/75 §7");
        assertThat(read(log)).doesNotContain("set env").doesNotContain("annotate").doesNotContain("rollout pause");

        Files.delete(log);
        Run ok = run(Map.of("FAKE_JAVA", "25.0.5.1"), "jvm", "load", "gateway-server", "coh=1", "xms=1");
        assertThat(ok.code()).as(ok.out()).isZero();
        assertThat(read(log)).contains("set env deploy/gateway-server JAVA_OPTS=-Dfoo=1 -XX:InitialRAMPercentage=50 -XX:+UseCompactObjectHeaders");
    }

    @Test
    @DisplayName("🔴 cclog=1 — 코드 캐시 debug 로그를 /var/log/jvm/codecache.log(2 × 5MB — gc.log 30MB 와 64Mi emptyDir 안), gclog 와 함께 · 0 · 1 밖은 거절(docs/92 X-16)")
    void jvmCodeCacheLogFitsEmptyDir() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        deployJson("-Dfoo=1", null, "1000m", null);
        Run bad = run(Map.of(), "jvm", "load", "cart-service", "cclog=yes");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("cclog は 0 · 1");
        assertThat(Files.exists(log) ? read(log) : "").doesNotContain("set env");

        Run ok = run(Map.of(), "jvm", "load", "cart-service", "gclog=1", "cclog=1");
        assertThat(ok.code()).as(ok.out()).isZero();
        String setEnv = read(log).lines().filter(l -> l.contains("set env deploy/cart-service JAVA_OPTS=")).findFirst().orElseThrow();
        assertThat(setEnv).contains("-Xlog:gc*,safepoint:file=/var/log/jvm/gc.log:")
                .as("CodeCache GC 를 건 문턱 줄은 debug 에서만 나온다")
                .contains("-Xlog:codecache=debug:file=/var/log/jvm/codecache.log:time,uptime,level,tags:filecount=2,filesize=5m");
        assertThat(ok.out()).contains("jvm-cpu-sampler.sh");
    }

    @Test
    @DisplayName("🔴 jfr=1 — JFR profile 기록을 기동부터, 기록소는 /tmp/jfr(64Mi emptyDir 인 /var/log/jvm 이 아니다) · 4MB 조각 · 256MB 상한, 0 · 1 밖은 거절")
    void jvmFlightRecordingGoesToTmp() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        deployJson("-Dfoo=1", null, "1000m", null);
        Run bad = run(Map.of(), "jvm", "load", "gateway-server", "jfr=2");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("jfr は 0 · 1");

        Run ok = run(Map.of(), "jvm", "load", "gateway-server", "jfr=1");
        assertThat(ok.code()).as(ok.out()).isZero();
        String setEnv = read(log).lines().filter(l -> l.contains("set env deploy/gateway-server JAVA_OPTS=")).findFirst().orElseThrow();
        assertThat(setEnv).contains("-XX:FlightRecorderOptions=repository=/tmp/jfr,maxchunksize=4m")
                .contains("-XX:StartFlightRecording=name=measure,settings=profile,maxsize=256m,maxage=2h")
                .as("64Mi emptyDir 에 쓰면 넘쳐 파드가 쫓겨난다").doesNotContain("/var/log/jvm/jfr").doesNotContain("filename=/var/log/jvm");
    }

    @Test
    @DisplayName("jvm startup — 읽기만(운영도 된다): 파드마다 JRE · 컨테이너 시작 → Ready 초 · Spring 기동 초 · 노드")
    void jvmStartupShowsReadyTimePerPod() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Files.writeString(tmp.resolve("pods.json"), """
                {"items":[{"metadata":{"name":"catalog-service-abc-1"},"spec":{"nodeName":"agent1"},
                  "status":{"containerStatuses":[{"state":{"running":{"startedAt":"2026-11-30T10:00:00Z"}}}],
                            "conditions":[{"type":"Ready","status":"True","lastTransitionTime":"2026-11-30T10:01:05Z"}]}}]}""");
        Run r = run(Map.of("FAKE_URL", "https://www.ysyproject.com", "FAKE_JAVA", "25.0.5.1"), "jvm", "startup", "catalog-service");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).containsPattern("catalog-service-abc-1 +25\\.0\\.5\\.1 +65s +41\\.237s +agent1");
        assertThat(read(tmp.resolve("kubectl.log"))).doesNotContain("set env").doesNotContain("annotate");
    }

    @Test
    @DisplayName("🔴 JVM 측정 설정 — 다시 load 하면 주석의 원래 값 위에(겹쳐 쌓지 않는다), default 는 원래 값으로 되돌리고 주석을 지운다")
    void jvmReloadUsesOriginalsAndDefaultRestores() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        String orig = "java_opts=" + b64("-XX:+UseSerialGC -Dfoo=1") + ";heap=-;cpu=1000m";
        deployJson("-Dfoo=1 -XX:+UseG1GC", "60", "2", orig);   // 지금은 G1 · 60% · 2 코어로 측정 중 [JA] 今は G1 · 60% · 2 コアで測定中
        Run again = run(Map.of(), "jvm", "load", "catalog-service", "heap=70");
        assertThat(again.code()).as(again.out()).isZero();
        assertThat(again.out()).contains("65% 以上");
        assertThat(read(log)).as("G1 은 원래 값이 아니다 — 남기지 않는다")
                .contains("annotate --overwrite deploy/catalog-service ecommerce.io/jvm-measure=" + orig)
                .contains("set env deploy/catalog-service JAVA_OPTS=-XX:+UseSerialGC -Dfoo=1\n")
                .contains("set env deploy/catalog-service JVM_MAX_RAM_PERCENTAGE=70")
                .contains("set resources deploy/catalog-service --limits=cpu=1000m");

        Files.delete(log);
        Run back = run(Map.of(), "jvm", "default", "catalog-service");
        assertThat(back.code()).as(back.out()).isZero();
        assertThat(read(log).lines().filter(l -> !l.contains(" get ")).toList()).containsSubsequence(
                "kubectl -n ecommerce rollout pause deploy/catalog-service",
                "kubectl -n ecommerce set env deploy/catalog-service JAVA_OPTS=-XX:+UseSerialGC -Dfoo=1",
                "kubectl -n ecommerce set env deploy/catalog-service JVM_MAX_RAM_PERCENTAGE-",
                "kubectl -n ecommerce set resources deploy/catalog-service --limits=cpu=1000m",
                "kubectl -n ecommerce rollout resume deploy/catalog-service",
                "kubectl -n ecommerce annotate deploy/catalog-service ecommerce.io/jvm-measure-");

        Files.delete(log);
        deployJson(null, null, "1000m", null);
        Run none = run(Map.of(), "jvm", "default", "catalog-service");
        assertThat(none.code()).as(none.out()).isZero();
        assertThat(none.out()).contains("測定用 JVM 設定なし");
        assertThat(read(log)).doesNotContain("set env").doesNotContain("annotate");
    }

    @Test
    @DisplayName("🔴 가상 스레드 스위치 — vt=1 은 VIRTUAL_THREADS_ENABLED=true · pinning=1 은 -Djdk.tracePinnedThreads=short, 원래 값(없음 · false)으로 되돌린다")
    void jvmVirtualThreadSwitchIsRecordedAndRestored() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        deployJson("-Dfoo=1", null, "1000m", null, "false");   // jdk21-build 의 비교 회차: 지금 꺼 둔 상태 [JA] jdk21-build の比較回: 今はオフにした状態
        Run on = run(Map.of(), "jvm", "load", "catalog-service", "vt=1", "pinning=1");
        assertThat(on.code()).as(on.out()).isZero();
        assertThat(read(log))
                .contains("annotate --overwrite deploy/catalog-service ecommerce.io/jvm-measure=java_opts=" + b64("-Dfoo=1") + ";heap=-;cpu=1000m;vt=false")
                .contains("set env deploy/catalog-service JAVA_OPTS=-Dfoo=1 -Djdk.tracePinnedThreads=short")
                .contains("set env deploy/catalog-service VIRTUAL_THREADS_ENABLED=true");
        assertThat(on.out()).contains("JDK 21 イメージ").contains("monitors:");

        Files.delete(log);
        deployJson("-Dfoo=1 -Djdk.tracePinnedThreads=short", null, "1000m",
                "java_opts=" + b64("-Dfoo=1") + ";heap=-;cpu=1000m;vt=false", "true");
        Run back = run(Map.of(), "jvm", "default", "catalog-service");
        assertThat(back.code()).as(back.out()).isZero();
        assertThat(read(log)).contains("set env deploy/catalog-service JAVA_OPTS=-Dfoo=1\n")
                .contains("set env deploy/catalog-service VIRTUAL_THREADS_ENABLED=false");

        Files.delete(log);
        deployJson("-Dfoo=1", null, "1000m", "java_opts=" + b64("-Dfoo=1") + ";heap=-;cpu=1000m;vt=-", "true");
        Run unset = run(Map.of(), "jvm", "default", "catalog-service");
        assertThat(unset.code()).as(unset.out()).isZero();
        assertThat(read(log)).as("원래 없던 변수는 지운다(이미지 · 설정의 기본값으로)").contains("set env deploy/catalog-service VIRTUAL_THREADS_ENABLED-");
    }

    @Test
    @DisplayName("🔴 xms=1 — 첫 힙 = 최대 힙: -XX:InitialRAMPercentage 를 이번 heap · 원래 비율 · 이미지 기본(Dockerfile ENV) 순으로, 원래 값의 것은 바꾼다")
    void jvmXmsPinsInitialHeapToMaxPercent() throws Exception {
        // 🐛 2026-11-28 실습(docs/92 §5-3-2): 새로 뜬 gateway(Serial · 첫 힙 12M)가 계단 200 에서 힙을 98 → 181M 로 늘리며 Full GC 를
        //    몇 초마다 — 503 2분. 첫 힙을 최대로 두면 늘리기가 없는지를 가르는 스위치.
        // [JA] 2026-11-28 実習(docs/92 §5-3-2): 新しく立った gateway(Serial · 最初のヒープ 12M)が階段 200 でヒープを 98 → 181M に増やしながら数秒ごとに Full GC — 503 が 2 分。最初のヒープを最大にすれば増やしがないかを分けるスイッチ。
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        String image = Files.readString(repoRoot().resolve("ops/Dockerfile.runtime"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^ENV JVM_MAX_RAM_PERCENTAGE=(\\d+)").matcher(image);
        assertThat(m.find()).as("ops/Dockerfile.runtime 의 ENV JVM_MAX_RAM_PERCENTAGE").isTrue();
        assertThat(Files.readString(repoRoot().resolve("ops/53-load-k6.sh")))
                .as("ops/53 의 이미지 기본 비율 = Dockerfile ENV").contains("JVM_IMAGE_HEAP_PERCENT=" + m.group(1) + " ");

        deployJson("-Dfoo=1 -XX:InitialRAMPercentage=10", null, "1000m", null);
        Run plain = run(Map.of(), "jvm", "load", "gateway-server", "xms=1");
        assertThat(plain.code()).as(plain.out()).isZero();
        assertThat(read(log)).as("heap 없음 · 원래 비율 없음 → 이미지 기본, 원래의 10 은 남기지 않는다")
                .contains("set env deploy/gateway-server JAVA_OPTS=-Dfoo=1 -XX:InitialRAMPercentage=" + m.group(1) + "\n")
                .doesNotContain("InitialRAMPercentage=10");

        Files.delete(log);
        deployJson("", "45", "1000m", null);
        Run orig = run(Map.of(), "jvm", "load", "gateway-server", "xms=1", "gclog=1");
        assertThat(orig.code()).as(orig.out()).isZero();
        assertThat(read(log)).as("원래 비율 45").contains("-XX:InitialRAMPercentage=45\n");

        Files.delete(log);
        deployJson("", "45", "1000m", null);
        Run withHeap = run(Map.of(), "jvm", "load", "gateway-server", "xms=1", "heap=60");
        assertThat(withHeap.code()).as(withHeap.out()).isZero();
        assertThat(read(log)).as("이번 heap=60 이 이긴다")
                .contains("JAVA_OPTS=-XX:InitialRAMPercentage=60\n").contains("JVM_MAX_RAM_PERCENTAGE=60");
    }

    @Test
    @DisplayName("JVM 측정 설정 — 값 검사(gc 종류 · 힙 25 ~ 75 · cpu · 모르는 키 · 바꿀 것 없음)는 아무것도 바꾸기 전에")
    void jvmValuesAreCheckedBeforeAnyChange() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        deployJson("", null, "1000m", null);
        for (String[] bad : new String[][] {
                {"gc=cms", "gc は"}, {"heap=90", "heap は 25 ~ 75"}, {"cpu=8", "cpu は"}, {"gclog=yes", "gclog は"}, {"vt=2", "vt は 0 · 1"}, {"pinning=yes", "pinning は"}, {"xms=yes", "xms は 0 · 1"},
                {"xmx=1g", "未知の設定"}, {"catalog-service", "変えるものがない"}}) {
            Run r = run(Map.of(), "jvm", "load", "catalog-service", bad[0]);
            assertThat(r.code()).as(bad[0]).isNotZero();
            assertThat(r.out()).as(bad[0]).contains(bad[1]);
        }
        assertThat(read(log)).doesNotContain("set env").doesNotContain("annotate").doesNotContain("rollout pause");
    }

    /** 노드 둘 — agent(4 코어 · 8Gi, 파드 요청 usedCpuMillis · 4Gi)와 데이터 노드(NoSchedule 테인트, 비어 있음 — 세면 안 된다). */
    // [JA] ノード 2 つ — agent(4 コア · 8Gi、ポッド要求 usedCpuMillis · 4Gi)とデータノード(NoSchedule テイント、空 — 数えてはいけない)。
    private static String cluster(int usedCpuMillis) {
        return """
                {"items":[
                 {"kind":"Node","metadata":{"name":"agent1"},"spec":{},"status":{"allocatable":{"cpu":"4","memory":"8Gi"}}},
                 {"kind":"Node","metadata":{"name":"data-node"},"spec":{"taints":[{"key":"ecommerce.io/data","effect":"NoSchedule"}]},
                  "status":{"allocatable":{"cpu":"16","memory":"32Gi"}}},
                 {"kind":"Pod","spec":{"nodeName":"agent1","containers":[{"resources":{"requests":{"cpu":"%dm","memory":"4096Mi"}}}]},
                  "status":{"phase":"Running"}},
                 {"kind":"Pod","spec":{"nodeName":"agent1","containers":[{"resources":{"requests":{"cpu":"2","memory":"1Gi"}}}]},
                  "status":{"phase":"Succeeded"}}
                ]}""".formatted(usedCpuMillis);
    }

    @Test
    @DisplayName("🔴 레플리카 — 운영 클러스터는 거절 · 스케줄 가능한 노드의 요청 여유를 먼저 센다(테인트 노드 · 끝난 파드 제외) · HPA 최소를 함께 올리고 되돌린다")
    void replicasOnlyOnLabClusterAndWithinNodeBudget() throws Exception {
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        Path log = tmp.resolve("kubectl.log");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "replicas", "load");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタ").contains("レプリカ");
        assertThat(read(log)).doesNotContain("patch").doesNotContain(" scale ");

        Files.delete(log);
        Run load = run(Map.of(), "replicas", "load");
        assertThat(load.code()).as(load.out()).isZero();
        assertThat(load.out()).as("catalog · 게이트웨이를 2 → 3, 요청 250m · 512Mi 씩")
                .contains("スケジュール可能なノード 1台の requests の空き CPU 1000m · メモリ 4096Mi / 足す requests CPU 500m · メモリ 1024Mi");
        assertThat(read(log))
                .contains("patch hpa catalog-service --type merge -p {\"spec\":{\"minReplicas\":3,\"maxReplicas\":3}}")
                .contains("scale deploy/catalog-service --replicas=3")
                .contains("patch hpa gateway-server --type merge -p {\"spec\":{\"minReplicas\":3,\"maxReplicas\":3}}")
                .contains("scale deploy/gateway-server --replicas=3");

        Files.delete(log);
        Run four = run(Map.of(), "replicas", "load", "4", "catalog-service");
        assertThat(four.code()).as(four.out()).isZero();
        assertThat(read(log)).as("HPA 최대보다 크면 최대도 올린다 · 이름을 준 서비스만")
                .contains("{\"spec\":{\"minReplicas\":4,\"maxReplicas\":4}}").doesNotContain("gateway-server --replicas");

        // 🐛 2026-11-24 실습: HPA 최소 5 · 최대 5 에서 'load 3' 이 최대 5 를 남겨 측정 중 3 → 5. 줄일 때도 최대 = 수로 고정한다
        //    (가짜 HPA 는 최소 2 · 최대 3 — 예전 코드는 최대 3 을 그대로 뒀다).
        // [JA] 🐛 2026-11-24 実習: HPA 最小 5 · 最大 5 で 'load 3' が最大 5 を残し、測定中に 3 → 5。減らすときも最大 = 数に固定する
        // [JA]    (偽の HPA は最小 2 · 最大 3 — 以前のコードは最大 3 をそのまま残していた)。
        Files.delete(log);
        Run down = run(Map.of(), "replicas", "load", "2", "catalog-service");
        assertThat(down.code()).as(down.out()).isZero();
        assertThat(read(log)).as("줄여도 최대 = 수 — HPA 가 측정 중 다시 늘리지 못하게")
                .contains("patch hpa catalog-service --type merge -p {\"spec\":{\"minReplicas\":2,\"maxReplicas\":2}}")
                .doesNotContain("\"maxReplicas\":3");
        assertThat(down.out()).contains("(固定)");

        Files.delete(log);
        Run tight = run(Map.of("FAKE_CLUSTER", cluster(3700)), "replicas", "load");
        assertThat(tight.code()).as("여유 300m < 500m — 데이터 노드의 16 코어는 세지 않는다").isNotZero();
        assertThat(tight.out()).contains("requests の空きが足りないか");
        assertThat(read(log)).doesNotContain("patch").doesNotContain(" scale ");

        Run zero = run(Map.of(), "replicas", "load", "0");
        assertThat(zero.code()).isNotZero();
        assertThat(zero.out()).contains("レプリカ数は 1 ~ 9");

        Files.delete(log);
        Run back = run(Map.of(), "replicas", "default");
        assertThat(back.code()).as(back.out()).isZero();
        assertThat(read(log)).as("k8s/70 의 최소 2 · 최대 3 으로")
                .contains("patch hpa catalog-service --type merge -p {\"spec\":{\"minReplicas\":2,\"maxReplicas\":3}}")
                .contains("patch hpa gateway-server --type merge -p {\"spec\":{\"minReplicas\":2,\"maxReplicas\":3}}");
    }

    @Test
    @DisplayName("🔴 데움 안내 — 가장 늦게 뜬 파드 + catalog 6분(FacetWarmer 첫 회차 뒤) · 다른 서비스 1분의 시각과 남은 시간, 지났으면 바로")
    void warmNoticeComputesMeasureAfterTime() throws Exception {
        // 🐛 2026-11-24 실습: "처음 1분 · smoke 한 번 뒤에 잰다" 를 따라 새 catalog 파드가 뜬 지 2분 반 만에 재 계단 100 부터 5xx.
        // [JA] 温め案内 — 最も遅く起動した Pod + catalog 6 分 · 他 1 分の時刻と残り時間。
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        java.time.Instant started = java.time.Instant.now().minusSeconds(120).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        java.time.format.DateTimeFormatter hms = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss").withZone(java.time.ZoneOffset.UTC);

        Run cat = run(Map.of("FAKE_POD_START", started.toString()), "replicas", "load", "4", "catalog-service");
        assertThat(cat.code()).as(cat.out()).isZero();
        assertThat(cat.out()).as("catalog 는 기동 + 6분")
                .contains("新しい Pod(catalog-service)は " + hms.format(started.plusSeconds(360)) + " UTC 以降に測る — 残り ")
                .containsPattern("残り [34]分")
                .doesNotContain("smoke 1 回の後に測る");

        Run gw = run(Map.of("FAKE_POD_START", started.minusSeconds(30).toString()), "replicas", "load", "3", "gateway-server");
        assertThat(gw.code()).as(gw.out()).isZero();
        assertThat(gw.out()).as("다른 서비스는 1분 — 이미 지났다").contains("すでに温まった");

        Run fixed = run(Map.of("FAKE_POD_START", started.toString(), "WARM_SECONDS", "600"), "replicas", "load", "4", "catalog-service");
        assertThat(fixed.out()).contains(hms.format(started.plusSeconds(600)) + " UTC 以降に測る");
    }

    @Test
    @DisplayName("🔴 replicas status — 이름을 준 서비스를 보인다(없으면 catalog · 게이트웨이) · 바꾸지 않는다")
    void replicasStatusShowsNamedServices() throws Exception {
        // 🐛 2026-11-24 실습: order 천장 전에 cart · coupon · user 의 레플리카를 보려 했는데 이름을 무시하고 기본 둘만 보였다.
        // [JA] replicas status は名前を渡したサービスを表示する(以前は既定の二つだけ)。
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        Path log = tmp.resolve("kubectl.log");
        Run named = run(Map.of(), "replicas", "status", "order-service", "cart-service");
        assertThat(named.code()).as(named.out()).isZero();
        assertThat(named.out()).contains("order-service レプリカ 2").contains("cart-service レプリカ 2")
                .doesNotContain("catalog-service レプリカ").doesNotContain("gateway-server レプリカ");
        assertThat(read(log)).doesNotContain("patch").doesNotContain(" scale ");

        Run plain = run(Map.of(), "replicas", "status");
        assertThat(plain.code()).as(plain.out()).isZero();
        assertThat(plain.out()).contains("catalog-service レプリカ 2").contains("gateway-server レプリカ 2")
                .doesNotContain("order-service");
    }

    @Test
    @DisplayName("🔴 replicas max — HPA 최대만 올린다(최소 · 레플리카 그대로) · 최대까지 늘었을 때의 요청 여유를 센다 · HPA 가 없거나 최소보다 작으면 거절")
    void replicasMaxRaisesOnlyHpaMax() throws Exception {
        // 2026-10-19 spike: 게이트웨이가 HPA 최대 3 에서 CPU 100% — 'replicas load' 는 최소도 올려 HPA 가 따라가는 동안을 잴 수 없었다
        // [JA] 2026-10-19 spike: ゲートウェイが HPA 最大 3 で CPU 100% — 'replicas load' は最小も上げるので、HPA が追従する間を測れなかった
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        Path log = tmp.resolve("kubectl.log");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "replicas", "max", "6", "gateway-server");
        assertThat(prod.code()).isNotZero();
        assertThat(read(log)).doesNotContain("patch");

        Files.delete(log);
        Run max = run(Map.of(), "replicas", "max", "6", "gateway-server");
        assertThat(max.code()).as(max.out()).isZero();
        assertThat(max.out()).as("2 → 6 까지 늘었을 때 — 파드 4 × 250m")
                .contains("requests の空き CPU 1000m · メモリ 4096Mi / 足す requests CPU 1000m · メモリ 2048Mi");
        assertThat(read(log))
                .contains("patch hpa gateway-server --type merge -p {\"spec\":{\"maxReplicas\":6}}")
                .as("최소 · 레플리카는 HPA 에 맡긴다").doesNotContain("\"minReplicas\"").doesNotContain(" scale ")
                .as("파드를 지우지 않으니 로그를 남기지 않는다").doesNotContain("logs gw-");

        Files.delete(log);
        Run tight = run(Map.of(), "replicas", "max", "7", "gateway-server");
        assertThat(tight.code()).as("파드 5 × 250m = 1250m > 1000m").isNotZero();
        assertThat(tight.out()).contains("requests の空きが足りないか");
        assertThat(read(log)).doesNotContain("patch");

        Run noHpa = run(Map.of("FAKE_NO_HPA", "1"), "replicas", "max", "6", "gateway-server");
        assertThat(noHpa.code()).isNotZero();
        assertThat(noHpa.out()).contains("HPA がない");
        Run below = run(Map.of(), "replicas", "max", "1", "gateway-server");
        assertThat(below.code()).isNotZero();
        assertThat(below.out()).contains("HPA の最小 2 より小さい");
        assertThat(read(log)).doesNotContain("patch");
    }

    @Test
    @DisplayName("🔴 유입 제한은 운영 클러스터(APP_PUBLIC_URL 이 운영 주소)에서 바꾸지 않는다 · 실습 클러스터에서는 올리고 되돌린다")
    void limitsOnlyOnLabCluster() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com"), "limits", "load");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタ");
        assertThat(read(tmp.resolve("kubectl.log"))).doesNotContain("set env");

        Files.delete(tmp.resolve("kubectl.log"));
        Run load = run(Map.of(), "limits", "load", "1500");
        assertThat(load.code()).as(load.out()).isZero();
        assertThat(read(tmp.resolve("kubectl.log")))
                .contains("set env deploy/gateway-server GATEWAY_RATE_LIMIT_REPLENISH=1500 GATEWAY_RATE_LIMIT_BURST=3000");

        Files.delete(tmp.resolve("kubectl.log"));
        Run back = run(Map.of(), "limits", "default");
        assertThat(back.code()).isZero();
        assertThat(read(tmp.resolve("kubectl.log")))
                .contains("set env deploy/gateway-server GATEWAY_RATE_LIMIT_REPLENISH- GATEWAY_RATE_LIMIT_BURST-");

        Run empty = run(Map.of("FAKE_URL", ""), "limits", "load");
        assertThat(empty.code()).as("어느 클러스터인지 모르면 바꾸지 않는다").isNotZero();
    }

    @Test
    @DisplayName("🔴 격벽 — 운영은 거절 · 실습에서는 동시 수만 바꾸고(5 ~ 200, 대기는 그대로) 되돌린다 · 바꾸기 전에 게이트웨이 로그 · 기본값 = 설정 파일")
    void bulkheadOnlyOnLabClusterAndBounded() throws Exception {
        // 2026-11-23 운영 읽기 천장(docs/95 §5-2)의 막힌 곳 — 다른 상한을 실습에서 번갈아 잰다(docs/92 §4-1: 설정은 ops/53 모드로만)
        // [JA] 2026-11-23 本番の読み取り天井(docs/95 §5-2)で詰まった所 — 別の上限を実習で交互に測る(docs/92 §4-1: 設定は ops/53 のモードでだけ)
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path log = tmp.resolve("kubectl.log");
        Path logs = tmp.resolve("gw-logs");
        Map<String, String> lab = Map.of("GATEWAY_LOG_DIR", logs.toString());

        Run prod = run(Map.of("FAKE_URL", "https://www.ysyproject.com", "GATEWAY_LOG_DIR", logs.toString()), "bulkhead", "load");
        assertThat(prod.code()).isNotZero();
        assertThat(prod.out()).contains("本番クラスタ").contains("ゲートウェイの隔壁");
        assertThat(read(log)).doesNotContain("set env");

        Files.delete(log);
        Run load = run(lab, "bulkhead", "load");
        assertThat(load.code()).as(load.out()).isZero();
        assertThat(read(log)).contains("set env deploy/gateway-server GATEWAY_BULKHEAD_MAX_CONCURRENT=50")
                .contains("rollout status deploy/gateway-server")
                .as("대기(max-wait-duration)는 건드리지 않는다 — 이벤트 루프를 막는다").doesNotContain("WAIT");
        assertThat(load.out()).contains("ゲートウェイのログを残した(bulkhead-load").contains("bulkhead default");

        for (String bad : new String[] {"4", "201", "0", "abc", "50ms"}) {
            Files.deleteIfExists(log);
            Run r = run(lab, "bulkhead", "load", bad);
            assertThat(r.code()).as(bad).isNotZero();
            assertThat(r.out()).as(bad).contains("同時数は 5 ~ 200");
            assertThat(tmp.resolve("kubectl.log")).as(bad + " — 값 검사는 바꾸기 전에").satisfies(p ->
                    assertThat(Files.exists(p) ? read(p) : "").doesNotContain("set env"));
        }

        Run status = run(Map.of("FAKE_ENV", "SPRING_PROFILES_ACTIVE=local\nGATEWAY_BULKHEAD_MAX_CONCURRENT=60\n"), "bulkhead", "status");
        assertThat(status.code()).as(status.out()).isZero();
        assertThat(status.out()).contains("隔壁 同時 60").contains("bulkhead default");
        Run plain = run(Map.of("FAKE_ENV", "SPRING_PROFILES_ACTIVE=local\n"), "bulkhead", "status");
        assertThat(plain.out()).contains("既定値(同時 25)");
        // 2026-12-18: ConfigMap(k8s/10)이 50 인데 '기본값(동시 25)' 이라고 알렸다 — 되돌린 뒤의 값은 ConfigMap 이 정한다
        // [JA] 2026-12-18: ConfigMap が 50 なのに既定値 25 と知らせていた — 戻した後の値は ConfigMap が決める
        Run cm = run(Map.of("FAKE_ENV", "SPRING_PROFILES_ACTIVE=local\n", "FAKE_CM_BULKHEAD", "50"), "bulkhead", "status");
        assertThat(cm.out()).contains("ConfigMap の値(同時 50)").doesNotContain("既定値(同時 25)");
        Run cmBack = run(Map.of("GATEWAY_LOG_DIR", logs.toString(), "FAKE_CM_BULKHEAD", "50"), "bulkhead", "default");
        assertThat(cmBack.code()).as(cmBack.out()).isZero();
        assertThat(cmBack.out()).contains("ConfigMap の値(同時 50)").doesNotContain("同時 25");

        Files.deleteIfExists(log);
        Run back = run(lab, "bulkhead", "default");
        assertThat(back.code()).as(back.out()).isZero();
        assertThat(read(log)).contains("set env deploy/gateway-server GATEWAY_BULKHEAD_MAX_CONCURRENT-");

        String yml = read(repoRoot().resolve("gateway-server/src/main/resources/application-local.yml"));
        String script = read(repoRoot().resolve("ops/53-load-k6.sh"));
        assertThat(yml).as("되돌린 뒤의 값 = 스크립트가 말하는 기본값")
                .contains("max-concurrent-calls: ${GATEWAY_BULKHEAD_MAX_CONCURRENT:25}").contains("max-wait-duration: 0ms");
        assertThat(script).contains("BULKHEAD_DEFAULT=25");
    }

    // ── ceiling — 천장 찾기(docs/91 §4) ─────────────────────────────────────────
    // [JA] ── ceiling — 天井探し(docs/91 §4) ──

    private static final String PROM_ONE = "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{\"service\":\"catalog-service\"},\"value\":[1,\"%s\"]}]}}";

    private String ceilingMd() throws IOException {
        try (Stream<Path> s = Files.list(tmp.resolve("results"))) {
            Path d = s.filter(p -> p.getFileName().toString().startsWith("ceiling-")).findFirst().orElseThrow();
            return Files.readString(d.resolve("ceiling.md"), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("🔴 ceiling — 계단마다 한 번씩 돌리고 SLO(p99 300ms)가 깨진 계단에서 멈춘다 · 그 앞이 천장 · 서버 쪽 숫자와 막힌 곳 후보")
    void ceilingStopsAtTheFirstStepThatBreaksTheSlo() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("FAKE_SUMMARY", "1", "FAKE_MS_PER_RATE", "2", "CEILING_RATES", "10,50,100,200,400",
                "PROM", "http://prom.lab:9090", "FAKE_PROM_UP", PROM_ONE.formatted("0.9"), "FAKE_PROM_MAX", PROM_ONE.formatted("3")),
                "ceiling", "browse");
        assertThat(r.code()).as(r.out()).isZero();
        List<String> calls = Files.readAllLines(tmp.resolve("k6.calls"));
        assertThat(calls).as("200 에서 멈춘다 — 400 은 돌리지 않는다").hasSize(4);
        assertThat(calls.get(2)).contains("RATE=100", "STAGES=30s:100,3m:100,10s:0");
        String md = ceilingMd();
        assertThat(md).contains("天井: 段 100 通過 · 200 で SLO 破れ", "p99 400ms > 300ms")
                .contains("| 100 | 500.0 | 200 | 0.000% | 通過 |")
                .contains("catalog-service CPU 90%", "catalog-service コネクション待ち 3")
                .as("파드당 요청/초 = 0.9 / 3").contains("| 0.3 |")
                .as("처리량 목표(browse 기본 1,000)와 견준다").contains("処理量の目標 1,000 リクエスト/秒(docs/91 §2-5): 天井 500.0 — 届かない(目標の 50%)");
        assertThat(Files.readString(tmp.resolve("curl.log"))).contains("time=", "kafka_consumer_fetch_manager_records_lag_max",
                "hikaricp_connections_pending");
        // 🐛 2026-11-24 실습: 서버 쪽 창은 k6 실행 전체(t0 ~ t1)였다 — order 는 계정 로그인 setup(부하 0, 200 계정 ≈ 4분)이 섞여
        //    CPU · 요청/초가 절반 아래로 희석됐다. 이제 유지 구간(hold 3m = 180초)만, 요청/초도 부하 구간(220초)으로 나눈다 — 가짜 k6 의
        //    rate 는 setup 을 흉내 내 절반이라 k6 rate 를 쓰면 위 '| 100 | 500.0 |' 이 깨진다. [JA] サーバー側の窓は維持区間だけ。
        assertThat(Files.readString(tmp.resolve("curl.log"))).as("유지 구간 3m = 180초 — 실행 전체(가짜는 빨라 최소 60초)가 아니다")
                .contains("[180s]").doesNotContain("[60s]");
        assertThat(ceilingMd()).contains("その段の維持区間の", "> 実習クラスタ基準").doesNotContain("本番クラスタ —");
    }

    @Test
    @DisplayName("🔴 ceiling — k6 가 0 · 99 밖으로 끝난 계단(부하가 돌지 않음)은 '통과' 가 아니라 측정 무효로 멈춘다(2026-11-21 운영 첫 측정)")
    void ceilingStopsWhenK6DidNotRun() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("FAKE_SUMMARY", "1", "FAKE_MS_PER_RATE", "1", "CEILING_RATES", "10,50,100", "K6_EXIT", "107"),
                "ceiling", "browse");
        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("段 10 — k6 が 107 で終わった(負荷が回らなかった, 測定無効)").doesNotContain("→ 通過");
        assertThat(Files.readAllLines(tmp.resolve("k6.calls"))).as("첫 계단에서 멈춘다").hasSize(1);
    }

    @Test
    @DisplayName("🔴 ceiling — k6 Job 시간 상한은 계단 길이 + 여유(최소 3600) · 직접 준 값은 그대로(2026-11-30 운영 60분 소크가 3600초에 끊김)")
    void ceilingJobTimeoutCoversTheStep() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("FAKE_SUMMARY", "1", "CEILING_RATES", "10", "CEILING_HOLD", "60m"), "ceiling", "browse");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readString(tmp.resolve("k6.env"))).as("30s + 3600 + 10 + 600").contains("K6_TIMEOUT_SECONDS=4240");

        r = run(Map.of("FAKE_SUMMARY", "1", "CEILING_RATES", "10"), "ceiling", "browse");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readString(tmp.resolve("k6.env"))).as("기본 3m 은 최소값").contains("K6_TIMEOUT_SECONDS=3600");

        r = run(Map.of("FAKE_SUMMARY", "1", "CEILING_RATES", "10", "CEILING_HOLD", "60m", "K6_TIMEOUT_SECONDS", "9000"), "ceiling", "browse");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readString(tmp.resolve("k6.env"))).as("직접 준 값").contains("K6_TIMEOUT_SECONDS=9000");
    }

    /** catalog 의 GC 종류 — jvm_gc_pause 의 gc 라벨 둘(SerialGC: 젊은 세대 Copy · 늙은 세대 MarkSweepCompact). */
    // [JA] catalog の GC の種類 — jvm_gc_pause の gc ラベル 2 つ(SerialGC: 若い世代 Copy · 古い世代 MarkSweepCompact)。
    private static final String PROM_GC_KINDS = "{\"status\":\"success\",\"data\":{\"result\":["
            + "{\"metric\":{\"service\":\"catalog-service\",\"gc\":\"Copy\"},\"value\":[1,\"40\"]},"
            + "{\"metric\":{\"service\":\"catalog-service\",\"gc\":\"MarkSweepCompact\"},\"value\":[1,\"2\"]}]}}";

    @Test
    @DisplayName("🔴 ceiling 은 PROM 이 없으면 k6 를 부르기 전에 멈춘다 — CEILING_NO_PROM=1 일 때만 k6 쪽만으로")
    void ceilingRefusesWithoutProm() throws Exception {
        // 🐛 2026-11-25 실습: 명령 앞의 오타(`epdnPROM=…`)로 PROM 이 빠져 30분 측정이 서버 쪽 숫자 없이 끝났다(경고 한 줄뿐).
        // [JA] 2026-11-25 実習: コマンド前のタイプミスで PROM が抜け、30 分の測定がサーバー側の数字なしで終わった(警告一行だけ)。
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(Map.of("FAKE_SUMMARY", "1", "CEILING_RATES", "10,50", "CEILING_NO_PROM", ""), "ceiling", "order");
        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("PROM がない", "CEILING_NO_PROM=1");
        assertThat(tmp.resolve("k6.calls")).as("k6 를 부르지 않았다").doesNotExist();
        Run ok = run(Map.of("FAKE_SUMMARY", "1", "CEILING_RATES", "10,50", "CEILING_NO_PROM", "1"), "ceiling", "order");
        assertThat(ok.code()).as(ok.out()).isZero();
    }

    @Test
    @DisplayName("🔴 ceiling rejudge — 끝난 회차의 서버 쪽 숫자를 계단의 유지 구간으로 다시 묻는다 · 원래 표는 .orig · 판정은 같다")
    void ceilingRejudgeFillsServerSide() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run first = run(Map.of("FAKE_SUMMARY", "1", "FAKE_MS_PER_RATE", "2", "CEILING_RATES", "10,50,100,200"), "ceiling", "browse");
        assertThat(first.code()).as(first.out()).isZero();
        assertThat(ceilingMd()).contains("天井: 段 100 通過 · 200 で SLO 破れ").doesNotContain("catalog-service CPU 90%");
        Path dir;
        try (Stream<Path> st = Files.list(tmp.resolve("results"))) {
            dir = st.filter(x -> x.getFileName().toString().startsWith("ceiling-")).findFirst().orElseThrow();
        }
        Files.deleteIfExists(tmp.resolve("k6.calls"));

        Run again = run(Map.of("PROM", "http://prom.lab:9090", "FAKE_PROM_UP", PROM_ONE.formatted("0.9"), "FAKE_PROM_MAX", PROM_ONE.formatted("3")),
                "ceiling", "rejudge", dir.toString());
        assertThat(again.code()).as(again.out()).isZero();
        assertThat(tmp.resolve("k6.calls")).as("부하를 다시 걸지 않는다").doesNotExist();
        assertThat(ceilingMd()).contains("天井: 段 100 通過 · 200 で SLO 破れ", "catalog-service CPU 90%", "catalog-service コネクション待ち 3");
        assertThat(Files.readString(tmp.resolve("curl.log"))).as("유지 구간 3m").contains("[180s]");
        assertThat(dir.resolve("ceiling.md.orig")).exists();
        assertThat(Files.readString(dir.resolve("ceiling.meta"))).contains("prom=http://prom.lab:9090", "rejudged=");

        assertThat(run(Map.of(), "ceiling", "rejudge", dir.toString()).out()).as("PROM 없이는 다시 묻지 않는다").contains("PROM が必要");
        assertThat(run(Map.of("PROM", "http://prom.lab:9090"), "ceiling", "rejudge", tmp.toString()).out()).contains("ceiling rejudge <結果フォルダ>");
    }

    private Map<String, String> gcProm(String overhead) {
        return Map.ofEntries(Map.entry("FAKE_SUMMARY", "1"), Map.entry("FAKE_MS_PER_RATE", "2"), Map.entry("CEILING_RATES", "10,50,100,200"),
                Map.entry("PROM", "http://prom.lab:9090"), Map.entry("FAKE_PROM_UP", PROM_ONE.formatted("0.9")),
                Map.entry("FAKE_PROM_MAX", PROM_ONE.formatted("3")), Map.entry("FAKE_PROM_GC", PROM_ONE.formatted(overhead)),
                Map.entry("FAKE_PROM_PAUSE", PROM_ONE.formatted("0.25")), Map.entry("FAKE_PROM_ALLOC", PROM_ONE.formatted("52428800")),
                Map.entry("FAKE_PROM_OLDGEN", PROM_ONE.formatted("0.93")), Map.entry("FAKE_PROM_GCTYPE", PROM_GC_KINDS));
    }

    @Test
    @DisplayName("🔴 ceiling — 서비스별 표에 GC(종류 · 부담 · 정지 · 파드당 할당 · GC 뒤 힙), 막힌 곳 후보에 GC 부담 ≥ 10% · GC 뒤 힙 ≥ 90% (docs/91 §4-3)")
    void ceilingReportsGcPerService() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(gcProm("0.12"), "ceiling", "browse");
        assertThat(r.code()).as(r.out()).isZero();
        String md = ceilingMd();
        assertThat(md).contains("catalog-service GC 負担 12%", "catalog-service GC 後ヒープ 93%")
                .contains("| GC | GC 負担(最大) | GC 停止(最大 ms) | Pod あたり割り当て MB/s | GC 後ヒープ(最大) |")
                .as("Copy · MarkSweepCompact → Serial 하나, 50 MiB/s ÷ 파드 3 = 16.7, 정지 0.25초 = 250ms")
                .contains("| Serial | 12.0% | 250 | 16.7 | 93% |");
        assertThat(Files.readString(tmp.resolve("curl.log"))).contains("jvm_gc_overhead", "jvm_gc_pause_seconds_max",
                "jvm_gc_memory_allocated_bytes_total", "pool=\"long-lived\"", "count by (service, gc) (jvm_gc_pause_seconds_count");
    }

    @Test
    @DisplayName("🔴 ceiling — GC 부담 후보의 문턱은 CEILING_GC_OVERHEAD(0 ~ 1 사이 소수만)")
    void ceilingGcOverheadThresholdIsConfigurable() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Map<String, String> env = new java.util.HashMap<>(gcProm("0.12"));
        env.put("CEILING_GC_OVERHEAD", "0.20");
        Run r = run(env, "ceiling", "browse");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(ceilingMd()).doesNotContain("GC 負担 12%").contains("GC 後ヒープ 93%");
        env.put("CEILING_GC_OVERHEAD", "12");
        Run bad = run(env, "ceiling", "browse");
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("CEILING_GC_OVERHEAD は 0 と 1 の間の小数");
    }

    @Test
    @DisplayName("🔴 ceiling — order 는 order_create 의 p99(1초)로, 5xx 비율 · 부하기 모자람도 멈춘다(부하기면 서버 천장은 모른다고 적는다)")
    void ceilingJudgesOrderCreateAnd5xxAndLoadGenerator() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run order = run(Map.of("FAKE_SUMMARY", "1", "CEILING_RATES", "100,300,400"), "ceiling", "order");
        assertThat(order.code()).as(order.out()).isZero();
        assertThat(order.out()).contains("p99 1200ms > 1000ms");
        assertThat(ceilingMd()).contains("天井: 段 300 通過 · 400 で SLO 破れ", "http_req_duration{name:order_create}")
                .as("order 는 처리량 목표 기본값이 없다").doesNotContain("処理量の目標");

        Files.walk(tmp.resolve("results")).sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        // 계단 50 의 요청 = 250/초 × 부하 구간 220초 = 55,000 — 5xx 550 이면 1.0%
        // [JA] 階段 50 の要求 = 250/秒 × 負荷区間 220 秒 = 55,000 — 5xx 550 なら 1.0%
        Run e5 = run(Map.of("FAKE_SUMMARY", "1", "FAKE_5XX_FROM", "50", "FAKE_5XX_COUNT", "550", "CEILING_RATES", "10,50,100", "CEILING_TARGET_RPS", "40"), "ceiling", "browse");
        assertThat(e5.out()).as("550 / 55,000 = 1.0% > 0.1%").contains("5xx 1.000% > 0.100%");
        assertThat(ceilingMd()).contains("天井: 段 10 通過 · 50 で SLO 破れ", "処理量の目標 40 リクエスト/秒(docs/91 §2-5): 天井 50.0 — 超える");

        Files.walk(tmp.resolve("results")).sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        run(Map.of("FAKE_SUMMARY", "1", "FAKE_DROP_FROM", "50", "CEILING_RATES", "10,50,100"), "ceiling", "browse");
        assertThat(ceilingMd()).contains("負荷機が先に足りなくなった — 段 50");
    }

    @Test
    @DisplayName("🔴 ceiling — dropped 가 VU 상한(도착률 × 반복 평균 ≥ 최대 VU)이면 '부하 VM 을 늘린다' 가 아니다 · 5xx 도 깨졌으면 서버 천장")
    void ceilingTellsVuCapFromLoadGenerator() throws Exception {
        // 🐛 2026-11-26 실습: 계단 70 에서 VU 200 이 모두 쓰이고 반복 3.1초(필요 217)였는데 "부하 VM 을 늘린다" · 머리말 "부하기가 먼저
        //    모자랐다(서버 천장은 모른다)" — 5xx 0.8% 는 게이트웨이 격벽이었다. [JA] VU 上限なのに「負荷 VM を増やす」と出た。
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        // 계단 50 × 반복 4초 = 필요 200 ≥ 최대 VU 200 × 0.95, 5xx 도 1.0%
        // [JA] 階段 50 × 反復 4 秒 = 必要 200 ≥ 最大 VU 200 × 0.95、5xx も 1.0%
        run(Map.of("FAKE_SUMMARY", "1", "FAKE_DROP_FROM", "50", "FAKE_5XX_FROM", "50", "FAKE_5XX_COUNT", "550",
                "FAKE_VUS_MAX", "200", "FAKE_ITER_MS", "4000", "CEILING_RATES", "10,50,100"), "ceiling", "order");
        assertThat(ceilingMd()).contains("天井: 段 10 通過 · 50 で SLO 破れ", "VU 上限にかかった(dropped 500 · 最大 VU 200 すべて使用", "必要 200")
                .doesNotContain("負荷 VM を増やす").doesNotContain("負荷機が先に足りなくなった");

        Files.walk(tmp.resolve("results")).sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        run(Map.of("FAKE_SUMMARY", "1", "FAKE_DROP_FROM", "50", "FAKE_VUS_MAX", "200", "FAKE_ITER_MS", "4000", "CEILING_RATES", "10,50,100"),
                "ceiling", "order");
        assertThat(ceilingMd()).as("SLO 는 지켰고 VU 만 모자람").contains("VU 上限に先にかかった — 段 50");

        Files.walk(tmp.resolve("results")).sorted(java.util.Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        // 반복 1초 → 필요 50 ≪ 최대 VU 200: VU 가 남았는데 못 보냈다 — 부하기 자체
        // [JA] 反復 1 秒 → 必要 50 ≪ 最大 VU 200: VU が余っているのに送れなかった — 負荷生成器そのもの
        run(Map.of("FAKE_SUMMARY", "1", "FAKE_DROP_FROM", "50", "FAKE_5XX_FROM", "50", "FAKE_5XX_COUNT", "550",
                "FAKE_VUS_MAX", "200", "FAKE_ITER_MS", "1000", "CEILING_RATES", "10,50,100"), "ceiling", "order");
        assertThat(ceilingMd()).contains("負荷 VM を増やす").doesNotContain("VU 上限");
    }

    @Test
    @DisplayName("🔴 ceiling — 막힌 곳 후보에 게이트웨이 라우트별 5xx · 격벽 남은 자리(상한의 10% 이하) — 5xx 를 직접 만든 곳")
    void ceilingHintsGatewayBulkhead() throws Exception {
        // 🐛 2026-11-26 실습: order 천장 세 회차의 5xx 가 모두 게이트웨이 격벽 orderServiceCircuitBreaker(파드당 25 · 대기 0)의
        //    거절이었는데 후보는 catalog 커넥션 대기뿐이었다. [JA] 5xx は全部バルクヘッド拒否だったが候補に出なかった。
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Map<String, String> env = new java.util.HashMap<>(gcProm("0.01"));
        env.put("FAKE_PROM_GW5XX", "{\"status\":\"success\",\"data\":{\"result\":["
                + "{\"metric\":{\"routeId\":\"order-service\"},\"value\":[1,\"404.2\"]},"
                + "{\"metric\":{\"routeId\":\"catalog-service\"},\"value\":[1,\"0\"]}]}}");
        env.put("FAKE_PROM_BHMIN", "{\"status\":\"success\",\"data\":{\"result\":["
                + "{\"metric\":{\"name\":\"orderServiceCircuitBreaker\"},\"value\":[1,\"1\"]},"
                + "{\"metric\":{\"name\":\"catalogServiceCircuitBreaker\"},\"value\":[1,\"21\"]}]}}");
        env.put("FAKE_PROM_BHMAX", "{\"status\":\"success\",\"data\":{\"result\":["
                + "{\"metric\":{\"name\":\"orderServiceCircuitBreaker\"},\"value\":[1,\"25\"]},"
                + "{\"metric\":{\"name\":\"catalogServiceCircuitBreaker\"},\"value\":[1,\"25\"]}]}}");
        Run r = run(env, "ceiling", "order");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(ceilingMd()).contains("ゲートウェイ → order-service 5xx 404件", "ゲートウェイの隔壁 orderServiceCircuitBreaker 残りの席 最小 1/25")
                .as("0건 라우트 · 남은 자리가 넉넉한 격벽은 후보가 아니다")
                .doesNotContain("ゲートウェイ → catalog-service").doesNotContain("catalogServiceCircuitBreaker");
        assertThat(Files.readString(tmp.resolve("curl.log"))).contains("httpStatusCode=~\"5..\"", "resilience4j_bulkhead_available_concurrent_calls");
    }

    @Test
    @DisplayName("🔴 ceiling — 운영 주소 · STAGES · SPLIT · 줄어드는 계단은 k6 전에 거절")
    void ceilingRefusesBeforeK6() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        assertThat(run(Map.of("GATEWAY", "https://www.ysyproject.com"), "ceiling", "browse").out()).contains("本番のアドレス");
        assertThat(run(Map.of("STAGES", "1m:10"), "ceiling", "browse").out()).contains("STAGES");
        assertThat(run(Map.of("SPLIT", "1/2"), "ceiling", "browse").out()).contains("SPLIT");
        assertThat(run(Map.of(), "ceiling", "spike").out()).contains("ceiling <browse|order|mixed>");
        assertThat(tmp.resolve("k6.calls")).doesNotExist();
        Run down = run(Map.of("FAKE_SUMMARY", "1", "CEILING_RATES", "50,20"), "ceiling", "browse");
        assertThat(down.code()).isNotZero();
        assertThat(down.out()).contains("大きくなる順");
    }

    private static String flags(int es) {
        return "{\"flags\":{\"catalog.search-engine\":{\"state\":\"ENABLED\",\"defaultVariant\":\"postgres\","
                + "\"targeting\":{\"fractional\":[[\"es\"," + es + "],[\"postgres\"," + (100 - es) + "]]}}}}";
    }

    @Test
    @DisplayName("🔴 ceiling browse — 이름 검색이 ES 로 가는데 색인이 비었으면 k6 전에 멈춘다(2026-11-23 실습: 폴백의 지연을 천장으로 쟀다)")
    void ceilingRefusesWhenNameSearchHitsAnEmptyEsIndex() throws Exception {
        assumeTrue(posix() && Files.isExecutable(Path.of("/usr/bin/python3")), "bash · python3 가 없다");
        Map<String, String> es = Map.of("FAKE_SUMMARY", "1", "CEILING_RATES", "10", "PRODUCTS", "10000000",
                "FAKE_SEARCH_ENGINE", "es", "FAKE_FLAGS", flags(100), "FAKE_ES_COUNT", "0");

        Run empty = run(es, "ceiling", "browse");
        assertThat(empty.code()).isNotZero();
        assertThat(empty.out()).contains("products-read が空だ", "PostgreSQL LIKE にフォールバック", "ops/03-enable-es-search.sh", "NAME_SEARCH=0");
        assertThat(tmp.resolve("k6.calls")).as("k6 전에").doesNotExist();
        assertThat(run(with(es, "FAKE_ES_READY", ""), "ceiling", "mixed").code()).as("mixed 도 browse 를 부른다").isNotZero();
        assertThat(tmp.resolve("k6.calls")).doesNotExist();
        // ops/53 search es — 배포 env 가 ConfigMap 보다 앞서고, 플래그 파일을 비우면 ConfigMap 의 비율(0%)과 무관하게 ES 100%
        // [JA] ops/53 search es — デプロイの env が ConfigMap より優先し、フラグファイルを空にすると ConfigMap の比率(0%)に関係なく ES 100%
        Map<String, String> switched = with(with(es, "FAKE_SEARCH_ENGINE", "postgres"), "FAKE_FLAGS", flags(0));
        assertThat(run(with(switched, "FAKE_POOL", "SEARCH_ENGINE=es\nFEATURE_FLAGS_FILE=\n"), "ceiling", "browse").out())
                .contains("products-read が空だ");

        Run indexed = run(with(es, "FAKE_ES_COUNT", "10000000"), "ceiling", "browse");
        assertThat(indexed.code()).as(indexed.out()).isZero();
        assertThat(indexed.out()).contains("ES インデックス products-read: 文書 10000000 (名前検索比率 0.2)");
        assertThat(run(with(es, "FAKE_ES_COUNT", "4000000"), "ceiling", "browse").out()).contains("インデックス文書 4000000 < PRODUCTS 10000000");

        // 이름 검색이 PostgreSQL 로 가거나 없으면 확인하지 않는다
        // [JA] 名前検索が PostgreSQL に行くか、なければ確認しない
        assertThat(run(with(es, "NAME_SEARCH", "0"), "ceiling", "browse").code()).isZero();
        assertThat(run(with(es, "FAKE_SEARCH_ENGINE", "postgres"), "ceiling", "browse").code()).isZero();
        assertThat(run(with(es, "FAKE_FLAGS", flags(0)), "ceiling", "browse").code()).isZero();
        assertThat(run(with(es, "CEILING_ES_CHECK", "0"), "ceiling", "browse").code()).isZero();
        Map<String, String> noScale = new java.util.HashMap<>(es);
        noScale.remove("PRODUCTS");
        assertThat(run(noScale, "ceiling", "browse").code()).as("데이터 규모 모드가 아니면 browse.js 의 이름 검색 기본은 0").isZero();
        // 플래그를 읽지 못하면 확인하는 쪽으로
        // [JA] フラグが読めなければ確認する側に
        assertThat(run(with(es, "FAKE_FLAGS", "not json"), "ceiling", "browse").code()).isNotZero();
    }

    private static Map<String, String> with(Map<String, String> base, String k, String v) {
        Map<String, String> m = new java.util.HashMap<>(base);
        m.put(k, v);
        return m;
    }

    // ── 운영 읽기 천장(docs/91 §4-2) ─────────────────────────────────────────
    // [JA] ── 運用の読み取り天井(docs/91 §4-2) ──

    private static final String PROD = "https://www.ysyproject.com";
    private static final String IN_CLUSTER = "https://gateway-server.ecommerce.svc.cluster.local:8000";

    private Map<String, String> prodReadonly(String... extra) {
        Map<String, String> env = new java.util.HashMap<>(Map.of("FAKE_URL", PROD, "PROD_READONLY", "1",
                "K6", tmp.resolve("bin/k6-job.sh").toString(), "GATEWAY", IN_CLUSTER, "CLIENT_IPS", "2000",
                "YES", "1", "UTC_HHMM", "1200", "ALERTMANAGER", "http://am.test:9093"));
        for (int i = 0; i + 1 < extra.length; i += 2) {
            env.put(extra[i], extra[i + 1]);
        }
        return env;
    }

    @Test
    @DisplayName("🔴 운영 클러스터 — PROD_READONLY 없이 · 쓰기 시나리오 · 바깥 주소 · 노드 k6 · 흉내 없음 · 상한 초과 · 백업 시간대 · STAGES 는 k6 전에 거절")
    void productionClusterRefusesAnythingButReadonlyBrowse() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        assertThat(run(Map.of("FAKE_URL", PROD, "GATEWAY", IN_CLUSTER, "RATE", "10"), "browse").out()).contains("PROD_READONLY=1");
        assertThat(run(prodReadonly("RATE", "10"), "order").out()).contains("browse · daily(読み取り)のみ");
        assertThat(run(prodReadonly("RATE", "10", "GATEWAY", "https://shop.lab"), "browse").out()).contains("クラスタ内ゲートウェイへのみ");
        assertThat(run(prodReadonly("RATE", "10", "K6", "k6"), "browse").out()).contains("K6=ops/tools/k6-job.sh");
        assertThat(run(prodReadonly("RATE", "10", "CLIENT_IPS", "0"), "browse").out()).contains("CLIENT_IPS ≥ 100");
        assertThat(run(prodReadonly("RATE", "500"), "browse").out()).contains("PROD_MAX_RATE");
        assertThat(run(prodReadonly("RATE", "10", "UTC_HHMM", "0330"), "browse").out()).contains("バックアップ · 整理の時間帯");
        assertThat(run(prodReadonly("RATE", "10", "STAGES", "1m:10"), "browse").out()).contains("STAGES を受けない");
        assertThat(run(prodReadonly("CEILING_RATES", "10,400"), "ceiling", "browse").out()).contains("PROD_MAX_RATE");
        assertThat(tmp.resolve("k6.calls")).as("거절은 모두 k6 전에").doesNotExist();
    }

    @Test
    @DisplayName("🔴 운영 읽기 천장 — 묵음을 한 번 걸고 끝나면 푼다 · 계단마다 클러스터 안 Job · 서버 지표는 job=\"spring-actuator\"(운영에는 environment 라벨이 없다)")
    void productionReadonlyCeilingSilencesAndUsesJobSelector() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(prodReadonly("CEILING_RATES", "10,50,100", "FAKE_SUMMARY", "1", "FAKE_MS_PER_RATE", "2",
                "PROM", "http://localhost:9090", "FAKE_PROM_UP", PROM_ONE.formatted("0.9"), "FAKE_PROM_MAX", PROM_ONE.formatted("3")),
                "ceiling", "browse");
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readAllLines(tmp.resolve("k6.calls"))).hasSize(3);
        String curl = Files.readString(tmp.resolve("curl.log"));
        assertThat(curl).contains("-X POST", "http://am.test:9093/api/v2/silences", "-X DELETE", "http://am.test:9093/api/v2/silence/sil-1");
        assertThat(curl.split("/api/v2/silences", -1)).as("묵음은 ceiling 이 한 번만(계단마다가 아니다)").hasSize(2);
        assertThat(curl).contains("job=\"spring-actuator\"").doesNotContain("environment=");
        // 🐛 2026-12-18 운영 격벽 25 · 50 측정의 표 끝에 '실습 클러스터 기준' 이 찍혔다 — 각주는 meta 의 cluster 로 가른다.
        // [JA] 本番の天井表の末尾に「実習クラスタ基準」と出ていた — 注記は meta の cluster で分ける。
        assertThat(ceilingMd()).contains("すべての段を通過", "> 本番クラスタ — お客様のリクエストが混ざった実際の値").doesNotContain("実習クラスタ基準");
    }

    @Test
    @DisplayName("🔴 운영 읽기 천장 — 묵음은 측정 전체를 덮는다: 계단마다 (올리기 + 유지 + 마무리) + 30분 — 유지 60분 · 올리기 3분 한 계단이면 95분(2026-12-06 HPA 3회차는 35분이었다)")
    void productionReadonlyCeilingSilenceCoversTheHold() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run soak = run(prodReadonly("CEILING_RATES", "100", "CEILING_HOLD", "60m", "CEILING_RAMP", "3m", "FAKE_SUMMARY", "1",
                "FAKE_MS_PER_RATE", "2", "PROM", "http://localhost:9090"), "ceiling", "browse");
        assertThat(soak.code()).as(soak.out()).isZero();
        assertThat(silenceMinutes(soak.out())).as("유지 60m + 올리기 3m + 10초 + 90초 → 65분 + 30분").isEqualTo(95);

        Run steps = run(prodReadonly("CEILING_RATES", "10,50,100", "FAKE_SUMMARY", "1", "FAKE_MS_PER_RATE", "2",
                "PROM", "http://localhost:9090"), "ceiling", "browse");
        assertThat(steps.code()).as(steps.out()).isZero();
        assertThat(silenceMinutes(steps.out())).as("기본(30s · 3m) 계단 셋 — 예전 식(45분)보다 짧아지지 않는다").isEqualTo(46);

        Run bad = run(prodReadonly("CEILING_RATES", "100", "CEILING_HOLD", "1h"), "ceiling", "browse");
        assertThat(bad.out()).contains("CEILING_HOLD · CEILING_RAMP は");
        assertThat(bad.out()).as("모양이 틀리면 묵음을 걸기 전에 멈춘다").doesNotContain("Alertmanager サイレンス");
    }

    private static int silenceMinutes(String out) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("Alertmanager サイレンス \\S+ — (\\d+)分").matcher(out);
        assertThat(m.find()).as(out).isTrue();
        return Integer.parseInt(m.group(1));
    }

    @Test
    @DisplayName("🔴 운영 읽기 — 묵음을 못 만들면 멈춘다(SILENCED=1 이면 손으로 건 것으로 보고 진행) · 보통 회차도 묵음을 건다")
    void productionReadonlyNeedsSilence() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run refused = run(prodReadonly("RATE", "20", "FAKE_SILENCE_FAIL", "1"), "browse");
        assertThat(refused.code()).isNotZero();
        assertThat(refused.out()).contains("サイレンスを作れなかった");
        assertThat(tmp.resolve("k6.calls")).doesNotExist();

        Run manual = run(prodReadonly("RATE", "20", "FAKE_SILENCE_FAIL", "1", "SILENCED", "1"), "browse");
        assertThat(manual.code()).as(manual.out()).isZero();
        Run auto = run(prodReadonly("RATE", "20"), "browse");
        assertThat(auto.code()).as(auto.out()).isZero();
        assertThat(Files.readString(tmp.resolve("curl.log"))).contains("/api/v2/silences", "/api/v2/silence/sil-1");
    }

    // ── 매일 트래픽 시험(docs/106) — ops/53 daily · ops/k6/daily.js ──────────────────────────
    // [JA] ── 毎日のトラフィック試験(docs/106) — ops/53 daily · ops/k6/daily.js ──

    @Test
    @DisplayName("🔴 daily — 읽기만(쓰기 메서드 · 검색 기록 비콘 없음) · 모든 주소에 probe=daily-load · 합성 머리 · 비율 합 100 · 멈춤 임계값 둘은 abortOnFail")
    void dailyScenarioIsReadOnlyAndMarked() throws Exception {
        String daily = read(repoRoot().resolve("ops/k6/daily.js"));
        String plan = read(repoRoot().resolve("ops/k6/daily-plan.js"));
        for (String src : List.of(daily, plan)) {
            assertThat(src).doesNotContainPattern("http\\.(post|put|patch|del|request|batch)\\(")
                    .doesNotContain("/api/search-log").doesNotContain("login(").doesNotContain("DEMO_PASSWORD");
        }
        assertThat(daily).contains("'X-Synthetic': PROBE")
                .contains("'http_req_failed{scenario:measure}': [{ threshold: 'rate<0.01', abortOnFail: true, delayAbortEval: ABORT_DELAY }]")
                .contains("'http_req_duration{scenario:measure}': [{ threshold: 'p(99)<2000', abortOnFail: true, delayAbortEval: ABORT_DELAY }]")
                .contains("const ABORT_DELAY = abortDelay(WARMUP);")
                .contains("open('./daily-terms.txt')").contains("open('./autocomplete-prefixes.txt')");
        assertThat(daily).as("자동완성이 없는 클러스터(배포 전)는 그 종류를 빼고 — 빼지 않으면 10% 실패로 매일 멈춘다")
                .contains("while (kind === 'suggest' && !data.suggest)").contains("pathFor('suggest', { prefixes: PREFIXES })");
        List<String> terms = Files.readAllLines(repoRoot().resolve("ops/k6/daily-terms.txt")).stream()
                .filter(l -> !l.isBlank() && !l.startsWith("#")).toList();
        assertThat(terms).as("고정 검색어 200 · 겹침 없음 · 3글자 이상").hasSize(200).doesNotHaveDuplicates()
                .allMatch(t -> t.length() >= 3 && !t.contains("@"));
        assumeTrue(hasNode(), "node 가 없다");
        Path probe = tmp.resolve("daily-plan.mjs");
        Files.writeString(probe, """
                import { MIX, pickKind, pathFor, abortDelay } from '%s';
                const sum = MIX.reduce((a, [, w]) => a + w, 0);
                const d = { categories: ['7'], products: ['slug-1'], terms: ['wireless earbuds'], prefixes: ['la'] };
                const paths = MIX.map(([k]) => pathFor(k, d));
                const seen = new Set(); for (let i = 0; i < 10000; i++) seen.add(pickKind());
                const delays = [abortDelay('1m'), abortDelay('30s'), abortDelay('1m30s'), abortDelay('2m', 30)].join(',');
                console.log(JSON.stringify({ sum, paths, kinds: seen.size, n: MIX.length, last: pickKind(0.9999999), first: pickKind(0), delays }));
                """.formatted(repoRoot().resolve("ops/k6/daily-plan.js").toUri()));
        Process p = new ProcessBuilder("node", probe.toString()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        assertThat(out).contains("\"sum\":100").contains("\"first\":\"home\"").contains("\"last\":\"suggest\"");
        // 🐛 2026-11-30 운영 첫 실행: 판정이 시험 시작 60초(= 데움 끝)부터라 측정 첫 30건으로 멈췄다 — 데움 + 60초
        // [JA] 🐛 2026-11-30 本番の初回: 判定が試験開始 60 秒(= ウォームアップ終わり)からで、測定の最初の 30 件で中断した — ウォームアップ + 60 秒
        assertThat(out).as("멈춤 판정 지연 = 데움 + 60초").contains("\"delays\":\"120s,90s,150s,150s\"");
        assertThat(out.replaceAll(".*\"kinds\":(\\d+),\"n\":(\\d+).*\\s*", "$1=$2")).as("모든 종류가 나온다").isEqualTo("6=6");
        String paths = out.replaceAll("(?s).*\"paths\":\\[(.*?)\\].*", "$1");
        assertThat(paths.split("\",\"")).hasSize(6).allMatch(x -> x.contains("probe=daily-load"));
        assertThat(paths).contains("/autocomplete-service/api/suggest?q=la", "search=wireless%20earbuds", "lowPrice=");
    }

    @Test
    @DisplayName("🔴 daily(운영) — PROD_READONLY 로만 · 길이 고정 · 묵음은 지연 경보만(5xx · 탐침 · SLO 오류는 묵음 밖) · 손님 IP 흉내 없이는 어디서나 거절")
    void dailyInProductionSilencesLatencyOnly() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Run r = run(prodReadonly("RATE", "20"), "daily");
        assertThat(r.code()).as(r.out()).isZero();
        String argv = read(tmp.resolve("k6.args"));
        assertThat(argv).contains("RATE=20", "CLIENT_IPS=2000", "--quiet").endsWith("daily.js\n");
        String curl = Files.readString(tmp.resolve("curl.log"));
        String body = curl.lines().filter(l -> l.contains("/api/v2/silences")).findFirst().orElseThrow();
        assertThat(body).contains("HighP99Latency|SloLatencyBudgetBurnFast|SloLatencyBudgetBurnSlow")
                .doesNotContain("High5xxRate").doesNotContain("SiteProbeDown").doesNotContain("Slo.*").contains("docs/106");
        assertThat(curl).contains("/api/v2/silence/sil-1");

        Files.deleteIfExists(tmp.resolve("k6.calls"));
        assertThat(run(prodReadonly("RATE", "20", "DURATION", "30m"), "daily").out()).contains("長さが固定");
        assertThat(run(prodReadonly("RATE", "20", "WARMUP", "5m"), "daily").out()).contains("長さが固定");
        assertThat(run(prodReadonly("RATE", "20", "CLIENT_IPS", "0"), "daily").out()).contains("CLIENT_IPS ≥ 100");
        assertThat(run(Map.of("GATEWAY", "https://shop.lab"), "daily").out()).as("실습도 흉내 없이는 — 한 IP 면 초당 20 이 유입 제한과 같다")
                .contains("CLIENT_IPS ≥ 100");
        assertThat(run(Map.of("GATEWAY", "https://shop.lab", "CLIENT_IPS", "2000", "STAGES", "1m:10"), "daily").out()).contains("STAGES");
        assertThat(tmp.resolve("k6.calls")).as("거절은 모두 k6 전에").doesNotExist();
        Run lab = run(Map.of("GATEWAY", "https://shop.lab", "CLIENT_IPS", "2000", "WARMUP", "10s", "DURATION", "30s"), "daily");
        assertThat(lab.code()).as(lab.out()).isZero();
        assertThat(read(tmp.resolve("k6.args"))).contains("WARMUP=10s", "DURATION=30s");
    }

    // ── k6-job.sh — k6 를 클러스터 안 Job 으로 ──────────────────────────────────
    // [JA] ── k6-job.sh — k6 をクラスター内の Job で ──

    private Run k6Job(Map<String, String> env, String... args) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("jobbin"));
        exe(bin.resolve("kubectl"), """
                echo "kubectl $*" >> "$FAKE/kubectl.log"
                case "$*" in
                  *"apply -f -"*) cat > "$FAKE/job.yaml" ;;
                  *"get pods -l job-name"*) printf 'k6-pod-1' ;;
                  *"jsonpath={.status.phase}"*) printf 'Succeeded' ;;
                  *"logs -f k6-pod-1"*) printf 'running\n=====K6-SUMMARY-BEGIN=====\n{"metrics":{"http_reqs":{"count":3}}}\n\n=====K6-SUMMARY-END=====\n' ;;
                  *"exitCode"*) printf '%s' "${FAKE_RC:-0}" ;;
                esac
                """);
        List<String> cmd = new ArrayList<>(List.of("bash", repoRoot().resolve("ops/tools/k6-job.sh").toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(tmp.toFile()).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().put("FAKE", tmp.toString());
        pb.environment().remove("DEMO_PASSWORD");
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("🔴 k6-job.sh — 같은 인자로 Job 을 띄워 요약을 돌려준다: 판 고정 이미지 · 공개 CA(ca.crt)만 · 비루트 · 종료 코드는 k6 의 것 · 끝나면 지운다 · 비밀은 거절")
    void k6JobRunsTheScenarioInsideTheCluster() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        Path summary = tmp.resolve("out/summary.json");
        Run r = k6Job(Map.of("FAKE_RC", "99"), "run", "--summary-export", summary.toString(),
                "-e", "GATEWAY=" + IN_CLUSTER, "-e", "CLIENT_IPS=2000", repoRoot().resolve("ops/k6/browse.js").toString());
        assertThat(r.code()).as(r.out()).isEqualTo(99);
        assertThat(Files.readString(summary)).contains("\"http_reqs\"");

        Map<String, Object> job = new org.yaml.snakeyaml.Yaml().load(Files.readString(tmp.resolve("job.yaml")));
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) job.get("spec")).get("template")).get("spec");
        Map<String, Object> c = ((List<Map<String, Object>>) pod.get("containers")).get(0);
        assertThat((String) c.get("image")).matches("grafana/k6:\\d+\\.\\d+\\.\\d+");
        assertThat((List<String>) c.get("args")).containsSequence("k6", "run", "--summary-export", "/out/summary.json")
                .contains("GATEWAY=" + IN_CLUSTER, "/scripts/browse.js");
        assertThat(String.valueOf(pod.get("volumes"))).contains("tls-keystore", "ca.crt").doesNotContain("keystore.p12", "password");
        assertThat(String.valueOf(pod.get("securityContext"))).contains("runAsNonRoot=true");
        assertThat(String.valueOf(c.get("env"))).contains("SSL_CERT_FILE");
        String kubectl = Files.readString(tmp.resolve("kubectl.log"));
        assertThat(kubectl).contains("create configmap", "--from-file=lib.js=", "--from-file=browse.js=", "delete job", "delete configmap");
        assertThat(kubectl).as("고정 목록(*.txt)도 — daily · autocomplete 가 Job 안에서 open() 한다(2026-11-29 전에는 빠졌다)")
                .contains("--from-file=daily-terms.txt=", "--from-file=autocomplete-prefixes.txt=");

        Run secret = k6Job(Map.of("DEMO_PASSWORD", "S3cret-demo-pw!9"), "run", repoRoot().resolve("ops/k6/browse.js").toString());
        assertThat(secret.code()).isNotZero();
        assertThat(secret.out()).contains("秘密").doesNotContain("S3cret-demo-pw!9");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("🔴 k6-job.sh — 앱 노드(ecommerce.io/role=app)에는 k6 파드를 두지 않는다(실험 뒤 drain · Stop 하는 노드 — 2026-12-06 HPA 3회차) · K6_AVOID_ROLES 로 바꾸고 빈 값이면 제한 없음")
    void k6JobAvoidsTheAppNode() throws Exception {
        assumeTrue(posix(), "bash · POSIX 권한이 없다");
        String browse = repoRoot().resolve("ops/k6/browse.js").toString();
        Run r = k6Job(Map.of(), "run", "-e", "GATEWAY=" + IN_CLUSTER, browse);
        assertThat(r.code()).as(r.out()).isZero();
        Map<String, Object> job = new org.yaml.snakeyaml.Yaml().load(Files.readString(tmp.resolve("job.yaml")));
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) job.get("spec")).get("template")).get("spec");
        Map<String, Object> required = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) pod.get("affinity"))
                .get("nodeAffinity")).get("requiredDuringSchedulingIgnoredDuringExecution");
        Map<String, Object> expr = ((List<Map<String, Object>>) ((List<Map<String, Object>>) required.get("nodeSelectorTerms")).get(0)
                .get("matchExpressions")).get(0);
        assertThat(expr).containsEntry("key", "ecommerce.io/role").containsEntry("operator", "NotIn");
        assertThat((List<String>) expr.get("values")).containsExactly("app");

        k6Job(Map.of("K6_AVOID_ROLES", "app,remote"), "run", browse);
        assertThat(Files.readString(tmp.resolve("job.yaml"))).contains("values: [\"app\", \"remote\"]");
        k6Job(Map.of("K6_AVOID_ROLES", ""), "run", browse);
        assertThat(Files.readString(tmp.resolve("job.yaml"))).doesNotContain("affinity");
        Run bad = k6Job(Map.of("K6_AVOID_ROLES", "app\"]}"), "run", browse);
        assertThat(bad.code()).isNotZero();
        assertThat(bad.out()).contains("K6_AVOID_ROLES");
    }
}
