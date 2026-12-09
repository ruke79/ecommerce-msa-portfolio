package com.project.autocomplete_service.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.autocomplete_service.config.AutocompleteProperties;

/**
 * 운영 ES(보안 켬, docs/112 §8)에서 자동완성이 앱 계정 search_app(역할 파일 k8s-overlays/es-data-node/search-app-role.json)으로
 * 세대를 만들고 별칭을 옮기고 제안한다 — 인증 머리를 빠뜨리면 401, 역할에 ac-suggest* 가 빠지면 403 으로 드러난다.
 * [JA] 本番 ES(セキュリティ有効)で自動補完がアプリアカウントで世代を作り別名を移し提案する。
 */
@Tag("containers")
@Testcontainers
@DisplayName("ES 엔진 — 보안 켠 ES 에서 앱 계정(search_app)으로 세대 · 별칭 · 제안, 인증 없으면 실패")
class EsSuggestEngineSecuredTest {

    static final String ELASTIC = "elastic-test-pw";
    static final String APP = "app-test-pw-1234567890";

    @Container
    static ElasticsearchContainer es = new ElasticsearchContainer(DockerImageName.parse("elasticsearch:8.15.5")
            .asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch"))
            .withPassword(ELASTIC)
            .withEnv("xpack.security.enabled", "true")
            .withEnv("xpack.security.http.ssl.enabled", "false")
            .withEnv("xpack.security.transport.ssl.enabled", "false")
            .withEnv("discovery.type", "single-node")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");

    static int call(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://" + es.getHttpHostAddress() + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(("elastic:" + ELASTIC).getBytes(StandardCharsets.UTF_8)));
        b.method(method, HttpRequest.BodyPublishers.ofString(body));
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    static Path repoFile(String rel) {
        for (Path d = Path.of("").toAbsolutePath(); d != null; d = d.getParent()) {
            if (Files.exists(d.resolve(rel))) {
                return d.resolve(rel);
            }
        }
        throw new IllegalStateException("저장소에서 찾지 못했다: " + rel);
    }

    @BeforeAll
    static void account() throws Exception {
        String role = Files.readString(repoFile("k8s-overlays/es-data-node/search-app-role.json"), StandardCharsets.UTF_8);
        assertThat(call("PUT", "/_security/role/search_app", role)).isEqualTo(200);
        assertThat(call("PUT", "/_security/user/search_app", "{\"password\":\"" + APP + "\",\"roles\":[\"search_app\"]}")).isEqualTo(200);
    }

    private static AutocompleteProperties props(String user, String password) {
        return new AutocompleteProperties(10, 10, 30, Duration.ofSeconds(1),
                new AutocompleteProperties.Redis(false, "localhost", 1, "", false, Duration.ofSeconds(1), 0.4, Duration.ofDays(1)),
                new AutocompleteProperties.Es(true, "http://" + es.getHttpHostAddress(), "ac-suggest", Duration.ofSeconds(5), false, user, password),
                new AutocompleteProperties.Build(true, Duration.ofMinutes(10), Duration.ofHours(24), Duration.ofMinutes(1), 2, 6));
    }

    @Test
    @DisplayName("🔴 앱 계정으로 세대 둘 · 제안 · 옛 세대 정리가 된다 — 인증이 없으면 세대를 만들지 못한다")
    void appAccountBuildsAndSuggests() {
        EsSuggestEngine engine = new EsSuggestEngine(props("search_app", APP));
        engine.build(PrefixTable.build(List.of(new PrefixTable.Entry("lamp", 9)), 10, 30), "v1");
        engine.build(PrefixTable.build(List.of(new PrefixTable.Entry("laptop", 5)), 10, 30), "v2");
        assertThat(engine.suggest("la", 5)).containsExactly("laptop");
        assertThat(engine.current().version()).isEqualTo("v2");

        EsSuggestEngine anonymous = new EsSuggestEngine(props("", ""));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                anonymous.build(PrefixTable.build(List.of(new PrefixTable.Entry("x", 1)), 10, 30), "v3"))
                .hasMessageContaining("401");
    }

    @Test
    @DisplayName("설정 출력에 비밀번호가 없다(길이만)")
    void toStringHidesPassword() {
        AutocompleteProperties.Es e = props("search_app", APP).es();
        assertThat(e.toString()).doesNotContain(APP).contains("(" + APP.length() + ")");
        assertThat(e.basicAuth()).startsWith("Basic ");
        assertThat(props("", "").es().basicAuth()).isNull();
    }
}
