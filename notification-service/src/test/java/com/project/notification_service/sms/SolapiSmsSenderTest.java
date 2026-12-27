package com.project.notification_service.sms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.project.notification_service.config.SmsConfig;
import com.project.notification_service.sms.SolapiSmsSender.IntlNumberFormat;
import com.project.notification_service.sms.SolapiSmsSender.SolapiConfig;
import com.sun.net.httpserver.HttpServer;

/**
 * 솔라피 발송기 — 가짜 HTTP 서버로 서명 · 본문 모양 · 응답 해석(접수 · 재시도 · 영구)을 본다(docs/24 §9-1).
 *
 * <p>가장 중요한 것은 <b>2xx 안의 접수 실패</b>다: 솔라피는 발신번호 미등록 · 잔액 부족 · 해외 권한 없음을
 * 200 + {@code failedMessageList} 로 돌려준다. 상태 코드만 보는 {@link HttpSmsSender} 식으로 읽으면
 * 아무것도 안 나갔는데 '보냈다' 로 남는다.
 * [JA] 偽 HTTP サーバーで署名 · 本文 · 応答の解釈を確かめる。2xx 内の受付失敗を恒久失敗として扱うのが要点。
 */
@DisplayName("솔라피 SMS 발송기")
class SolapiSmsSenderTest {

    private static final String SECRET = "test-secret";
    private static final String DATE = "2026-12-03T00:00:00Z";
    private static final String SALT = "0123456789abcdefghijklmnopqrstuv";
    /** python: hmac.new(b'test-secret', b'2026-12-03T00:00:00Z' + salt, sha256).hexdigest() — 구현과 독립으로 계산한 값. */
    // [JA] python: hmac.new(b'test-secret', b'2026-12-03T00:00:00Z' + salt, sha256).hexdigest() — 実装とは独立に計算した値。
    private static final String SIGNATURE = "348a039b764c87942ffed5cd8c483442ba4e3fee935b65383be6d55dde65c032";

