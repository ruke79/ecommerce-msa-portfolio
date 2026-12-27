package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 🔒 메시지에는 사용자 토큰이 없고, 받는 쪽도 토큰을 찾지 않는다(보안 감사 B2 · docs/54 §1.7).
 *
 * <p>예전 결제 요청은 Authorization 을 헤더와 페이로드에 실었고 pay 는 그 <b>존재만</b> 봤다 — 인증이 아니면서 액세스 토큰을 아웃박스 행과
 * 토픽에 평문으로 남겼고, 토큰이 없는 정상 경로(환불 · 입금 확인)를 DLT 로 보냈다. 지운 결정을 지키는 시험이 없어 되살려도 초록이었다.
 *
 * <p>[JA] メッセージに利用者のトークンは無く、受け側もトークンを探さない。以前は存在だけを確かめるために、アクセストークンを
 * アウトボックス行とトピックに平文で残していた。消した決定を守るテストが無く、復活させても緑のままだった。
 */
@DisplayName("메시지 · 아웃박스에 사용자 토큰 없음")
class MessageTokenGuardTest {

    private static final Pattern TOKEN_NAME = Pattern.compile("(?i)token|authorization|bearer|jwt");
    private static final Pattern FIELD = Pattern.compile("(?m)^\\s*(?:private|protected|public)\\s+[\\w<>,.? ]+?\\s+(\\w+)\\s*[;=]");
    private static final Pattern AVRO_FIELD = Pattern.compile("\"name\"\\s*:\\s*\"(\\w+)\"");

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static List<Path> mainFiles(String pattern) throws IOException {
        try (Stream<Path> walk = Files.walk(repoRoot())) {
            return walk.filter(p -> !RepoCopies.isCopy(repoRoot(), p))
                    .filter(p -> p.toString().replace('\\', '/').matches(pattern)).sorted().toList();
        }
    }

    /** 주석을 뗀 코드. [JA] コメントを除いたコード */
    private static String code(Path f) throws IOException {
        return Files.readString(f).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)(^|\\s)//.*$", "");
    }

    private static List<String> tokenNames(Pattern names, String text) {
        List<String> out = new ArrayList<>();
        Matcher m = names.matcher(text);
        while (m.find()) {
            if (TOKEN_NAME.matcher(m.group(1)).find()) {
                out.add(m.group(1));
            }
        }
        return out;
    }

    @Test
    @DisplayName("🔴 지금 쓰는 Avro 스키마 · 메시지 DTO · 아웃박스 행에 토큰 필드가 없다")
    void noTokenField() throws IOException {
        // 옛 스키마(avro-history)는 예전 레코드를 읽기 위해 남긴다. [JA] 旧スキーマは昔のレコードを読むために残す
        List<Path> schemas = mainFiles(".*/src/main/avro/.*\\.avsc");
        List<Path> carriers = mainFiles(".*/src/main/java/.*(/message/dto/.*|Outbox(Event)?)\\.java");
        assertThat(schemas).as("스키마를 읽었다").hasSizeGreaterThan(8);
        assertThat(carriers).as("메시지 DTO · 아웃박스 행을 읽었다").hasSizeGreaterThan(10);

        List<String> found = new ArrayList<>();
        for (Path f : schemas) {
            tokenNames(AVRO_FIELD, Files.readString(f)).forEach(n -> found.add(repoRoot().relativize(f) + ": " + n));
        }
        for (Path f : carriers) {
            tokenNames(FIELD, code(f)).forEach(n -> found.add(repoRoot().relativize(f) + ": " + n));
        }
        assertThat(found).as("메시지가 토큰을 싣는다 — 받는 쪽에 필요한 것은 사용자 id 다").isEmpty();
    }

    @Test
    @DisplayName("🔴 Kafka 로 보내거나 받는 코드에 Authorization 이 없다 — 싣지도, 있는지 보지도 않는다 (주석은 제외)")
    void kafkaCodeNeverTouchesAuthorization() throws IOException {
        List<String> found = new ArrayList<>();
        int files = 0;
        for (Path f : mainFiles(".*/src/main/java/.*\\.java")) {
            String src = code(f);
            if (!src.contains("KafkaTemplate<") && !src.contains("@KafkaListener")) {
                continue;
            }
            files++;
            if (Pattern.compile("(?i)authorization|bearer").matcher(src).find()) {
                found.add(repoRoot().relativize(f).toString());
            }
        }
        assertThat(files).as("Kafka 코드를 읽었다").isGreaterThan(20);
        assertThat(found).as("토픽에 쓸 수 있는 주체는 브로커 ACL 이 정한다 — 토큰의 존재는 인증이 아니다").isEmpty();
    }
}
