package com.project.common.openapi;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.mockito.Mockito;
import org.springdoc.core.customizers.GlobalOpenApiCustomizer;
import org.springdoc.core.customizers.GlobalOperationCustomizer;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.jackson2.autoconfigure.Jackson2AutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.type.classreading.CachingMetadataReaderFactory;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.HandlerMethod;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;

import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContext;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;

/**
 * 서비스의 OpenAPI 명세를 뽑아 {@code docs/api/<서비스>.json} 과 맞춰 본다(docs/128).
 *
 * <p><b>앱을 띄우지 않는다.</b> 컨트롤러만 Mockito 로 세우고(메서드를 부를 일이 없다 — springdoc 은 매핑과 타입만 읽는다) springdoc 을
 * 붙인다. DB · Kafka · 컨테이너가 필요 없어 단위 단계에서 돈다. 운영에서 springdoc 을 끈 결정(docs/57 §12)도 그대로다.
 *
 * <p><b>명세에 들어가는 것은 손님이 게이트웨이로 부를 수 있는 것뿐이다.</b> 라우트가 없는 경로 · {@code /internal/} · 내부 호출 규칙의
 * 경로 · {@code /admin} · 서비스가 {@link #staff} 로 적은 운영자 경로는 뺀다. 빠뜨린 것이 없는지는 common 의 {@code OpenApiSpecGuardTest} 가
 * 컨트롤러 소스로 다시 본다.
 *
 * <p>다시 만들기: {@code ./gradlew :모듈:test --tests '*OpenApiSpecTest' -PupdateApiDocs}
 *
 * <p>[JA] サービスの OpenAPI 仕様を生成し docs/api/ の JSON と突き合わせる。アプリは起動しない — コントローラーだけを Mockito で立て、
 * springdoc にマッピングと型を読ませる。仕様に入るのは顧客がゲートウェイ経由で呼べるものだけ(内部 · 管理者の経路は除く)。
 */
public final class OpenApiSpec {

    /** 게이트웨이가 토큰에서 만들어 넣는 헤더 — 손님이 보내는 값이 아니다(보내도 지운다).
     *  [JA] ゲートウェイがトークンから作って入れるヘッダー — 顧客が送る値ではない(送っても消す)。 */
    private static final Set<String> GATEWAY_HEADERS = Set.of("user-id", "user-email", "user-role", "user-demo");

    /** springdoc 자동 설정 가운데 쓰는 것 — Kotlin · HATEOAS · Data REST 는 쓰지 않는다.
     *  [JA] springdoc の自動設定のうち使うもの — Kotlin · HATEOAS · Data REST は使わない。 */
    private static final List<String> SPRINGDOC = List.of(
            "org.springdoc.core.configuration.SpringDocConfiguration",
            "org.springdoc.core.properties.SpringDocConfigProperties",
            "org.springdoc.core.configuration.SpringDocPageableConfiguration",
            "org.springdoc.core.configuration.SpringDocSortConfiguration",
            "org.springdoc.core.configuration.SpringDocSecurityConfiguration",
            "org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration");

    private final String service;
    private final String title;
    private final List<String> basePackages;
    private final Set<String> staff = new TreeSet<>();

    private Set<String> openWrites;
    private final Map<String, Map<PathItem.HttpMethod, Operation>> filterOperations = new TreeMap<>();

    private OpenApiSpec(String service, String title, List<String> basePackages) {
        this.service = service;
        this.title = title;
        this.basePackages = basePackages;
    }

    public static OpenApiSpec of(String service, String title, String... basePackages) {
        return new OpenApiSpec(service, title, List.of(basePackages));
    }

    /** 운영자 · 상담원 전용인데 경로만으로는 알 수 없는 것 — {@code "POST /api/coupon/add"}, {@code "/api/x/**"} 는 그 아래 전부.
     *  [JA] 管理者 · サポート担当専用だが、パスだけでは分からないもの — "/api/x/**" はその下すべて。 */
    public OpenApiSpec staff(String... operations) {
        staff.addAll(List.of(operations));
        return this;
    }

