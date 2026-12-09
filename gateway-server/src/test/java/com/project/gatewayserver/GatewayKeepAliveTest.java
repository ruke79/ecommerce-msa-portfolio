package com.project.gatewayserver;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;
import reactor.netty.resources.ConnectionProvider;

/**
 * 게이트웨이 연결 하나의 요청 수 상한(server.netty.max-keep-alive-requests — docs/107 §7 H2).
 *
 * <p>🐛 2026-11-30 HPA 소크: 나중에 뜬 게이트웨이 파드가 초당 4 요청만 받았다 — keep-alive 연결은 맺을 때만 파드를 고르고(Service), Reactor
 * Netty 의 기본은 무제한이라 앞서 맺은 연결이 끝까지 먼저 뜬 파드로 갔다. 상한을 넘으면 Connection: close 로 닫아 새 연결이 다시 고르게 한다.
 * 상한 3 으로 띄워 한 연결로 여섯 번 — 셋째 응답이 닫고 연결은 둘. 기본값 1000 은 yml 에서 온다(설정을 빼면 둘째 시험이 실패).
 * [JA] 接続一本の要求数の上限 — 上限 3 で一本の接続から六回、三回目の応答が閉じて接続は二本。既定 1000 は yml から。
 */
@DisplayName("게이트웨이 keep-alive 상한 — 넘으면 연결을 닫아 새 연결이 파드를 다시 고른다 (docs/107 §7 H2)")
class GatewayKeepAliveTest {

    static final DisposableServer CATALOG = HttpServer.create().host("127.0.0.1").port(0)
            .route(r -> r.get("/api/content/home", (req, res) -> res.sendString(Mono.just("home"))))
            .bindNow();

    @AfterAll
    static void stop() {
        CATALOG.disposeNow();
    }

    static void common(DynamicPropertyRegistry registry) {
        NettyServerTest.properties(registry);
        registry.add("spring.cloud.discovery.client.simple.instances.catalog-service[0].uri", () -> "http://127.0.0.1:" + CATALOG.port());
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @DisplayName("상한 3")
    class LimitThree {

        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry registry) {
            common(registry);
            registry.add("GATEWAY_MAX_KEEP_ALIVE_REQUESTS", () -> "3");
        }

        @LocalServerPort
        int port;

        @Test
        @DisplayName("🔴 한 연결로 여섯 번 — 셋째 응답이 Connection: close, 연결은 둘")
        void closesAfterTheLimit() {
            Set<Object> channels = ConcurrentHashMap.newKeySet();
            ConnectionProvider one = ConnectionProvider.create("keep-alive-test", 1);
            try {
                HttpClient client = HttpClient.create(one).baseUrl("http://127.0.0.1:" + port)
                        .doOnConnected(c -> channels.add(c.channel().id()));
                List<String> connectionHeaders = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    String h = client.get().uri("/catalog-service/api/content/home")
                            .responseSingle((res, body) -> body.asString()
                                    .map(b -> String.valueOf(res.responseHeaders().get("Connection"))))
                            .block(Duration.ofSeconds(15));
                    connectionHeaders.add(h);
                }
                assertThat(connectionHeaders.get(2)).isEqualToIgnoringCase("close");
                assertThat(connectionHeaders.get(0)).isNotEqualToIgnoringCase("close");
                assertThat(channels).as("상한을 넘으면 새 연결 — 그때 Service 가 파드를 다시 고른다").hasSize(2);
            } finally {
                one.disposeLater().block(Duration.ofSeconds(5));
            }
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    @DisplayName("기본값")
    class Default {

        @DynamicPropertySource
        static void properties(DynamicPropertyRegistry registry) {
            common(registry);
        }

        @Value("${server.netty.max-keep-alive-requests:}")
        String limit;

        @Test
        @DisplayName("🔴 기본 상한 1000 — 무제한(빈 값)이면 HPA 가 늘린 파드가 논다")
        void defaultIsBounded() {
            assertThat(limit).isEqualTo("1000");
        }
    }
}
