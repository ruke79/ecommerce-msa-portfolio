package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;

/**
 * 🔒 B-128: 관리자가 상태를 바꾸는 핸들러에는 모두 {@code @AdminAudited} 가 있다(보안 감사 D1, docs/140).
 *
 * <p>관리자 핸들러로 보는 것 — POST · PUT · PATCH · DELETE 이면서 다음 중 하나: 경로에 {@code /admin} 이 있다 · 본문이
 * {@code InternalCallGuard.isAdmin} 을 부른다 · 클래스에 {@code ROLE_ADMIN} 의 {@code @PreAuthorize} 가 있다 · catalog 의 쓰기
 * (인가 인터셉터가 쓰기를 모두 관리자 전용으로 막는다).
 *
 * <p>[JA] B-128: 管理者が状態を変えるハンドラーにはすべて @AdminAudited がある。
 */
@DisplayName("B-128: 관리자 쓰기는 감사 표에 남는다")
class AdminAuditGuardTest {

    private static final Set<String> WRITES = Set.of("PostMapping", "PutMapping", "PatchMapping", "DeleteMapping");

    /** 관리자가 부르는 것이 아닌 catalog 쓰기 — 클래스#메서드와 까닭. [JA] 管理者が呼ぶのではない catalog の書き込み */
    private static final Map<String, String> NOT_ADMIN = Map.of(
            "ProductController#updateRating", "내부 전용 — user-service 가 리뷰 평균을 보낸다",
            "ProductController#updateRatings", "내부 전용 — 별점 묶음",
            "InternalStockController#reserve", "내부 전용 — order 의 재고 예약",
            "InternalStockController#release", "내부 전용 — order 의 재고 되돌리기",
            "SearchLogController#record", "손님의 검색 비컨");

    private static final List<Handler> HANDLERS = new ArrayList<>();