    /** 쓰기는 모두 관리자 전용이고 여기 적은 것만 예외다(catalog — AdminWriteInterceptor 가 경로가 아니라 메서드로 막는다).
     *  [JA] 書き込みはすべて管理者専用で、ここに書いたものだけが例外(catalog — AdminWriteInterceptor がメソッドで止める)。 */
    public OpenApiSpec staffWritesExcept(String... operations) {
        openWrites = Set.of(operations);
        return this;
    }

    /** 컨트롤러가 아니라 서블릿 필터가 받는 요청(로그인 · 로그아웃) — springdoc 이 보지 못하므로 적어 준다.
     *  [JA] コントローラーではなくサーブレットフィルターが受けるリクエスト(ログイン · ログアウト) — springdoc には見えないので書いて渡す。 */
    public OpenApiSpec filter(PathItem.HttpMethod method, String path, Operation operation) {
        filterOperations.computeIfAbsent(path, p -> new TreeMap<>()).put(method, operation);
        return this;
    }

    // 필터가 받는 요청의 본문 · 응답 — 스키마는 실제 DTO 에서 만든다
    // [JA] フィルターが受けるリクエストの本文 · 応答 — スキーマは実際の DTO から作る
    private static final Set<Class<?>> FILTER_TYPES = new java.util.LinkedHashSet<>();

    private static Content of(Class<?> type) {
        FILTER_TYPES.add(type);
        return new Content().addMediaType("application/json",
                new MediaType().schema(new Schema<>().$ref("#/components/schemas/" + type.getSimpleName())));
    }

    public static RequestBody jsonBody(Class<?> type) {
        return new RequestBody().required(true).content(of(type));
    }

    public static ApiResponse json(String description, Class<?> type) {
        return new ApiResponse().description(description).content(of(type));
    }

    /** 본문이 {@code {"message": …}} 인 응답.
     *  [JA] 本文が {"message": …} の応答。 */
    public static ApiResponse error(String description) {
        return new ApiResponse().description(description).content(new Content().addMediaType("application/json",
                new MediaType().schema(new Schema<>().$ref("#/components/schemas/MessageResponse"))));
    }

