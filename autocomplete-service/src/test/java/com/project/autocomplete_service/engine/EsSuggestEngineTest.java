package com.project.autocomplete_service.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.project.autocomplete_service.config.AutocompleteProperties;

/** 실제 ES 8.15.5(실습 · k8s/90 과 같은 판)로 completion 세대를 만들고 별칭을 옮긴다. [JA] 実際の ES で completion の世代を作り別名を移す。 */
@Tag("containers")
@Testcontainers
@DisplayName("ES 엔진(completion) — 별칭 교체 · 무게 순서 · Trie 와 같은 접두사 규칙 · fuzzy")
class EsSuggestEngineTest {

    @Container
    static ElasticsearchContainer es = new ElasticsearchContainer(DockerImageName.parse("elasticsearch:8.15.5")
            .asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch"))
            .withEnv("xpack.security.enabled", "false")
            .withEnv("discovery.type", "single-node")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");

    private static AutocompleteProperties props(boolean fuzzy) {
        return new AutocompleteProperties(10, 10, 30, Duration.ofSeconds(1),
                new AutocompleteProperties.Redis(false, "localhost", 1, "", false, Duration.ofSeconds(1), 0.4, Duration.ofDays(1)),
                new AutocompleteProperties.Es(true, "http://" + es.getHttpHostAddress(), "ac-suggest", Duration.ofSeconds(5), fuzzy, "", ""),
                new AutocompleteProperties.Build(true, Duration.ofMinutes(10), Duration.ofHours(24), Duration.ofMinutes(1), 2, 6));
    }

    private static PrefixTable table(List<PrefixTable.Entry> in) {
        return PrefixTable.build(in, 10, 30);
    }

    private static int indices() throws Exception {
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://" + es.getHttpHostAddress() + "/_cat/indices/ac-suggest-*?h=index")).build(),
                HttpResponse.BodyHandlers.ofString());
        return (int) r.body().lines().filter(l -> !l.isBlank()).count();
    }

    @Test
    @DisplayName("🔴 빈 엔진은 빈 제안 → 세대를 만들면 무게 순서 · 입력 전체의 접두사(가운데 낱말로는 안 맞는다) · 옛 인덱스 정리")
    void buildsSwapsAndCleansUp() throws Exception {
        EsSuggestEngine engine = new EsSuggestEngine(props(false));
        assertThat(engine.current()).isNull();
        assertThat(engine.suggest("la", 5)).isEmpty();

        engine.build(table(List.of(new PrefixTable.Entry("laptop", 50), new PrefixTable.Entry("lamp", 90),
                new PrefixTable.Entry("gaming laptop", 70))), "v1");
        assertThat(engine.suggest("la", 5)).containsExactly("lamp", "laptop");
        assertThat(engine.suggest("lap", 5)).containsExactly("laptop");   // 'gaming laptop' 은 'lap' 으로 시작하지 않는다(Trie 와 같다)
        // [JA] 'gaming laptop' は 'lap' で始まらない(Trie と同じ)
        assertThat(engine.current().version()).isEqualTo("v1");

        engine.build(table(List.of(new PrefixTable.Entry("beta", 1))), "v2");
        engine.build(table(List.of(new PrefixTable.Entry("gamma", 1))), "v3");
        assertThat(engine.suggest("g", 5)).containsExactly("gamma");
        assertThat(engine.current().version()).isEqualTo("v3");
        assertThat(indices()).as("지금 · 바로 앞만").isEqualTo(2);
    }

    @Test
    @DisplayName("fuzzy(4글자 이상) — 한 글자 틀려도 제안, Trie 에는 없는 것(비교 항목)")
    void fuzzyCatchesOneTypo() {
        EsSuggestEngine engine = new EsSuggestEngine(props(true));
        engine.build(table(List.of(new PrefixTable.Entry("headphones", 10))), "v-fuzzy");

        assertThat(engine.suggest("hedp", 5)).containsExactly("headphones");
        assertThat(new EsSuggestEngine(props(false)).suggest("hedp", 5)).isEmpty();
    }

    @Test
    @DisplayName("🔴 정확한 접두사가 먼저 — fuzzy 는 남은 자리만(무게가 커도 한 글자 바꾼 접두사가 정확한 것을 밀어내지 않는다)")
    void exactMatchesComeBeforeFuzzyOnes() {
        EsSuggestEngine engine = new EsSuggestEngine(props(true));
        engine.build(table(List.of(new PrefixTable.Entry("wireless e-reader", 5), new PrefixTable.Entry("wireless mouse", 90),
                new PrefixTable.Entry("wireless projector", 80))), "v-order");

        assertThat(engine.suggest("wireless e", 2)).containsExactly("wireless e-reader", "wireless mouse");
        assertThat(engine.suggest("wireless e", 1)).containsExactly("wireless e-reader");
    }
}