    record Handler(String module, String where, String name, MethodDeclaration method, boolean admin, AnnotationExpr audited) {
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @BeforeAll
    static void parse() throws IOException {
        JavaParser parser = new JavaParser(new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17));
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(m -> Files.isDirectory(m.resolve("src/main/java"))).sorted().toList()) {
                List<Path> files;
                try (Stream<Path> walk = Files.walk(module.resolve("src/main/java"))) {
                    files = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
                }
                for (Path f : files) {
                    String src = Files.readString(f);
                    if (!src.contains("@RestController") && !src.contains("@Controller") && !src.contains("@AdminAudited(")) {
                        continue;
                    }
                    ParseResult<CompilationUnit> r = parser.parse(src);
                    String rel = repoRoot().relativize(f).toString();
                    assertThat(r.isSuccessful()).as("파싱 실패 — " + rel + " " + r.getProblems()).isTrue();
                    collect(module.getFileName().toString(), rel, r.getResult().orElseThrow());
                }
            }
        }
    }

    private static void collect(String module, String rel, CompilationUnit cu) {
        for (MethodDeclaration m : cu.findAll(MethodDeclaration.class)) {
            AnnotationExpr mapping = m.getAnnotations().stream().filter(a -> WRITES.contains(a.getName().getIdentifier()))
                    .findFirst().orElse(null);
            AnnotationExpr audited = find(m, "AdminAudited");
            if (mapping == null && audited == null) {
                continue;
            }
            ClassOrInterfaceDeclaration type = m.findAncestor(ClassOrInterfaceDeclaration.class).orElseThrow();
            String path = path(find(type, "RequestMapping")) + path(mapping);
            String name = type.getNameAsString() + "#" + m.getNameAsString();
            AnnotationExpr pre = find(type, "PreAuthorize");
            boolean admin = path.contains("/admin")
                    || m.findAll(MethodCallExpr.class).stream().anyMatch(c -> c.getNameAsString().equals("isAdmin"))
                    || pre != null && pre.toString().contains("ROLE_ADMIN")
                    || module.equals("catalog-service") && !NOT_ADMIN.containsKey(name);
            HANDLERS.add(new Handler(module, rel + " " + m.getNameAsString() + " " + path, name, m, admin, audited));
        }
    }

    private static AnnotationExpr find(NodeWithAnnotations<?> node, String name) {
        return node.getAnnotations().stream().filter(a -> a.getName().getIdentifier().equals(name)).findFirst().orElse(null);
    }

    /** 매핑의 첫 문자열 — 없으면 빈 값. */
    // [JA] マッピングの最初の文字列 — なければ空。
    private static String path(AnnotationExpr mapping) {
        if (mapping == null) {
            return "";
        }
        String p = mapping.findFirst(StringLiteralExpr.class).map(StringLiteralExpr::asString).orElse("");
        p = p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
        return p.isEmpty() || p.startsWith("/") ? p : "/" + p;
    }

    @Test
    @DisplayName("🔴 관리자 쓰기 핸들러마다 @AdminAudited 가 있다")
    void everyAdminWriteIsAudited() {
        List<Handler> admin = HANDLERS.stream().filter(Handler::admin).toList();
        assertThat(admin).as("관리자 쓰기를 찾지 못했다 — 판정이 바뀌었나").hasSizeGreaterThanOrEqualTo(40);
        assertThat(new TreeSet<>(admin.stream().map(Handler::module).toList()))
                .containsExactly("catalog-service", "coupon-service", "delivery-service", "notification-service", "order-service", "user-service");
        assertThat(admin.stream().filter(h -> h.audited() == null).map(Handler::where).toList())
                .as("누가 했는지 남지 않는 관리자 작업 — @AdminAudited 를 붙인다(관리자가 아니면 NOT_ADMIN 에 까닭과 함께)").isEmpty();
    }

    @Test
    @DisplayName("예외 목록의 핸들러는 실제로 있다")
    void exemptionsAreReal() {
        assertThat(HANDLERS.stream().filter(h -> h.module().equals("catalog-service")).map(Handler::name).toList())
                .containsAll(NOT_ADMIN.keySet());
    }

    @Test
    @DisplayName("🔴 감사 메서드는 public 이고, 표현식의 변수는 그 메서드의 인자다 — 오타면 대상이 '?' 로 남는다")
    void expressionsPointAtRealArguments() {
        Pattern action = Pattern.compile("action = \"([A-Z][A-Z_]*)\"");
        Pattern variable = Pattern.compile("#(\\w+)");
        List<String> bad = new ArrayList<>();
        for (Handler h : HANDLERS) {
            if (h.audited() == null) {
                continue;
            }
            String a = h.audited().toString();
            if (!action.matcher(a).find() || !h.method().isPublic()) {
                bad.add(h.where() + " — " + a);
            }
            Set<String> params = h.method().getParameters().stream().map(p -> p.getNameAsString()).collect(Collectors.toCollection(HashSet::new));
            for (Matcher m = variable.matcher(a); m.find();) {
                if (!params.contains(m.group(1))) {
                    bad.add(h.where() + " — #" + m.group(1));
                }
            }
        }
        assertThat(bad).isEmpty();
    }

    @Test
    @DisplayName("🔴 비밀번호 · 이메일 · 자유 입력 사유 · 입금자 이름을 감사 표에 적지 않는다")
    void noSecretsOrPersonalData() {
        Pattern forbidden = Pattern.compile("(?i)password\\(|\\.password|email|phone|reason|depositor|address|token");
        assertThat(HANDLERS.stream().filter(h -> h.audited() != null)
                .filter(h -> forbidden.matcher(h.audited().toString()).find()).map(Handler::where).toList()).isEmpty();
    }

    @Test
    @DisplayName("🔴 @AdminAudited 를 쓰는 서비스마다 설정(admin-audit.table)과 그 표를 만드는 마이그레이션이 있다")
    void everyModuleHasTheTable() throws IOException {
        Set<String> modules = HANDLERS.stream().filter(h -> h.audited() != null).map(Handler::module).collect(Collectors.toCollection(TreeSet::new));
        Map<String, String> missing = new TreeMap<>();
        for (String module : modules) {
            Path res = repoRoot().resolve(module).resolve("src/main/resources");
            Matcher m = Pattern.compile("(?m)^admin-audit:\\n  table: ([a-z_]+\\.admin_audit)$").matcher(Files.readString(res.resolve("application-local.yml")));
            if (!m.find()) {
                missing.put(module, "application-local.yml 의 admin-audit.table");
                continue;
            }
            StringBuilder sql = new StringBuilder();
            try (Stream<Path> files = Files.list(res.resolve("db/migration"))) {
                for (Path f : files.filter(p -> p.toString().endsWith(".sql")).toList()) {
                    sql.append(Files.readString(f));
                }
            }
            if (!sql.toString().contains("CREATE TABLE " + m.group(1)) || !sql.toString().contains("BEFORE UPDATE OR DELETE OR TRUNCATE ON " + m.group(1))) {
                missing.put(module, "추가만 되는 " + m.group(1) + " 마이그레이션");
            }
        }
        assertThat(missing).isEmpty();
    }
}
