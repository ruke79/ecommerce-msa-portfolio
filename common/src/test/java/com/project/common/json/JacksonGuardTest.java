package com.project.common.json;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import com.project.common.config.RepoCopies;

/**
 * 서비스 코드는 Jackson 3 만 쓴다(docs/104 §2-3) — Jackson 2 의 어노테이션 · 변환기 · 직렬화기 · 의존성이 돌아오지 않게 소스로 막는다.
 * 컴파일은 되고 JSON 모양만 달라지는 것들이다.
 * [JA] サービスコードは Jackson 3 だけを使う — Jackson 2 のアノテーション · 変換器 · シリアライザー · 依存が戻らないようソースで止める。
 */
class JacksonGuardTest {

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
        List<String> allowed = List.of();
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

    /**
     * 전환 4단계 — Kafka JSON 은 {@code MessageJson} · {@code MessageJsonSerializer} 로만(docs/104 §2-3-4). Spring 의 것을 매퍼 없이 만들면
     * Jackson 3 기본값이라 토픽 · DLT 에 남은 레코드(원시값 자리의 null)를 거절하고 날짜 · 순서를 다르게 쓴다. 인가 요청 저장소도 같다.
     * [JA] 移行の第 4 段階 — Kafka の JSON は {@code MessageJson} · {@code MessageJsonSerializer} だけで。Spring のものをマッパーなしで作ると
     * Jackson 3 の既定値になり、トピック · DLT に残るレコードを拒否する。
     */
    @Test
    void kafkaJsonGoesThroughMessageJson() throws IOException {
        Pattern jackson2 = Pattern.compile("(?<![A-Za-z])Json(Des|S)erializer(<|\\.class)|support\\.serializer\\.Json(Des|S)erializer|\\.security\\.jackson2\\.|\\.client\\.jackson2\\.");
        assertThat(mainSources(text -> jackson2.matcher(text).find()))
                .as("Jackson 2 판 Kafka 직렬화기 · Security 모듈 — MessageJson · SecurityJacksonModules 로").isEmpty();
        Pattern direct = Pattern.compile("new JacksonJson(Des|S)erializer<|JacksonJson(Des|S)erializer\\.class|extends JacksonJson(Des|S)erializer");
        assertThat(mainSources(text -> direct.matcher(text).find())).as("Spring 의 직렬화기를 직접 쓰는 곳 — 매퍼가 Jackson 3 기본값이 된다")
                .containsExactly("common/src/main/java/com/project/common/kafka/MessageJson.java",
                        "common/src/main/java/com/project/common/kafka/MessageJsonSerializer.java");
        assertThat(mainSources(text -> text.contains("MessageJsonSerializer.class"))).as("DLT · 프로듀서 설정(가드가 보는 것이 있는가)")
                .hasSizeGreaterThanOrEqualTo(9);
        assertThat(mainSources(text -> text.contains("SecurityJacksonModules.getModules") && !text.contains("builderWithJackson2Defaults")))
                .as("인가 요청 매퍼가 Jackson 3 기본값이다").isEmpty();
    }

    /** Jackson 2 를 쓰는 유일한 곳 — logstash 인코더 7.4 의 마스킹 인터페이스가 Jackson 2 의 형을 넘긴다. [JA] Jackson 2 を使う唯一の所 — logstash エンコーダー。 */
    private static final List<String> STILL_JACKSON2 = List.of(
            "common/src/main/java/com/project/common/logging/SensitiveValueMasker.java");

    /**
     * Jackson 2 를 직접 의존하지 않는다 — 라이브러리(Eureka · logstash · Avro …)가 끌고 오는 jar 만 남는다. 직접 의존이 돌아오면 그 라이브러리가
     * 떼어도 남고, 서비스 코드가 다시 쓰기 쉬워진다.
     * [JA] Jackson 2 に直接依存しない。ライブラリが連れてくる jar は残るが、{@code spring-boot-jackson2} が戻ると Jackson 2 の Bean と変換器が再びできる。
     */
    @Test
    void buildFilesDoNotDependOnJackson2() throws IOException {
        Pattern jackson2 = Pattern.compile("spring-boot-jackson2['\":]|com\\.fasterxml\\.jackson\\.(core|datatype|module|dataformat)\\b");
        Path root = repoRoot();
        List<Path> builds;
        try (Stream<Path> walk = Files.walk(root)) {
            builds = walk.filter(p -> p.getFileName().toString().equals("build.gradle")).filter(p -> !RepoCopies.isCopy(root, p)).toList();
        }
        assertThat(builds).as("가드가 보는 것이 있는가").hasSizeGreaterThan(12);
        List<String> offenders = new java.util.ArrayList<>();
        for (Path build : builds) {
            for (String line : Files.readAllLines(build)) {
                // 시험 클래스패스는 허용 — 운영에 남는 것(Eureka 가 끌고 온다)을 시험이 흉내 낸다 [JA] テストのクラスパスは許す
                if (jackson2.matcher(line.replaceFirst("//.*", "")).find() && !line.strip().startsWith("testImplementation ")) {
                    offenders.add(root.relativize(build) + ": " + line.strip());
                }
            }
        }
        assertThat(offenders).as("Jackson 2 의존성 — tools.jackson(spring-boot-jackson)으로").isEmpty();
    }

