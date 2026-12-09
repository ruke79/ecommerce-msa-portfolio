package com.project.catalog_service.search;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

import com.project.common.dto.catalog.request.SearchParamsRequest;

/**
 * 운영 ES(데이터 노드 — 보안 켬, docs/112 §8)에서 catalog 가 <b>앱 계정 search_app 의 권한만으로</b> 재색인 · 릴레이 · 검색을 할 수 있는가.
 * 역할은 저장소의 {@code k8s-overlays/es-data-node/search-app-role.json} 그대로 — ops/71 apply 가 같은 파일로 만든다. 권한이 모자라면
 * 운영에서 처음 재색인할 때야 403 으로 드러난다(세대 만들기 · 별칭 바꾸기 · 옛 세대 지우기 · bulk).
 * 그리고 그 권한이 그 밖(다른 인덱스)으로 넓지 않은지.
 *
 * <p>[JA] 本番 ES(セキュリティ有効)で catalog がアプリアカウント search_app の権限だけで再索引 · リレー · 検索できるか。ロールは
 *      リポジトリの search-app-role.json そのまま。権限がその外(別のインデックス)に広くないか。
 */
@Tag("containers")
@SpringBootTest(properties = {
        "search.engine=es",
        "catalog.search.filter-keys=true",
        "catalog.search.es.settings-path=/es/es-settings-test.json",
        "catalog.search.index.relay-initial-delay-ms=3600000",
        "catalog.search.es.read-timeout-ms=5000" })
@DisplayName("ES 앱 계정(search_app) — 역할 파일의 권한만으로 재색인 · 릴레이 · 검색, 그 밖은 403 (Testcontainers)")
class EsSearchAppRoleIntegrationTest {

    static final String ELASTIC = "elastic-test-pw";
    static final String APP = "app-test-pw-1234567890";

    static ElasticsearchContainer elasticsearch = new ElasticsearchContainer(DockerImageName.parse("elasticsearch:8.15.5")
            .asCompatibleSubstituteFor("docker.elastic.co/elasticsearch/elasticsearch"))
            .withEnv("xpack.security.enabled", "true")
            .withEnv("xpack.security.http.ssl.enabled", "false")
            .withEnv("xpack.security.transport.ssl.enabled", "false")
            .withEnv("ELASTIC_PASSWORD", ELASTIC)
            .withEnv("discovery.type", "single-node")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m");

    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
            .withDatabaseName("productdb").withUsername("product").withPassword("testpw");