    private final JsonMapper mapper = com.project.common.json.PlainJson.MAPPER;
    private HttpServer server;
    private final List<String> bodies = new ArrayList<>();
    private final List<String> auths = new ArrayList<>();
    private final List<String> paths = new ArrayList<>();
    private volatile int status = 200;
    private volatile String response = "{}";

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            auths.add(exchange.getRequestHeaders().getFirst("Authorization"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private SolapiSmsSender sender(IntlNumberFormat intl) {
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        return new SolapiSmsSender(
                new SolapiConfig(base, "KEY123", SECRET, "02-555-1234", intl, Duration.ofSeconds(2)),
                mapper, Clock.fixed(Instant.parse(DATE), ZoneOffset.UTC), () -> SALT);
    }

    private JsonNode sentMessage() throws IOException {
        return mapper.readTree(bodies.get(0)).path("messages").get(0);
    }

    @Test
    @DisplayName("Authorization 은 HMAC-SHA256(API Secret, date + salt) 의 hex — 공식 SDK 와 같은 모양")
    void 서명() {
        sender(IntlNumberFormat.SIGNIFICANT).send("+821012345678", "인증번호 123456");

        assertThat(paths).containsExactly("/messages/v4/send-many/fast");
        assertThat(auths.get(0)).isEqualTo("HMAC-SHA256 apiKey=KEY123, date=" + DATE + ", salt=" + SALT
                + ", signature=" + SIGNATURE);
    }

    @Test
    @DisplayName("salt 는 영숫자 32자, 매번 다르다")
    void salt() {
        String a = SolapiSmsSender.randomSalt();
        assertThat(a).matches("[0-9A-Za-z]{32}");
        assertThat(SolapiSmsSender.randomSalt()).isNotEqualTo(a);
    }

    @Test
    @DisplayName("한국: 국내 표기 숫자 · 국가 · 유형 없음(솔라피가 SMS · LMS 를 고른다)")
    void 한국_본문() throws IOException {
        sender(IntlNumberFormat.SIGNIFICANT).send("+821012345678", "인증번호 123456");

        JsonNode m = sentMessage();
        assertThat(m.path("to").asString("")).isEqualTo("01012345678");
        assertThat(m.path("from").asString("")).isEqualTo("025551234");
        assertThat(m.path("text").asString("")).isEqualTo("인증번호 123456");
        assertThat(m.has("country")).isFalse();
        assertThat(m.has("type")).isFalse();
    }

    @Test
    @DisplayName("일본: country=81 · type=SMS · 번호는 국가 번호 뒤(기본) — 한 건(70자)으로 자른다")
    void 일본_본문() throws IOException {
        String longText = "認証コード".repeat(20);   // 100자 — 해외는 LMS 가 없다
        // [JA] 100 文字 — 海外は LMS がない

        sender(IntlNumberFormat.SIGNIFICANT).send("+819012345678", longText);

        JsonNode m = sentMessage();
        assertThat(m.path("country").asString("")).isEqualTo("81");
        assertThat(m.path("type").asString("")).isEqualTo("SMS");
        assertThat(m.path("to").asString("")).isEqualTo("9012345678");
        assertThat(m.path("text").asString("")).hasSizeLessThanOrEqualTo(SmsMessage.UCS2_CHAR_LIMIT);
    }

    @Test
    @DisplayName("일본 national: 국내 표기(앞 0) — 실기 확인 결과에 따라 설정으로 바꾼다")
    void 일본_national() throws IOException {
        sender(IntlNumberFormat.NATIONAL).send("+819012345678", "code 123456");

        assertThat(sentMessage().path("to").asString("")).isEqualTo("09012345678");
    }

    @Test
    @DisplayName("2xx + 메시지 id → 접수")
    void 접수() {
        response = "{\"failedMessageList\":[],\"groupInfo\":{\"groupId\":\"G1\"},"
                + "\"messageList\":[{\"messageId\":\"M1\",\"statusCode\":\"2000\"}]}";

        SmsResult r = sender(IntlNumberFormat.SIGNIFICANT).send("+821012345678", "x");

        assertThat(r.status()).isEqualTo(SmsResult.Status.SENT);
        assertThat(r.providerMessageId()).isEqualTo("M1");
    }

    @Test
    @DisplayName("2xx 라도 failedMessageList 가 있으면 영구 실패 — 발신번호 미등록 등, 번호는 가린다")
    void 접수_실패() {
        response = "{\"failedMessageList\":[{\"to\":\"01012345678\",\"statusCode\":\"1062\","
                + "\"statusMessage\":\"발신번호 미등록 01012345678\"}],\"groupInfo\":{\"groupId\":\"G1\"}}";

        SmsResult r = sender(IntlNumberFormat.SIGNIFICANT).send("+821012345678", "x");

        assertThat(r.status()).isEqualTo(SmsResult.Status.PERMANENT);
        assertThat(r.detail()).contains("1062").contains("발신번호 미등록").doesNotContain("01012345678");
    }

    @Test
    @DisplayName("429 · 5xx → 재시도, 그 밖의 4xx(서명 · 키) → 영구")
    void 상태_코드() {
        SolapiSmsSender s = sender(IntlNumberFormat.SIGNIFICANT);

        status = 429;
        response = "{\"errorCode\":\"TooManyRequests\",\"errorMessage\":\"slow down\"}";
        assertThat(s.send("+821012345678", "x").status()).isEqualTo(SmsResult.Status.RETRYABLE);

        status = 503;
        response = "";
        assertThat(s.send("+821012345678", "x").status()).isEqualTo(SmsResult.Status.RETRYABLE);

        status = 401;
        response = "{\"errorCode\":\"SignatureDoesNotMatch\",\"errorMessage\":\"bad signature\"}";
        SmsResult r = s.send("+821012345678", "x");
        assertThat(r.status()).isEqualTo(SmsResult.Status.PERMANENT);
        assertThat(r.detail()).contains("401").contains("SignatureDoesNotMatch");
    }

    @Test
    @DisplayName("403 해외 IP 차단 — 솔라피가 실은 우리 공인 IP 는 결과 · 로그 문구에 남지 않는다(docs/24 §9-1)")
    void 해외_IP_차단_문구의_IP_를_가린다() {
        SolapiSmsSender s = sender(IntlNumberFormat.SIGNIFICANT);
        status = 403;
        response = "{\"errorCode\":\"OverseasAccessBlocked\",\"errorMessage\":"
                + "\"전송자격인증제 및 법령 개정에 따라 해외 IP(203.0.113.45, US)에서는 문자 · RCS 발송을 이용할 수 없습니다.\"}";
        SmsResult r = s.send("+821012345678", "x");
        assertThat(r.status()).isEqualTo(SmsResult.Status.PERMANENT);
        assertThat(r.detail()).contains("403").contains("OverseasAccessBlocked").contains("해외 IP(<ip>, US)")
                .doesNotContain("203.0.113.45");
    }

    @Test
    @DisplayName("닿지 못함 → 재시도")
    void 연결_실패() throws IOException {
        HttpServer closed = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = closed.getAddress().getPort();
        closed.stop(0);   // 그 포트는 이제 아무도 듣지 않는다
        // [JA] そのポートはもう誰も待ち受けていない
        SolapiSmsSender s = new SolapiSmsSender(
                new SolapiConfig("http://127.0.0.1:" + port, "KEY123", SECRET, "025551234",
                        IntlNumberFormat.SIGNIFICANT, Duration.ofSeconds(1)),
                mapper, Clock.systemUTC(), () -> SALT);

        assertThat(s.send("+821012345678", "x").status()).isEqualTo(SmsResult.Status.RETRYABLE);
    }

    @Test
    @DisplayName("설정의 toString 에 키 · 비밀이 없다")
    void 비밀_출력_없음() {
        String text = new SolapiConfig("https://api.solapi.com", "KEY123", SECRET, "025551234",
                IntlNumberFormat.SIGNIFICANT, Duration.ofSeconds(5)).toString();

        assertThat(text).doesNotContain("KEY123").doesNotContain(SECRET);
    }

    @Test
    @DisplayName("SmsConfig: provider=solapi 는 키 · 비밀 · 발신번호가 다 있어야 켜진다(비었거나 REPLACE_ME 면 기동 실패)")
    void 설정_검사() {
        SmsConfig config = new SmsConfig();
        ReflectionTestUtils.setField(config, "provider", "solapi");
        ReflectionTestUtils.setField(config, "solapiBaseUrl", "https://api.solapi.com");
        ReflectionTestUtils.setField(config, "solapiApiKey", "KEY123");
        ReflectionTestUtils.setField(config, "solapiApiSecret", "");
        ReflectionTestUtils.setField(config, "solapiIntlToFormat", "significant");
        ReflectionTestUtils.setField(config, "from", "025551234");
        ReflectionTestUtils.setField(config, "timeoutMs", 5000L);

        assertThatThrownBy(() -> config.smsSender(mapper)).isInstanceOf(IllegalStateException.class);

        ReflectionTestUtils.setField(config, "solapiApiSecret", "REPLACE_ME");
        assertThatThrownBy(() -> config.smsSender(mapper)).hasMessageContaining("SOLAPI_API_SECRET");

        ReflectionTestUtils.setField(config, "solapiApiSecret", "real-secret");
        SmsSender s = config.smsSender(mapper);
        assertThat(s.name()).isEqualTo("solapi");
        assertThat(s.isLive()).isTrue();

        ReflectionTestUtils.setField(config, "solapiIntlToFormat", "e164");
        assertThatThrownBy(() -> config.smsSender(mapper)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("공급자 메시지의 긴 숫자는 가리고 200자로 자른다")
    void scrub() {
        assertThat(SolapiSmsSender.scrub("to 819012345678 failed")).isEqualTo("to *** failed");
        assertThat(SolapiSmsSender.scrub("a".repeat(300))).hasSize(201);
    }

    @Test
    @DisplayName("공급자 메시지의 IPv4 · IPv6 는 가리고, 판 번호 · 금액 · 상태 코드는 남긴다")
    void scrubIp() {
        assertThat(SolapiSmsSender.scrub("IP(198.51.100.7, US) blocked")).isEqualTo("IP(<ip>, US) blocked");
        assertThat(SolapiSmsSender.scrub("from 2001:db8::1 denied")).isEqualTo("from <ip> denied");
        assertThat(SolapiSmsSender.scrub("from 2001:db8:0:0:0:0:2:1, US")).isEqualTo("from <ip>, US");
        assertThat(SolapiSmsSender.scrub("from ::ffff:192.0.2.9")).isEqualTo("from ::ffff:<ip>");
        assertThat(SolapiSmsSender.scrub("api v4.1.2 · 1,200원 · 3030 잔액 부족")).isEqualTo("api v4.1.2 · 1,200원 · 3030 잔액 부족");
    }
}