    /** 커밋된 명세와 같은지 본다. {@code -PupdateApiDocs} 면 새로 쓴다.
     *  [JA] コミットした仕様と同じかを見る。-PupdateApiDocs なら書き直す。 */
    public void verify() throws Exception {
        Path file = repoRoot().resolve("docs/api").resolve(service + ".json");
        String now = generate();
        if (Boolean.getBoolean("updateApiDocs")) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, now);
            return;
        }
        assertThat(file).as("명세가 없다 — ./gradlew :%s:test --tests '*OpenApiSpecTest' -PupdateApiDocs", service).exists();
        assertThat(now).as("API 가 바뀌었는데 docs/api/%s.json 이 옛것이다 — "
                + "./gradlew :%s:test --tests '*OpenApiSpecTest' -PupdateApiDocs 로 다시 만들어 함께 커밋한다", service, service)
                .isEqualTo(Files.readString(file));
    }

    String generate() throws Exception {
        List<Class<?>> controllers = controllers();
        assertThat(controllers).as("%s 의 컨트롤러", basePackages).isNotEmpty();
        GatewayRoutes routes = GatewayRoutes.load(repoRoot());
        List<String> internal = internalPrefixes();
        Set<String> unusedStaff = new TreeSet<>(staff);
        Map<Operation, HandlerMethod> handlers = new java.util.IdentityHashMap<>();
        Types types = new Types();

        List<Class<?>> auto = new ArrayList<>(List.of(Jackson2AutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
                DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class));
        boolean springData = org.springframework.util.ClassUtils.isPresent("org.springframework.data.domain.Pageable", null);
        for (String name : SPRINGDOC) {
            if (!springData && (name.contains("Pageable") || name.contains("Sort"))) {
                continue;   // Spring Data 를 쓰지 않는 서비스(autocomplete)   ／ [JA] Spring Data を使わないサービス(autocomplete)
            }
            try {
                Class<?> c = Class.forName(name);
                c.getDeclaredMethods();   // 서명의 타입까지 있는가(Spring Security · Data REST …)   ／ [JA] シグネチャの型まで揃っているか(Spring Security · Data REST …)
                auto.add(c);
            } catch (NoClassDefFoundError notOnThisClasspath) {
                // 이 서비스가 쓰지 않는 기능의 설정 — Boot 도 @ConditionalOnClass 로 뺀다
                // [JA] このサービスが使わない機能の設定 — Boot も @ConditionalOnClass で外す
            }
        }

        String[] json = new String[1];
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(auto.toArray(Class<?>[]::new)))
                .withPropertyValues("springdoc.api-docs.enabled=true", "springdoc.swagger-ui.enabled=false",
                        // 응답이 ResponseEntity<?> 라도 200 은 남긴다 — */* 대신 JSON
                        // [JA] 応答が ResponseEntity<?> でも 200 は残す — */* ではなく JSON
                        "springdoc.default-produces-media-type=application/json",
                        // 예외 처리기(@ControllerAdvice)는 띄우지 않는다 — 오류 응답은 엔드포인트의 애너테이션이 말한다
                        // [JA] 例外ハンドラー(@ControllerAdvice)は立てない — エラー応答はエンドポイントのアノテーションが示す
                        "springdoc.override-with-generic-response=false")
                .withInitializer(ctx -> controllers.forEach(c ->
                        // registerSingleton — 의존성 주입 후처리를 지나지 않는다(@Autowired 필드를 채울 빈이 없다)
                        // [JA] registerSingleton — 依存性注入の後処理を通らない(@Autowired フィールドを埋める Bean がない)
                        ctx.getBeanFactory().registerSingleton(c.getName(), Mockito.mock(c))))
                .withBean(GlobalOperationCustomizer.class, () -> (op, handler) -> {
                    handlers.put(op, handler);
                    return op;
                })
                .withBean(GlobalOpenApiCustomizer.class, () -> api ->
                        customize(api, routes, internal, unusedStaff, handlers))
                .withBean(Types.class, () -> types)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    var result = MockMvcBuilders.webAppContextSetup(ctx).build()
                            .perform(MockMvcRequestBuilders.get("/v3/api-docs")).andReturn().getResponse();
                    assertThat(result.getStatus()).as(result.getContentAsString()).isEqualTo(200);
                    json[0] = result.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                });
        assertThat(unusedStaff).as("staff 로 적었는데 없는 경로 — 바뀌었으면 목록도 고친다").isEmpty();
        assertThat(types.clashes()).as("이름이 같은 서로 다른 DTO — 명세에서 하나로 합쳐져 틀린 모양이 나온다").isEmpty();
        return pretty(json[0]);
    }

    // ── 명세 다듬기 ──────────────────────────────────────────────────────────
    // [JA] 仕様の整形

    private void customize(OpenAPI api, GatewayRoutes routes, List<String> internal, Set<String> unusedStaff,
            Map<Operation, HandlerMethod> handlers) {
        api.info(new Info().title(title).version("1"));
        api.servers(List.of(new Server().url("/")));
        if (api.getComponents() == null) {
            api.components(new io.swagger.v3.oas.models.Components());
        }
        api.getComponents()
                .addSecuritySchemes("bearerAuth", new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT"))
                .addSecuritySchemes("accessCookie", new SecurityScheme().type(SecurityScheme.Type.APIKEY)
                        .in(SecurityScheme.In.COOKIE).name("ACCESS"))
                .addResponses("Unauthorized", text("アクセストークンがない · 期限切れ · 無効 — ゲートウェイが返す。リフレッシュして再試行する"))
                .addResponses("TooManyRequests", new ApiResponse().description("流入制限(利用者または IP ごと)を超えた — 本文なし"))
                .addResponses("Unavailable", text("サービスが応答しない(サーキットブレーカー開を含む) — 時間をおいて再試行する"))
                .addResponses("Timeout", text("サービスの応答がタイムアウトした"));

        filterOperations.forEach((path, operations) -> operations.forEach((method, op) -> {
            PathItem item = api.getPaths().computeIfAbsent(path, p -> new PathItem());
            assertThat(item.readOperationsMap()).as("%s %s 는 컨트롤러에도 있다", method, path).doesNotContainKey(method);
            item.operation(method, op);
        }));
        FILTER_TYPES.forEach(type -> ModelConverters.getInstance(true).readAll(type).forEach((name, schema) -> {
            if (api.getComponents().getSchemas() == null || !api.getComponents().getSchemas().containsKey(name)) {
                api.getComponents().addSchemas(name, schema);
            }
        }));
        api.getComponents().addSchemas("MessageResponse",
                new ObjectSchema().addProperty("message", new StringSchema().description("利用者に見せる文言(要求の言語)")));

        io.swagger.v3.oas.models.Paths out = new io.swagger.v3.oas.models.Paths();
        Set<String> operationIds = new HashSet<>();
        new TreeMap<>(api.getPaths()).forEach((path, item) -> {
            String outside = "/" + service + path;
            // 순서를 고정한다 — operationId 의 번호가 실행마다 달라지지 않게
            // [JA] 順序を固定する — operationId の番号が実行のたびに変わらないように
            Map<PathItem.HttpMethod, Operation> operations = new TreeMap<>(item.readOperationsMap());
            PathItem kept = new PathItem();
            operations.forEach((method, op) -> {
                var route = routes.match(method.name(), outside);
                boolean isStaff = isStaff(method.name() + " " + path, unusedStaff);
                if (route.isEmpty() || isStaff || isInternal(path, internal) || isAdmin(path)) {
                    return;
                }
                HandlerMethod handler = handlers.get(op);
                op.setOperationId(uniqueId(handler == null ? op.getOperationId() : handler.getMethod().getName(), operationIds));
                errorBodies(op);
                gatewayResponses(op, route.get());
                op.setSecurity(security(route.get().jwt(), readsIdentity(op, handler)));
                if (op.getParameters() != null) {
                    op.getParameters().removeIf(p -> "header".equals(p.getIn()) && GATEWAY_HEADERS.contains(p.getName().toLowerCase()));
                    if (op.getParameters().isEmpty()) {
                        op.setParameters(null);
                    }
                }
                kept.operation(method, op);
            });
            if (!kept.readOperations().isEmpty()) {
                out.addPathItem(outside, kept);
            }
        });
        assertThat(out).as("%s — 게이트웨이로 닿는 엔드포인트", service).isNotEmpty();
        api.setPaths(out);
    }

    private static ApiResponse text(String description) {
        return new ApiResponse().description(description)
                .content(new Content().addMediaType("text/plain", new MediaType().schema(new StringSchema())));
    }

    /** 본문을 적지 않은 오류 — 반환 타입이 {@code ResponseEntity<?>} 라 빈 object 로 나온다. 우리 오류 본문은 {@code message} 다.
     *  [JA] 本文を書いていないエラー — 戻り値が ResponseEntity<?> なので空の object になる。エラー本文は message。 */
    private static void errorBodies(Operation op) {
        op.getResponses().forEach((code, r) -> {
            if (code.compareTo("400") < 0 || r.getContent() == null) {
                return;
            }
            r.getContent().values().forEach(media -> {
                if (isBareObject(media.getSchema())) {
                    media.setSchema(new Schema<>().$ref("#/components/schemas/MessageResponse"));
                }
            });
        });
    }

    private static boolean isBareObject(Schema<?> s) {
        boolean object = s != null && ("object".equals(s.getType()) || s.getTypes() != null && s.getTypes().contains("object"));
        return object && s.getProperties() == null && s.getExample() == null && s.getAdditionalProperties() == null;
    }

    /** 게이트웨이가 돌려주는 오류 — 라우트의 필터에서 계산한다. 엔드포인트가 스스로 적은 것이 있으면 그것을 둔다.
     *  [JA] ゲートウェイが返すエラー — ルートのフィルターから計算する。エンドポイントが自分で書いたものがあればそれを残す。 */
    private static void gatewayResponses(Operation op, GatewayRoutes.Route route) {
        if (route.jwt()) {
            op.getResponses().putIfAbsent("401", new ApiResponse().$ref("Unauthorized"));
        }
        op.getResponses().putIfAbsent("429", new ApiResponse().$ref("TooManyRequests"));
        if (route.breaker()) {
            op.getResponses().putIfAbsent("503", new ApiResponse().$ref("Unavailable"));
            op.getResponses().putIfAbsent("504", new ApiResponse().$ref("Timeout"));
        }
    }

    private boolean isStaff(String operation, Set<String> unused) {
        boolean hit = openWrites != null && !operation.startsWith("GET ") && !operation.startsWith("HEAD ")
                && !openWrites.contains(operation);
        for (String s : staff) {
            // "/api/…/**" 는 메서드와 무관하게 그 아래 전부
            // [JA] "/api/…/**" はメソッドに関係なくその下すべて
            boolean match = s.endsWith("/**")
                    ? operation.substring(operation.indexOf(' ') + 1).startsWith(s.substring(0, s.length() - 2))
                    : operation.equals(s);
            if (match) {
                unused.remove(s);
                hit = true;
            }
        }
        return hit;
    }

    static boolean isInternal(String path, List<String> prefixes) {
        return path.contains("/internal/") || prefixes.stream().anyMatch(path::startsWith);
    }

    static boolean isAdmin(String path) {
        return Pattern.compile("/admin(/|$)").matcher(path).find();
    }

    /** JWT 라우트면 필수, 공개 라우트인데 신원을 읽으면(user-service 가 스스로 본다) 선택, 아니면 없음.
     *  [JA] JWT ルートなら必須、公開ルートなのに身元を読むなら(user-service が自分で見る)任意、それ以外はなし。 */
    private static List<SecurityRequirement> security(boolean jwtRoute, boolean readsIdentity) {
        if (!jwtRoute && !readsIdentity) {
            return List.of();
        }
        List<SecurityRequirement> list = new ArrayList<>();
        if (!jwtRoute) {
            list.add(new SecurityRequirement());
        }
        list.add(new SecurityRequirement().addList("bearerAuth"));
        list.add(new SecurityRequirement().addList("accessCookie"));
        return list;
    }

    private static boolean readsIdentity(Operation op, HandlerMethod handler) {
        boolean header = op.getParameters() != null && op.getParameters().stream()
                .anyMatch(p -> "header".equals(p.getIn()) && GATEWAY_HEADERS.contains(p.getName().toLowerCase()));
        return header || handler != null && java.util.Arrays.stream(handler.getMethodParameters())
                .flatMap(p -> java.util.Arrays.stream(p.getParameterAnnotations()))
                .anyMatch(a -> a.annotationType().getSimpleName().equals("AuthenticationPrincipal"));
    }

    private static String uniqueId(String name, Set<String> used) {
        String id = name;
        for (int i = 2; !used.add(id); i++) {
            id = name + i;
        }
        return id;
    }

    /** 쓰이지 않는 스키마(뺀 엔드포인트의 DTO)를 지우고 키를 정렬한다 — 관리자 DTO 의 모양도 남기지 않는다.
     *  [JA] 使われないスキーマ(除いたエンドポイントの DTO)を消し、キーを並べる — 管理者 DTO の形も残さない。 */
    private static String pretty(String json) throws IOException {
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        JsonNode root = mapper.readTree(json);
        JsonNode schemas = root.path("components").path("schemas");
        Set<String> used = new HashSet<>();
        references(root.path("paths"), schemas, used);
        for (Iterator<String> it = schemas.fieldNames(); it.hasNext();) {
            if (!used.contains(it.next())) {
                it.remove();
            }
        }
        return mapper.writeValueAsString(mapper.treeToValue(root, Object.class)) + "\n";
    }

    private static final Pattern REF = Pattern.compile("#/components/schemas/([^\"]+)");

    private static void references(JsonNode node, JsonNode schemas, Set<String> used) {
        Matcher m = REF.matcher(node.toString());
        while (m.find()) {
            String name = m.group(1);
            if (used.add(name)) {
                references(schemas.path(name), schemas, used);
            }
        }
    }

    // ── 읽을 것 ─────────────────────────────────────────────────────────────
    // [JA] 読むもの

    private List<Class<?>> controllers() throws Exception {
        var resolver = new PathMatchingResourcePatternResolver();
        var readers = new CachingMetadataReaderFactory(resolver);
        Map<String, Class<?>> found = new TreeMap<>();
        for (String pkg : basePackages) {
            for (Resource r : resolver.getResources("classpath*:" + pkg.replace('.', '/') + "/**/*.class")) {
                if (r.getURL().toString().contains("/java/test/")) {
                    continue;   // 시험용 컨트롤러   ／ [JA] テスト用コントローラー
                }
                var meta = readers.getMetadataReader(r);
                if (meta.getAnnotationMetadata().isAnnotated(Controller.class.getName()) && !meta.getClassMetadata().isAbstract()) {
                    Class<?> c = Class.forName(meta.getClassMetadata().getClassName());
                    if (AnnotatedElementUtils.hasAnnotation(c, Controller.class)) {
                        found.put(c.getName(), c);
                    }
                }
            }
        }
        return List.copyOf(found.values());
    }

    /** 내부 호출 규칙(k8s/10 의 INTERNAL_AUTH_PATH_RULES)의 경로 앞부분.
     *  [JA] 内部呼び出しの規則(k8s/10 の INTERNAL_AUTH_PATH_RULES)のパスの先頭部分。 */
    static List<String> internalPrefixes() throws IOException {
        Matcher m = Pattern.compile("INTERNAL_AUTH_PATH_RULES:\\s*\"([^\"]+)\"")
                .matcher(Files.readString(repoRoot().resolve("k8s/10-configmap.yaml")));
        assertThat(m.find()).as("k8s/10-configmap.yaml 의 INTERNAL_AUTH_PATH_RULES").isTrue();
        List<String> out = new ArrayList<>();
        for (String rule : m.group(1).split(";")) {
            String prefix = rule.substring(0, rule.indexOf('=')).trim();
            if (prefix.startsWith("/api/")) {
                out.add(prefix);
            }
        }
        return out;
    }

    static Path repoRoot() {
        Path p = Paths.get("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("settings.gradle"))) {
            p = p.getParent();
        }
        if (p == null) {
            throw new IllegalStateException("저장소 뿌리를 못 찾았다");
        }
        return p;
    }

    /**
     * 타입 → 스키마를 우리 직렬화와 맞춘다. {@code ToStringSerializer} 가 붙은 id(TSID)는 문자열로 나가므로 명세도 문자열이어야 한다 —
     * 숫자로 적으면 명세로 만든 JS 클라이언트가 끝자리를 잃는다(2^53). 이름이 겹치는 DTO 도 여기서 모은다.
     * [JA] 型 → スキーマを私たちのシリアライズに合わせる。ToStringSerializer の付いた id(TSID)は文字列で出るので仕様も文字列 — 数値だと JS が末尾の桁を失う(2^53)。
     */
    static final class Types implements ModelConverter {

        private final Map<String, Set<String>> bySimpleName = new HashMap<>();

        @Override
        @SuppressWarnings("rawtypes")
        public Schema resolve(AnnotatedType type, ModelConverterContext context, Iterator<ModelConverter> chain) {
            if (type.getCtxAnnotations() != null) {
                for (var a : type.getCtxAnnotations()) {
                    if (a instanceof JsonSerialize s && s.using() == ToStringSerializer.class) {
                        return new StringSchema();
                    }
                    // Jackson 2 · 3 이 함께 읽는 표기(docs/104 §2-3) — @JsonFormat(shape = STRING) 도 문자열로 나간다
                    // [JA] Jackson 2 · 3 が共に読む書き方 — @JsonFormat(shape = STRING) も文字列で出る
                    if (a instanceof com.fasterxml.jackson.annotation.JsonFormat f
                            && f.shape() == com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) {
                        return new StringSchema();
                    }
                }
            }
            Type raw = type.getType();
            Class<?> c = raw instanceof JavaType j ? j.getRawClass() : raw instanceof Class<?> k ? k : null;
            if (c != null && c.getName().startsWith("com.project.") && !c.isEnum()) {
                bySimpleName.computeIfAbsent(c.getSimpleName(), n -> new TreeSet<>()).add(c.getName());
            }
            return chain.hasNext() ? chain.next().resolve(type, context, chain) : null;
        }

        Map<String, Set<String>> clashes() {
            Map<String, Set<String>> out = new LinkedHashMap<>();
            new TreeMap<>(bySimpleName).forEach((name, classes) -> {
                if (classes.size() > 1) {
                    out.put(name, classes);
                }
            });
            return out;
        }
    }
}