    /**
     * 전환 3단계 — Redis 값 직렬화기는 Jackson 3 판만, 매퍼는 <b>Jackson 2 때의 기본값에서</b> 시작한다. 배포 · 되돌림 중 옛 파드(Jackson 2)와
     * 새 파드가 같은 키를 읽는다: Jackson 3 의 기본값은 원시값 자리의 null 을 거절하고(읽기 실패 → 캐시가 조용히 듣지 않는다) 프로퍼티를
     * 가나다순으로 쓴다(docs/104 §2-3-3). 값이 실제로 같은지는 모듈마다의 고정 바이트 시험이 본다.
     * [JA] 移行の第 3 段階 — Redis の値シリアライザは Jackson 3 版だけ、マッパーは <b>Jackson 2 の頃の既定値から</b>始める。デプロイ · ロールバック中、
     * 古い Pod(Jackson 2)と新しい Pod が同じキーを読む。
     */
    @Test
    void redisSerializersStartFromJackson2Defaults() throws IOException {
        assertThat(mainSources(text -> text.contains("Jackson2JsonRedisSerializer")))
                .as("Jackson 2 판 Redis 직렬화기 — JacksonJsonRedisSerializer · GenericJacksonJsonRedisSerializer 로").isEmpty();
        List<String> offenders = mainSources(text -> text.contains("JacksonJsonRedisSerializer")
                && !(text.contains("configureForJackson2") || text.contains("builderWithJackson2Defaults") || text.contains("RedisConfig.cacheJsonMapper()")));
        assertThat(offenders).as("Redis 직렬화기의 매퍼가 Jackson 3 기본값이다 — configureForJackson2 · builderWithJackson2Defaults 로").isEmpty();
        assertThat(mainSources(text -> text.contains("JacksonJsonRedisSerializer"))).as("직렬화기를 두는 곳(가드가 보는 것이 있는가)").hasSize(4);
    }

    /**
     * 전환 2단계 (나) — 서비스 코드는 Jackson 3 만 쓴다. Jackson 2 의 매퍼 · 트리는 목록의 파일에만(단계가 끝날 때마다 줄인다).
     * 새 코드가 Jackson 2 를 다시 쓰면 HTTP 응답과 다른 규칙의 JSON 이 아웃박스 · Kafka 에 실린다. 목록에서 사라진 파일이 남아 있어도 실패.
     * [JA] 移行の第 2 段階 (ロ) — サービスコードは Jackson 3 だけを使う。Jackson 2 は一覧のファイルにだけ(段階ごとに減らす)。
     */
    @Test
    void mainSourcesUseJackson2OnlyWhereListed() throws IOException {
        java.util.regex.Pattern jackson2 = java.util.regex.Pattern.compile("com\\.fasterxml\\.jackson\\.(databind|core|datatype)\\.");
        List<String> found = mainSources(text -> jackson2.matcher(text).find());
        assertThat(found).as("Jackson 2 를 쓰는 main 소스 — 늘었으면 tools.jackson 으로, 줄었으면 목록에서 뺀다")
                .containsExactlyInAnyOrderElementsOf(STILL_JACKSON2);
    }

    /**
     * Jackson 3 의 트리에서 인자 없는 강제 변환은 맞지 않는 값에 던진다(Jackson 2 는 0 · 빈 글자) — 바깥에서 온 본문(결제 대행사 · 웹훅 · Kafka)을
     * 읽는 곳이 값 하나로 죽지 않도록 기본값을 주는 꼴만 쓴다. asText · textValue 는 Jackson 2 의 이름(지금은 폐기 예정 별칭)이다.
     * [JA] Jackson 3 のツリーでは引数なしの強制変換は合わない値で例外を投げる(Jackson 2 は 0 · 空文字) — 既定値を渡す形だけを使う。
     */
    @Test
    void treeReadsPassDefaults() throws IOException {
        java.util.regex.Pattern bare = java.util.regex.Pattern.compile(
                "\\.(asInt|asLong|asDouble|asBoolean|asString|stringValue|textValue|asText)\\(\\)|\\.asText\\(");
        List<String> offenders = mainSources(text -> text.contains("tools.jackson.databind")
                && text.lines().anyMatch(line -> bare.matcher(line).find() && !line.contains("Hashing.")));
        assertThat(offenders).as("기본값 없는 트리 읽기 — asString(\"\") · asInt(0) · asLong(0L) · asBoolean(false) · stringValue(null) 로").isEmpty();
    }

    private static List<String> mainSources(java.util.function.Predicate<String> matches) throws IOException {
        Path root = repoRoot();
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/main/"))
                    .filter(p -> !RepoCopies.isCopy(root, p))
                    .filter(p -> {
                        try {
                            return matches.test(Files.readString(p));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    })
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null && !Files.exists(dir.resolve("settings.gradle"))) {
            dir = dir.getParent();
        }
        return dir;
    }
}
