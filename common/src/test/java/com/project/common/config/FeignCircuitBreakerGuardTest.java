package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 모든 Feign 클라이언트는 서킷 브레이커를 지나거나, 지나지 않는 까닭이 여기 적혀 있다(docs/101 §7).
 *
 * <p>새 {@code @FeignClient} 를 그냥 더하면 상대가 아플 때 요청 스레드가 읽기 상한만큼 묶인다 — 감싸는 것을 잊지 않게.
 * 감쌌다 = 애너테이션이 {@code primary = false} + {@code qualifiers = "raw…"} 이고, 같은 모듈에
 * {@code UpstreamCircuitBreakers.wrap(<이름>.class, …)} 를 돌려주는 {@code @Primary} 빈이 있다.
 * [JA] すべての Feign クライアントはサーキットブレーカーを通るか、通らない理由がここに書いてある。
 */
@DisplayName("Feign 가드레일 · 클라이언트는 서킷 브레이커를 지난다(예외는 까닭과 함께)")
class FeignCircuitBreakerGuardTest {

    /** 감싸지 않는 클라이언트 — 모듈/이름 → 까닭. 요청 경로가 아닌 것만. [JA] 包まないクライアント — 理由付き。リクエスト経路でないものだけ。 */
    static final Map<String, String> NOT_WRAPPED = Map.of(
            "delivery-service/OrderServiceClient",
            "Kafka 리스너 · 채우기 작업에서만 부른다 — 실패는 리스너의 일시 실패 재시도(약 3분)가 맡고, 열린 브레이커의 빠른 실패는 DLT 를 앞당길 뿐",
            "cart-service/UserServiceClient",
            "데모 계정 초기화(스케줄)에서만 부른다 — 요청 스레드가 아니다",
            "autocomplete-service/CatalogTermsClient",
            "사전 다시 만들기(주기 작업 · 스레드 하나)에서만 부른다 — 실패하면 앞 사전을 그대로 쓴다");

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static final Pattern ANNOTATION = Pattern.compile("@FeignClient\\s*\\(([^)]*)\\)\\s*public\\s+interface\\s+(\\w+)");

    /** 클라이언트 하나의 위반 — 없으면 빈 목록. {@code moduleSources} 는 그 모듈 main 소스 전체(주석 뺀 것). */
    // [JA] クライアント一つの違反 — 無ければ空のリスト。moduleSources はそのモジュールの main ソース全体(コメントを除いたもの)。
    static List<String> violations(String key, String annotationArgs, String name, String moduleSources) {
        List<String> out = new ArrayList<>();
        boolean raw = annotationArgs.matches("(?s).*primary\\s*=\\s*false.*")
                && annotationArgs.matches("(?s).*qualifiers\\s*=\\s*\"raw" + name + "\".*");
        boolean wrapped = Pattern.compile("@Primary[^;{]*?\\b" + name + "\\s+\\w+\\s*\\([^{]*\\{[^}]*UpstreamCircuitBreakers\\s*\\.\\s*wrap\\s*\\(\\s*"
                + name + "\\.class", Pattern.DOTALL).matcher(moduleSources).find();
        if (NOT_WRAPPED.containsKey(key)) {
            if (raw || wrapped) {
                out.add(key + ": 감쌌는데 허용 목록에 남아 있다 — 목록에서 지운다");
            }
            return out;
        }
        if (!raw) {
            out.add(key + ": @FeignClient 에 primary = false · qualifiers = \"raw" + name + "\" 가 없다(원본이 주입 기본값이 된다)");
        }
        if (!wrapped) {
            out.add(key + ": UpstreamCircuitBreakers.wrap(" + name + ".class, …) 를 돌려주는 @Primary 빈이 없다");
        }
        return out;
    }

    private static String stripComments(String src) {
        return src.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
    }

    @Test
    @DisplayName("🔴 모든 @FeignClient 는 브레이커로 감쌌거나 허용 목록에 까닭이 있다 — 허용 목록에 죽은 이름이 없다")
    void everyFeignClientGoesThroughABreakerOrIsListed() throws IOException {
        List<String> offenders = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        Map<String, StringBuilder> sources = new java.util.HashMap<>();
        List<Path> files;
        try (Stream<Path> paths = Files.walk(repoRoot(), 14)) {
            files = paths.filter(p -> p.toString().endsWith(".java") && p.toString().contains("/src/main/java/")
                    && !RepoCopies.isCopy(repoRoot(), p)).toList();
        }
        for (Path file : files) {
            sources.computeIfAbsent(repoRoot().relativize(file).getName(0).toString(), k -> new StringBuilder())
                    .append(stripComments(Files.readString(file, StandardCharsets.UTF_8))).append('\n');
        }
        for (Map.Entry<String, StringBuilder> module : sources.entrySet()) {
            Matcher m = ANNOTATION.matcher(module.getValue());
            while (m.find()) {
                String key = module.getKey() + "/" + m.group(2);
                seen.add(key);
                offenders.addAll(violations(key, m.group(1), m.group(2), module.getValue().toString()));
            }
        }
        assertThat(seen).as("Feign 클라이언트를 찾지 못했다 — 가드가 아무것도 보지 않는다").hasSizeGreaterThanOrEqualTo(14);
        assertThat(seen).as("허용 목록의 이름이 실제 클라이언트다").containsAll(NOT_WRAPPED.keySet());
        assertThat(offenders).as("서킷 브레이커를 지나지 않는 Feign 클라이언트 — 감싸거나(모듈의 UpstreamCircuitBreakerConfig) 허용 목록에 까닭을 적는다").isEmpty();
    }

    @Test
    @DisplayName("가드 자체 — 감싸지 않은 것 · 원본이 기본값인 것 · 다른 이름을 감싼 것 · 목록에 남은 것을 잡는다")
    void guardCatchesEachShape() {
        String ok = "@Bean @Primary FooClient fooWithBreaker(@Qualifier(\"rawFooClient\") FooClient feign, MeterRegistry m) {"
                + " return UpstreamCircuitBreakers.wrap(FooClient.class, feign, cb); }";
        String args = "name = \"x\", url = \"u\", primary = false, qualifiers = \"rawFooClient\"";
        assertThat(violations("m/FooClient", args, "FooClient", ok)).isEmpty();
        assertThat(violations("m/FooClient", "name = \"x\"", "FooClient", ok)).hasSize(1).first().asString().contains("primary = false");
        assertThat(violations("m/FooClient", args, "FooClient", "")).hasSize(1).first().asString().contains("@Primary 빈이 없다");
        assertThat(violations("m/FooClient", args, "FooClient", ok.replace("wrap(FooClient.class", "wrap(BarClient.class")))
                .as("다른 클라이언트를 감싼 빈").hasSize(1);
        assertThat(violations("m/FooClient", args, "FooClient", ok.replace("@Primary ", ""))).as("@Primary 가 아니면 원본과 겨룬다").hasSize(1);
        assertThat(violations("m/FooClient", args.replace("rawFooClient", "rawOther"), "FooClient", ok)).hasSize(1);
        assertThat(violations("m/FooClient", "name = \"x\"", "FooClient", "")).hasSize(2);
        String listed = NOT_WRAPPED.keySet().iterator().next();
        String n = listed.substring(listed.indexOf('/') + 1);
        assertThat(violations(listed, "name = \"x\"", n, "")).isEmpty();
        assertThat(violations(listed, "primary = false, qualifiers = \"raw" + n + "\"", n, "")).hasSize(1).first().asString().contains("목록에서 지운다");
    }
}
