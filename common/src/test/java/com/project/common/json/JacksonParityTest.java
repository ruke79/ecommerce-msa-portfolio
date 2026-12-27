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

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.exists(dir.resolve("settings.gradle"))) {
            dir = dir.getParent();
        }
        return dir;
    }
}
