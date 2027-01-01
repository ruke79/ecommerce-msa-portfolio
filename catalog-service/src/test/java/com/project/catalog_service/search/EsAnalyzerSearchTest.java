package com.project.catalog_service.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.StringReader;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

import com.project.common.dto.catalog.request.SearchParamsRequest;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;

/**
 * 운영과 같은 분석기({@code es-settings.json} — nori · kuromoji)로 이름 검색을 돌린다. 다른 ES 시험은 standard 분석기라 이 설정의 결함을 못 본다.
 *
 * <p>🐛 2027-01-01: 두 분석기에 소문자 필터가 없어, 영어와 한국어 · 일본어를 섞은 검색이 대소문자 때문에 0건이었다(docs/103 §3 단계 1-0).
 *
 * <p>[JA] 本番と同じ分析器（nori · kuromoji）で名前の検索を回す。ほかの ES のテストは standard なので、この設定の欠陥が見えない。
 */
@Tag("containers")
@DisplayName("ES 이름 검색 — 운영 분석기(nori · kuromoji)의 대소문자 · 전각 (Testcontainers)")
class EsAnalyzerSearchTest {

    private static final String INDEX = "products-analyzer";

    private static final GenericContainer<?> ES = new GenericContainer<>(new ImageFromDockerfile("es-analyzer-test", false)
            .withDockerfileFromBuilder(b -> b.from(EsTestImage.name())
                    .run("bin/elasticsearch-plugin install --batch analysis-nori analysis-kuromoji").build()))
            .withEnv("xpack.security.enabled", "false")
            .withEnv("discovery.type", "single-node")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withExposedPorts(9200)
            .waitingFor(Wait.forHttp("/_cluster/health?wait_for_status=yellow&timeout=60s").forPort(9200));

    private static ElasticsearchClient client;

    private static class Params extends SearchParamsRequest {
        Params(String term) {
            super();
            setSearch(term);
        }
    }

    @BeforeAll
    static void index() throws IOException {
        ES.start();
        client = ElasticsearchClient.of(b -> b.host("http://" + ES.getHost() + ":" + ES.getMappedPort(9200)));
        String body = new ProductSearchIndex(client, "/es/es-settings.json").createBody(3);
        client.indices().create(c -> c.index(INDEX).withJson(new StringReader(body)));
        put(1, "Acme Wireless Earbuds A1", "Acme 무선 이어폰 A1", "Acme ワイヤレスイヤホン A1");
        put(2, "Bolt Gaming Laptop B2", "Bolt 게이밍 노트북 B2", "Bolt ゲーミングノートパソコン B2");
        put(3, "Cove Running Shoes C3", "Cove 러닝화 C3", "Cove ランニングシューズ C3");
    }

    private static void put(long pid, String name, String ko, String ja) throws IOException {
        client.index(i -> i.index(INDEX).id(String.valueOf(pid)).refresh(Refresh.True)
                .document(Map.of("pid", pid, "name", name, "nameKo", ko, "nameJa", ja)));
    }

    @AfterAll
    static void stop() {
        ES.stop();
    }

    @ParameterizedTest(name = "{0} → 상품 {1}")
    @CsvSource({
            // 섞인 말 — 영어는 소문자 · 대문자 · 전각 [JA] 混ざった言葉 — 英語は小文字 · 大文字 · 全角
            "wireless 이어폰, 1", "WIRELESS 이어폰, 1", "ｗｉｒｅｌｅｓｓ 이어폰, 1", "running シューズ, 3", "gaming 노트북, 2",
            // 전부터 되던 것 [JA] 以前からできていたもの
            "Wireless 이어폰, 1", "무선 이어폰, 1", "ワイヤレスイヤホン, 1", "wireless earbuds, 1", "러닝화, 3", "ランニングシューズ, 3" })
    void findsRegardlessOfCaseAndWidth(String term, long pid) throws IOException {
        List<String> ids = client.search(s -> s.index(INDEX).query(EsProductQuery.build(new Params(term))), Void.class)
                .hits().hits().stream().map(h -> h.id()).toList();

        assertThat(ids).containsExactly(String.valueOf(pid));
    }
}
