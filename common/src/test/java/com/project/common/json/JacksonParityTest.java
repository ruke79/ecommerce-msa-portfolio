package com.project.common.json;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import com.project.common.config.RepoCopies;

/**
 * Jackson 2 → 3 전환의 대조(docs/104 §2-3) — 이 모듈의 모든 형이 옮겨 갈 Jackson 3 설정에서 지금(Jackson 2)과 같은 JSON 을 내고 읽는다.
 * 새 DTO 가 달라지면 여기서 먼저 드러난다(긴 id 가 숫자로 · 이름이 사라짐 · 읽지 못함).
 * [JA] Jackson 2 → 3 移行の対照 — このモジュールの全型が移行先の Jackson 3 設定で今(Jackson 2)と同じ JSON を出し、読む。
 */
class JacksonParityTest {

    @Test
    void everyTypeSerializesTheSameUnderJackson3() {
        JacksonParity.assertSameAsJackson2("com.project.common", Map.ofEntries(
            Map.entry("READ_3 com.project.common.dto.notification.AlarmResponse",
                    "응답 전용 — 읽지 않는다(생성자는 LocalDateTime, 필드는 Integer[])")
        ));
    }

    /**
     * Jackson 3 은 Jackson 2 databind 의 어노테이션({@code @JsonSerialize} · {@code @JsonDeserialize} …)을 읽지 않는다 — 컴파일은 되고
     * 응답만 달라진다. 모양은 두 판이 함께 읽는 어노테이션 묶음({@code com.fasterxml.jackson.annotation})으로 적는다.
     * [JA] Jackson 3 は Jackson 2 databind のアノテーションを読まない — コンパイルは通り応答だけが変わる。
     */
    @Test
    void mainSourcesDoNotUseJackson2DatabindAnnotations() throws IOException {
        Path root = repoRoot();
        List<String> offenders;
        try (Stream<Path> walk = Files.walk(root)) {
            offenders = walk.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/main/"))
                    .filter(p -> !RepoCopies.isCopy(root, p))
                    .filter(p -> {
                        try {
                            return Files.readString(p).contains("com.fasterxml.jackson.databind.annotation");
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    })
                    .map(p -> root.relativize(p).toString())
                    .sorted()
                    .toList();
        }
        assertThat(offenders).as("Jackson 2 databind 어노테이션 — Jackson 3 은 읽지 않는다(@JsonFormat 등으로)").isEmpty();
    }

    /**
     * 전환 2단계 — HTTP · STOMP 의 JSON 변환기는 Jackson 3 하나다. 운영 코드 · 설정이 Jackson 2 변환기를 다시 걸면 두 변환기가 함께 있어
     * 어느 쪽이 응답을 쓰는지가 순서에 달리고, 'Jackson 2 를 고른다' 는 스위치는 전체를 조용히 되돌린다.
     * [JA] 移行の第 2 段階 — HTTP · STOMP の JSON 変換器は Jackson 3 一つ。本番コード · 設定が Jackson 2 の変換器を再び掛けるのを禁じる。
     */
    @Test
    void mainSourcesDoNotBringBackJackson2Converters() throws IOException {
        // 결제 대행사 · 환율 클라이언트 — 응답을 Jackson 2 JsonNode 로 읽는다(서비스 코드 전환 때 함께 지운다, docs/104 §2-3)
        // [JA] 決済代行 · 為替クライアント — 応答を Jackson 2 の JsonNode で読む(サービスコードの移行時に一緒に消す)
        List<String> allowed = List.of("common/src/main/java/com/project/common/config/Jackson2Http.java");
        List<String> markers = List.of("MappingJackson2HttpMessageConverter", "MappingJackson2MessageConverter",
                "preferred-json-mapper", "Jackson2JsonEncoder", "Jackson2JsonDecoder");
        Path root = repoRoot();
        List<String> offenders;
        try (Stream<Path> walk = Files.walk(root)) {
            offenders = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/main/"))
                    .filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".yml") || p.toString().endsWith(".properties"))
                    .filter(p -> !RepoCopies.isCopy(root, p))
                    .filter(p -> {
                        try {
                            String text = Files.readString(p);
                            return markers.stream().anyMatch(text::contains);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    })
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .filter(p -> !allowed.contains(p))
                    .sorted()
                    .toList();
        }
        assertThat(offenders).as("Jackson 2 변환기 · 스위치가 운영 코드에 돌아왔다 — Jackson 3(JacksonJson…Converter · Jackson3Defaults)로").isEmpty();
    }

    /**
     * 요청 · 응답 본문을 Jackson 2 의 트리 형(JsonNode …)으로 받는 엔드포인트 금지 — Jackson 3 변환기는 그 형을 모른다(추상 형이라 요청마다 실패).
     * 컴파일은 되고 메서드를 직접 부르는 단위 시험도 통과하므로 소스로 막는다.
     * [JA] リクエスト · レスポンス本文を Jackson 2 のツリー型で受けるエンドポイントを禁じる — Jackson 3 の変換器はその型を知らない。コンパイルは通るのでソースで止める。
     */
    @Test
    void endpointsDoNotBindJackson2TreeTypes() throws IOException {
        java.util.regex.Pattern bound = java.util.regex.Pattern.compile(
                "(@RequestBody|@Payload)[^,)]*\\b(JsonNode|ObjectNode|ArrayNode)\\b|(ResponseEntity|List|Mono)<(JsonNode|ObjectNode|ArrayNode)>");
        Path root = repoRoot();
        List<String> offenders;
        try (Stream<Path> walk = Files.walk(root)) {
            offenders = walk.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/main/"))
                    .filter(p -> !RepoCopies.isCopy(root, p))
                    .filter(p -> {
                        try {
                            String text = Files.readString(p);
                            return text.contains("import com.fasterxml.jackson.databind.") && bound.matcher(text).find();
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    })
                    .map(p -> root.relativize(p).toString())
                    .sorted()
                    .toList();
        }
        assertThat(offenders).as("본문을 Jackson 2 트리 형으로 받는다 — tools.jackson.databind.JsonNode 로").isEmpty();
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.exists(dir.resolve("settings.gradle"))) {
            dir = dir.getParent();
        }
        return dir;
    }
}