    static GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379).withCommand("redis-server", "--requirepass", "testpw");

    static {
        elasticsearch.withPassword(ELASTIC);
        elasticsearch.start();
        postgres.start();
        redis.start();
        try {
            // ops/71 apply 와 같은 두 요청 — 역할(저장소 파일) · 사용자
            // [JA] ops/71 apply と同じ二つのリクエスト — ロール(リポジトリのファイル) · ユーザー
            String role = Files.readString(repoFile("k8s-overlays/es-data-node/search-app-role.json"), StandardCharsets.UTF_8);
            assertThat(es("PUT", "/_security/role/search_app", role, "elastic", ELASTIC)).isEqualTo(200);
            assertThat(es("PUT", "/_security/user/search_app",
                    "{\"password\":\"" + APP + "\",\"roles\":[\"search_app\"]}", "elastic", ELASTIC)).isEqualTo(200);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static Path repoFile(String rel) {
        for (Path d = Path.of("").toAbsolutePath(); d != null; d = d.getParent()) {
            if (Files.exists(d.resolve(rel))) {
                return d.resolve(rel);
            }
        }
        throw new IllegalStateException("저장소에서 찾지 못했다: " + rel);
    }

    static int es(String method, String path, String body, String user, String password) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://" + elasticsearch.getHttpHostAddress() + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.elasticsearch.uris", () -> "http://" + elasticsearch.getHttpHostAddress());
        registry.add("spring.elasticsearch.username", () -> "search_app");
        registry.add("spring.elasticsearch.password", () -> APP);
        registry.add("spring.elasticsearch.ssl.bundle", () -> "");
        for (String ds : new String[] { "spring.datasource", "spring.datasource-data", "spring.datasource-meta" }) {
            registry.add(ds + ".url", postgres::getJdbcUrl);
            registry.add(ds + ".username", postgres::getUsername);
            registry.add(ds + ".password", postgres::getPassword);
        }
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "testpw");
        registry.add("spring.data.redis.ssl.enabled", () -> false);
        registry.add("eureka.client.enabled", () -> false);
        registry.add("eureka.client.register-with-eureka", () -> false);
        registry.add("eureka.client.fetch-registry", () -> false);
        registry.add("management.tracing.enabled", () -> false);
        registry.add("server.ssl.enabled", () -> false);
        for (String k : new String[] { "LOCAL_ELASTICSEARCH_USERNAME", "LOCAL_ELASTICSEARCH_PASSWORD", "LOCAL_CACERT_PATH", "LOCAL_CRT_PATH",
                "LOCAL_KEY_PATH", "LOCAL_KEY_STORE_PATH", "LOCAL_TRUST_STORE_PATH", "LOCAL_KEY_STORE_PASSWORD", "LOCAL_KEY_PASSWORD" }) {
            registry.add(k, () -> "");
        }
        registry.add("AMAZON_ACCESS_KEY", () -> "dummy");
        registry.add("AMAZON_SECRET_KEY", () -> "dummy");
        registry.add("AMAZON_BUCKET_NAME", () -> "dummy");
        registry.add("AMAZON_REGION", () -> "ap-northeast-2");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired SearchIndexRebuilder rebuilder;
    @Autowired ProductSearchIndex index;
    @Autowired SearchIndexRelay relay;
    @Autowired SearchIndexQueue queue;
    @Autowired EsCatalogSearch esSearch;
    @Autowired PlatformTransactionManager transactionManager;

    static class Params extends SearchParamsRequest {
        Params() {
            super();
            setPage(1);
            setPageSize(50);
        }
    }

    @Test
    @DisplayName("🔴 search_app 으로 재색인 두 번(세대 만들기 · 별칭 바꾸기 · 옛 세대 지우기) · 릴레이 · 검색이 된다 — 다른 인덱스는 403")
    void appAccountIsEnoughAndNoMore() throws Exception {
        jdbc.update("insert into product.category (category_id, category_name, slug) values (7701, 'Role', 'role')");
        jdbc.update("insert into product.product_color (color_id, color, version) values (7710, 'Teal', 0)");
        for (int i = 1; i <= 5; i++) {
            jdbc.update("insert into product.product (product_id, category_id, name, slug, brand, status, rating, version)"
                    + " values (?, 7701, ?, ?, 'Acme', 'ACTIVE', 0, 0)", 7_700_000L + i, "role item " + i, "role-" + i);
            jdbc.update("insert into product.product_sku (skuproduct_id, product_id, color_id, discount, sold, version) values (?, ?, 7710, 0, 0, 0)",
                    7_700_000L + i, 7_700_000L + i);
        }

        SearchIndexRebuilder.Result first = rebuilder.rebuild();
        assertThat(first.written()).isEqualTo(5);
        Thread.sleep(1100);
        SearchIndexRebuilder.Result second = rebuilder.rebuild();
        Thread.sleep(1100);
        SearchIndexRebuilder.Result third = rebuilder.rebuild();
        assertThat(index.readTargets()).containsExactly(third.generation());
        assertThat(es("GET", "/" + first.generation(), null, "elastic", ELASTIC)).as("가장 옛 세대는 지워졌다").isEqualTo(404);
        assertThat(second.generation()).isNotEqualTo(third.generation());

        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            jdbc.update("update product.product set name = 'renamed widget' where product_id = ?", 7_700_001L);
            queue.enqueue(7_700_001L);
        });
        assertThat(relay.runOnce(index.writeTargets())).isEqualTo(1);
        assertThat(es("POST", "/" + ProductSearchIndex.READ_ALIAS + "/_refresh", null, "search_app", APP)).isEqualTo(200);

        Params p = new Params();
        p.setSearch("widget");
        assertThat(esSearch.page(p, 0, 50).ids()).containsExactly(7_700_001L);
        Params teal = new Params();
        teal.setColor("^Teal");
        assertThat(esSearch.page(teal, 0, 50).ids()).hasSize(5);

        // 역할 밖 — 다른 인덱스를 만들거나 읽지 못한다(ES 를 같이 쓰는 다른 것이 생겨도 앱 계정은 상품 · 자동완성만)
        // [JA] ロール外 — 他のインデックスを作ったり読んだりできない(ES を共用する別のものができても、アプリのアカウントは商品 · 自動補完だけ)
        assertThat(es("PUT", "/other-index", "{}", "search_app", APP)).isEqualTo(403);
        assertThat(es("PUT", "/_security/user/x", "{\"password\":\"xxxxxxxx\",\"roles\":[]}", "search_app", APP)).isEqualTo(403);
    }
}
