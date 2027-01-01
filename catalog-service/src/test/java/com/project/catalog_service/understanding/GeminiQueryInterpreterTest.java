package com.project.catalog_service.understanding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@DisplayName("Gemini 호출 — 보내는 것 · 시간 상한 · 실패")
class GeminiQueryInterpreterTest {

    private static final String KEY = "test-key-not-real";
    private static final String TERM = "5만원 이하 \"빨간\" 러닝화";

    interface Reply {
        void to(HttpExchange e) throws Exception;
    }

    private HttpServer server;
    private volatile Reply reply;
    private final AtomicReference<String> sent = new AtomicReference<>();
    private final AtomicReference<HttpExchange> seen = new AtomicReference<>();

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", e -> {
            sent.set(new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            seen.set(e);
            try {
                reply.to(e);
            } catch (Exception ignored) {
                // 부르는 쪽이 끊었다
                // [JA] 呼び出し側が切断した
            } finally {
                e.close();
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private GeminiQueryInterpreter gemini(long timeoutMs) {
        return new GeminiQueryInterpreter("http://127.0.0.1:" + server.getAddress().getPort(), KEY, "gemini-helium", "low", timeoutMs, 1350, 147);
    }

    private static Reply body(int status, String json) {
        return e -> {
            byte[] b = json.getBytes(StandardCharsets.UTF_8);
            e.sendResponseHeaders(status, b.length);
            e.getResponseBody().write(b);
        };
    }

    private static String interaction(String status, String text) {
        return JsonMapper.builder().build().writeValueAsString(java.util.Map.of("status", status, "steps", java.util.List.of(
                java.util.Map.of("type", "thought", "content", java.util.List.of(java.util.Map.of("type", "text", "text", "생각"))),
                java.util.Map.of("type", "model_output", "content", java.util.List.of(java.util.Map.of("type", "text", "text", text))))));
    }

    @Test
    @DisplayName("🔴 검색어는 input 에 JSON 문자열로만 · store=false · 키는 머리말에만, 답은 model_output 의 글만")
    void request() {
        reply = body(200, interaction("completed", "{\"a\":1}"));
        assertThat(gemini(5000).interpret(TERM)).isEqualTo("{\"a\":1}");

        JsonNode n = JsonMapper.builder().build().readTree(sent.get());
        assertThat(seen.get().getRequestURI().toString()).isEqualTo("/v1beta/interactions");
        assertThat(seen.get().getRequestHeaders().getFirst("x-goog-api-key")).isEqualTo(KEY);
        assertThat(sent.get()).doesNotContain(KEY);
        assertThat(n.get("store").asBoolean(true)).isFalse();
        assertThat(JsonMapper.builder().build().readValue(n.get("input").asString(""), String.class)).isEqualTo(TERM);
        assertThat(n.get("system_instruction").asString("")).contains("Running Shoes", "1350 KRW").doesNotContain("빨간");
        assertThat(n.at("/generation_config/thinking_level").asString("")).isEqualTo("low");
        assertThat(n.at("/response_format/schema/required").size()).isEqualTo(5);
    }

    @Test
    @DisplayName("🔴 시간 상한은 응답을 다 받을 때까지 — 머리말만 먼저 오고 본문이 늘어져도 끊는다")
    void deadlineCoversTheBody() {
        reply = e -> {
            e.sendResponseHeaders(200, 0);
            OutputStream out = e.getResponseBody();
            for (int i = 0; i < 50; i++) {
                out.write(' ');
                out.flush();
                Thread.sleep(100);
            }
        };
        long start = System.nanoTime();
        assertThatThrownBy(() -> gemini(300).interpret(TERM)).hasMessage("timeout");
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(2500);
    }

    @Test
    @DisplayName("🔴 402 · 잘린 답 · 글 없는 답은 예외 — 문구에 검색어 · 키 · 본문이 없다")
    void failures() {
        reply = body(402, "{\"error\":{\"message\":\"credits depleted " + KEY + "\"}}");
        assertThatThrownBy(() -> gemini(5000).interpret(TERM)).hasMessage("status 402");
        reply = body(200, interaction("incomplete", "{\"productTypes\":[]}"));
        assertThatThrownBy(() -> gemini(5000).interpret(TERM)).hasMessage("incomplete");
        reply = body(200, "{\"status\":\"completed\",\"steps\":[]}");
        assertThatThrownBy(() -> gemini(5000).interpret(TERM)).hasMessage("empty");
    }

    @Test
    @DisplayName("키가 비어 있으면 쓸 수 없다")
    void noKey() {
        assertThat(new GeminiQueryInterpreter("http://127.0.0.1:1", "  ", "m", "low", 100, 1350, 147).available()).isFalse();
    }
}
