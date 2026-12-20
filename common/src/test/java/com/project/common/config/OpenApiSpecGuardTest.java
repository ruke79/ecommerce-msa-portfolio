package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 커밋된 API 명세({@code docs/api/*.json}, docs/128)에 손님 것이 아닌 것이 없다(B-126).
 *
 * <p>운영에서 springdoc 을 끈 까닭(docs/57 §12)이 명세에 관리자 API 의 전체 모양이 있어서였다. 명세를 파일로 커밋하면 같은 것이
 * 저장소로 나간다. 추출기({@code OpenApiSpec})가 빼지만, 새 관리자 엔드포인트가 흔한 경로({@code /add} · {@code /update})로 생기면
 * 경로 규칙은 모른다 — 그래서 여기서 <b>컨트롤러 소스의 판정</b>(관리자 · 내부 호출 검사)으로 따로 본다.
 *
 * <p>[JA] コミットした API 仕様に顧客のもの以外がない。生成器が除くが、普通のパスで新しい管理者エンドポイントができるとパス規則では
 * 分からない — コントローラーのソースの判定(管理者 · 内部呼び出しの検査)で別に確かめる。
 */
@DisplayName("🔴 B-126: 커밋된 API 명세 — 내부 · 관리자 엔드포인트 없음")
class OpenApiSpecGuardTest {

    /** 본문에 이것이 있으면 손님이 부르는 것이 아니다 — 거절로 시작하는 판정만(환불처럼 손님 · 관리자가 함께 쓰는 것은 부정이 없다).
     *  [JA] 本文にこれがあれば顧客が呼ぶものではない — 拒否で始まる判定だけ(返金のように顧客 · 管理者が共用するものは否定がない)。 */
    private static final Pattern STAFF_ONLY = Pattern.compile(
            "InternalCallGuard\\.allowed\\(|!\\s*(InternalCallGuard\\.)?isAdmin\\(|equalsIgnoreCase\\(\"ROLE_ADMIN\"\\)");

    private static final Path API = root().resolve("docs/api");

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static Map<String, JsonNode> specs() throws IOException {
        Map<String, JsonNode> out = new TreeMap<>();
        try (Stream<Path> files = Files.list(API)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".json")).toList()) {
                out.put(f.getFileName().toString().replace(".json", ""), new ObjectMapper().readTree(Files.readString(f)));
            }
        }
        assertThat(out).as("docs/api 의 명세").isNotEmpty();
        return out;
    }

    private static List<String> paths(JsonNode spec) {
        List<String> out = new ArrayList<>();
        spec.path("paths").fieldNames().forEachRemaining(out::add);
        return out;
    }

    /** 경로 변수 이름은 지우고 비교한다.
     *  [JA] パス変数の名前は消して比べる。 */
    private static String shape(String path) {
        return path.replaceAll("\\{[^/}]+}", "{}");
    }

    @Test
    @DisplayName("🔴 관리자 · 내부 판정이 있는 엔드포인트는 명세에 없다 — 경로 이름이 아니라 컨트롤러 소스로 본다")
    void noEndpointThatRejectsCustomers() throws IOException {
        Map<String, JsonNode> specs = specs();
        List<String> leaked = new ArrayList<>();
        int staff = 0;
        for (InternalEndpointGuardTest.Endpoint e : InternalEndpointGuardTest.endpoints()) {
            // 메서드 본문만 — 다음 메서드의 애너테이션 앞까지 잘려 있다
            // [JA] メソッドの本文だけ — 次のメソッドのアノテーションの手前で切ってある
            if (!STAFF_ONLY.matcher(e.body()).find()) {
                continue;
            }
            staff++;
            JsonNode spec = specs.get(e.module());
            if (spec != null && paths(spec).stream().anyMatch(p -> shape(p).equals(shape("/" + e.module() + e.path())))) {
                leaked.add(e.module() + e.path());
            }
        }
        assertThat(staff).as("판정이 있는 엔드포인트를 거의 못 찾았다 — 정규식이 깨졌다").isGreaterThan(15);
        assertThat(leaked).as("손님이 부를 수 없는 엔드포인트가 명세에 있다 — 그 서비스 OpenApiSpecTest 의 staff 에 더한다").isEmpty();
    }

    @Test
    @DisplayName("🔴 /internal/ · /admin · 상담원 화면 · 내부 호출 규칙의 경로가 없다")
    void noInternalPaths() throws IOException {
        List<String> prefixes = InternalEndpointGuardTest.rulePrefixes();
        specs().forEach((service, spec) -> assertThat(paths(spec)).as(service).allSatisfy(p -> {
            String inside = p.substring(service.length() + 1);
            assertThat(p).startsWith("/" + service + "/").doesNotContain("/internal/", "/support/desk/").doesNotMatch(".*/admin(/.*)?$");
            assertThat(prefixes).noneMatch(inside::startsWith);
        }));
    }

    @Test
    @DisplayName("🔴 catalog 의 쓰기는 검색 비컨 하나 — 나머지는 AdminWriteInterceptor 가 관리자만 통과시킨다")
    void catalogWritesAreAdminOnly() throws IOException {
        List<String> writes = new ArrayList<>();
        specs().get("catalog-service").path("paths").fields().forEachRemaining(p -> p.getValue().fieldNames().forEachRemaining(m -> {
            if (!m.equals("get")) {
                writes.add(m + " " + p.getKey());
            }
        }));
        assertThat(writes).containsExactly("post /catalog-service/api/search-log");
    }

    @Test
    @DisplayName("게이트웨이가 넣는 신원 헤더는 손님의 입력이 아니다 — 명세에 없다")
    void noIdentityHeaders() throws IOException {
        try (Stream<Path> files = Files.list(API)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".json")).toList()) {
                assertThat(Files.readString(f)).as(f.getFileName().toString())
                        .doesNotContain("\"User-Id\"", "\"User-Role\"", "\"User-Email\"", "\"User-Demo\"");
            }
        }
    }

    @Test
    @DisplayName("손님이 닿는 컨트롤러가 있는 서비스는 모두 명세가 있고, 보는 화면(index.html)이 그 명세를 모두 고를 수 있다")
    void everyServiceIsListed() throws IOException {
        TreeSet<String> modules = new TreeSet<>();
        InternalEndpointGuardTest.endpoints().forEach(e -> modules.add(e.module()));
        modules.remove("gateway-server");   // 폴백뿐이다   ／ [JA] フォールバックだけ
        assertThat(specs().keySet()).containsExactlyElementsOf(modules);

        String html = Files.readString(API.resolve("index.html"));
        assertThat(modules).allSatisfy(m -> assertThat(html).contains("\"" + m + "\""));
        // 바깥 스크립트는 판을 고정하고 무결성 해시를 건다 — 명세 화면이 남의 코드를 바꿔 실행하지 않게
        // [JA] 外部スクリプトはバージョンを固定し完全性ハッシュを付ける — 仕様の画面が他人の差し替えたコードを実行しないように
        assertThat(html.lines().filter(l -> l.contains("https://cdn."))).hasSize(3)
                .allSatisfy(l -> assertThat(l).containsPattern("swagger-ui-dist@\\d+\\.\\d+\\.\\d+/").contains("integrity=\"sha384-"));
    }

    /** 손님 경로 — 로그인 · 상품 검색 · 장바구니 · 쿠폰 · 주문 · 결제 · 배송지. 여기 든 것은 설명과 응답 모양을 적는다(docs/128 §4).
     *  [JA] 顧客向けの経路 — ログイン · 商品検索 · カート · クーポン · 注文 · 決済 · 配送先。説明と応答の形を書く(docs/128 §4)。 */
    private static final Pattern GUEST = Pattern.compile("^/(cart-service|coupon-service|order-service|saga-projection|autocomplete-service"
            + "|catalog-service/api/(search$|products?/|category/|stock$|colors?/|cart/|\\{)"
            + "|user-service/api/(auth/public/|auth/logout$|token/|user/profile/(address|save_address|select|delete)))");

    @Test
    @DisplayName("🔴 손님 경로의 엔드포인트는 모두 설명(summary)이 있고 응답이 빈 object 가 아니다 — 로그인 · 로그아웃(필터)도 있다")
    void guestPathsAreDescribed() throws IOException {
        List<String> missing = new ArrayList<>();
        int[] seen = {0};
        specs().forEach((service, spec) -> spec.path("paths").fields().forEachRemaining(p -> {
            if (!GUEST.matcher(p.getKey()).find()) {
                return;
            }
            p.getValue().fields().forEachRemaining(op -> {
                seen[0]++;
                String name = op.getKey() + " " + p.getKey();
                if (op.getValue().path("summary").asText().isBlank()) {
                    missing.add(name + " — summary 없음");
                }
                op.getValue().path("responses").forEach(r -> r.path("content").forEach(media -> {
                    JsonNode schema = media.path("schema");
                    if (schema.size() == 1 && schema.path("type").asText().equals("object")) {
                        missing.add(name + " — 응답 모양 없음(ResponseEntity<?> 는 빈 object 로 나온다)");
                    }
                }));
            });
        }));
        assertThat(seen[0]).as("손님 경로를 거의 못 찾았다 — 정규식이 깨졌다").isGreaterThan(60);
        assertThat(missing).as("@Operation · @ApiResponse 를 적는다").isEmpty();
        assertThat(paths(specs().get("user-service"))).contains("/user-service/api/auth/public/signin", "/user-service/api/auth/logout");
    }
}
