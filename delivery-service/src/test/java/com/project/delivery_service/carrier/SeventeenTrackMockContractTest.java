package com.project.delivery_service.carrier;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.project.delivery_service.domain.DeliveryStatus;

/**
 * 택배사 부하 시험의 17TRACK 모의 서버(ops/carrier-mock — WireMock, docs/108 §8-1)가 <b>우리 실제 17TRACK 어댑터</b>와 맞물리는가.
 *
 * <p>실습에서는 delivery 의 {@code DELIVERY_17TRACK_BASE_URL} 만 이 모의 서버로 돌린다 — 운영 코드는 그대로다. 그래서 저장소의 매핑
 * 파일을 그대로 올린 WireMock 에 {@link SeventeenTrackCarrierAdapter} 를 붙여 본다: 시간에 따라 나아가는 송장 · 등록 전 송장(등록을
 * 부르고 '아직 없음') · 모르는 송장 · 키 없음 401 · 429 · 5xx · 느린 응답(시간 초과). 모의 서버는 상태가 없다 — 송장 번호에 시작 시각 ·
 * 한 단계 초를 싣는다({@code CM-<epoch 초>-<단계 초>-…}).
 *
 * <p>[JA] 宅配会社負荷試験の 17TRACK モック(WireMock)が当方の実際の 17TRACK アダプタと噛み合うか。リポジトリのマッピングをそのまま載せた
 *      WireMock にアダプタをつなぐ。モックは状態を持たない — 送り状番号に開始時刻 · 一段階の秒を載せる。
 */
@Tag("containers")
@Testcontainers
@DisplayName("17TRACK 모의 서버(ops/carrier-mock) ↔ 실제 17TRACK 어댑터 — 택배사 부하 시험의 전제 (docs/108 §8-1)")
class SeventeenTrackMockContractTest {

    private static Path root() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("settings.gradle"))) {
            p = p.getParent();
        }
        if (p == null) {
            throw new IllegalStateException("저장소 루트(settings.gradle)를 찾지 못했다");
        }
        return p;
    }

    @Container
    static GenericContainer<?> mock = new GenericContainer<>(DockerImageName.parse("wiremock/wiremock:3.9.1"))
            .withFileSystemBind(root().resolve("ops/carrier-mock/mappings").toString(), "/home/wiremock/mappings", BindMode.READ_ONLY)
            .withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/__admin/mappings").forPort(8080).withStartupTimeout(Duration.ofMinutes(2)));

    private final JsonMapper om = com.project.common.json.PlainJson.MAPPER;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private static String base() {
        return "http://" + mock.getHost() + ":" + mock.getMappedPort(8080);
    }

    private SeventeenTrackCarrierAdapter adapter(String key, Duration readTimeout) {
        var client = new SeventeenTrackClient(base() + "/track/v2.4", key, 50, Duration.ofSeconds(2),
                Duration.ofSeconds(2), readTimeout, om);
        return new SeventeenTrackCarrierAdapter("YAMATO", 100062, client);
    }

    private SeventeenTrackCarrierAdapter adapter() {
        return adapter("test-key", Duration.ofSeconds(5));
    }

    @BeforeEach
    @AfterEach
    void resetJournalAndExtraStubs() throws Exception {
        // 시험마다 더한 매핑(429 · 5xx · 느림)을 지우고 저장소 매핑만 남긴다 · 요청 기록도 비운다
        // [JA] テストごとに追加したマッピング(429 · 5xx · 遅延)を消してリポジトリのマッピングだけ残す · リクエスト記録も空にする
        send(HttpRequest.newBuilder(URI.create(base() + "/__admin/mappings/reset")).POST(HttpRequest.BodyPublishers.noBody()).build());
        send(HttpRequest.newBuilder(URI.create(base() + "/__admin/requests")).DELETE().build());
    }

    @Test
    @DisplayName("CM-<시작>-<단계>-… 송장: 지난 단계만큼 접수 → 집화 → 이동 → 배달 출발 → 완료, 시각은 시작 + 단계 × i (UTC)")
    void progressesWithElapsedTime() {
        long start = Instant.now().getEpochSecond() - 250;    // 단계 100초 → 0 · 1 · 2 단계가 지났다
        // [JA] 段階 100 秒 → 0 · 1 · 2 段階が過ぎた
        TrackingResult r = adapter().track("CM-" + start + "-100-0001", false);

        assertThat(r.isOk()).isTrue();
        assertThat(r.events()).extracting(TrackingEvent::status)
                .containsExactly(DeliveryStatus.INFO_RECEIVED, DeliveryStatus.PICKED_UP, DeliveryStatus.IN_TRANSIT);
        assertThat(r.events().get(1).occurredAt().toEpochSecond(java.time.ZoneOffset.UTC)).isEqualTo(start + 100);
        assertThat(r.events().get(0).description()).isEqualTo("荷物受付");

        TrackingResult done = adapter().track("CM-" + (start - 10_000) + "-100-0002", false);
        assertThat(done.events()).extracting(TrackingEvent::status).last().isEqualTo(DeliveryStatus.DELIVERED);
        assertThat(done.events()).hasSize(5);
    }

    @Test
    @DisplayName("등록 전 송장(-18019902): 그 자리에서 register 를 부르고 '아직 없음' — 요청에 17token 머리 · 택배사 키")
    void registersUnregisteredNumber() throws Exception {
        TrackingResult r = adapter().track("CMU-0001", false);

        assertThat(r.status()).isEqualTo(TrackingResult.Status.NOT_FOUND);
        JsonNode requests = om.readTree(send(HttpRequest.newBuilder(URI.create(base() + "/__admin/requests")).GET().build()).body())
                .path("requests");
        assertThat(requests).hasSize(2);
        // 기록은 최근 것이 앞
        // [JA] 記録は新しいものが先
        assertThat(requests.get(1).path("request").path("url").asString("")).isEqualTo("/track/v2.4/gettrackinfo");
        assertThat(requests.get(0).path("request").path("url").asString("")).isEqualTo("/track/v2.4/register");
        assertThat(requests.get(0).path("request").path("headers").path("17token").asString("")).isEqualTo("test-key");
        JsonNode body = om.readTree(requests.get(0).path("request").path("body").asString(""));
        assertThat(body.get(0).path("number").asString("")).isEqualTo("CMU-0001");
        assertThat(body.get(0).path("carrier").asInt(0)).isEqualTo(100062);
    }

    @Test
    @DisplayName("🔴 송장 여럿을 한 요청에: 진행 · 등록 전 · 모르는 송장이 섞여도 번호마다 맞는 결과, 조회 1번 + 등록 1번(등록 전 것만) — 폴러 천장(docs/108 §8-3-3)")
    void batchesManyNumbersPerRequest() throws Exception {
        long start = Instant.now().getEpochSecond() - 250;
        java.util.List<String> numbers = new java.util.ArrayList<>();
        for (int i = 0; i < 38; i++) {
            numbers.add("CM-" + start + "-100-B" + i);
        }
        numbers.add("CMU-B1");
        numbers.add("ZZ999");

        java.util.Map<String, TrackingResult> r = adapter().trackAll(numbers, false);

        assertThat(r).hasSize(40);
        for (int i = 0; i < 38; i++) {
            assertThat(r.get("CM-" + start + "-100-B" + i).events()).extracting(TrackingEvent::status)
                    .containsExactly(DeliveryStatus.INFO_RECEIVED, DeliveryStatus.PICKED_UP, DeliveryStatus.IN_TRANSIT);
        }
        assertThat(r.get("CMU-B1").status()).isEqualTo(TrackingResult.Status.NOT_FOUND);
        assertThat(r.get("ZZ999").status()).isEqualTo(TrackingResult.Status.NOT_FOUND);

        JsonNode requests = om.readTree(send(HttpRequest.newBuilder(URI.create(base() + "/__admin/requests")).GET().build()).body())
                .path("requests");
        assertThat(requests).as("조회 한 번(40개) + 등록 한 번").hasSize(2);
        assertThat(om.readTree(requests.get(1).path("request").path("body").asString(""))).hasSize(40);
        JsonNode reg = om.readTree(requests.get(0).path("request").path("body").asString(""));
        assertThat(requests.get(0).path("request").path("url").asString("")).isEqualTo("/track/v2.4/register");
        assertThat(reg).hasSize(1);
        assertThat(reg.get(0).path("number").asString("")).isEqualTo("CMU-B1");
    }

    @Test
    @DisplayName("모르는 송장(이벤트 없음)은 '아직 없음'")
    void unknownNumberIsNotFound() {
        assertThat(adapter().track("ZZ123456789JP", false).status()).isEqualTo(TrackingResult.Status.NOT_FOUND);
    }

    @Test
    @DisplayName("키를 안 보내면 모의 서버도 401 — 어댑터는 영구 실패(키 · IP 허용 확인)")
    void unauthorizedIsPermanent() throws Exception {
        // 어댑터는 키가 비면 아예 부르지 않는다 — 401 경로는 머리 없는 요청으로 모의 서버를 확인하고, 틀린 키 401 은 더한 매핑으로
        // [JA] アダプターはキーが空なら呼びもしない — 401 経路はヘッダなしのリクエストでモックサーバーを確認し、誤ったキーの 401 は追加マッピングで
        HttpResponse<String> raw = send(HttpRequest.newBuilder(URI.create(base() + "/track/v2.4/gettrackinfo"))
                .POST(HttpRequest.BodyPublishers.ofString("[]")).build());
        assertThat(raw.statusCode()).isEqualTo(401);

        stub("{\"priority\":1,\"request\":{\"method\":\"POST\",\"url\":\"/track/v2.4/gettrackinfo\",\"headers\":{\"17token\":{\"equalTo\":\"bad\"}}},"
                + "\"response\":{\"status\":401}}");
        TrackingResult r = adapter("bad", Duration.ofSeconds(5)).track("CM-1-100-x", false);
        assertThat(r.status()).isEqualTo(TrackingResult.Status.PERMANENT);
    }

    @Test
    @DisplayName("429 · 5xx · 응답 상한을 넘는 지연은 다시 시도할 일(RETRYABLE)")
    void throttlingAndOutagesAreRetryable() throws Exception {
        stub("{\"priority\":1,\"request\":{\"method\":\"POST\",\"url\":\"/track/v2.4/gettrackinfo\",\"bodyPatterns\":[{\"contains\":\"R429\"}]},"
                + "\"response\":{\"status\":429}}");
        stub("{\"priority\":1,\"request\":{\"method\":\"POST\",\"url\":\"/track/v2.4/gettrackinfo\",\"bodyPatterns\":[{\"contains\":\"R503\"}]},"
                + "\"response\":{\"status\":503}}");
        assertThat(adapter().track("CM-1-100-R429", false).status()).isEqualTo(TrackingResult.Status.RETRYABLE);
        assertThat(adapter().track("CM-1-100-R503", false).status()).isEqualTo(TrackingResult.Status.RETRYABLE);

        // ops/53 carriermock on slow 의 실패 흉내 매핑 그대로(끝자리 0 ~ 2 는 0.5 ~ 6초) — 읽기 상한 0.3초면 시간 초과
        // [JA] ops/53 carriermock on slow の失敗模倣マッピングそのまま(末尾 0 ~ 2 は 0.5 ~ 6 秒) — 読み取り上限 0.3 秒ならタイムアウト
        stub(Files.readString(root().resolve("ops/carrier-mock/faults/gettrackinfo-slow.json")));
        long start = Instant.now().getEpochSecond();
        TrackingResult slow = adapter("test-key", Duration.ofMillis(300)).track("CM-" + start + "-100-x0", false);
        assertThat(slow.status()).isEqualTo(TrackingResult.Status.RETRYABLE);
        // 끝자리 5 는 실패 흉내 밖 — 그대로 빠르다
        // [JA] 末尾 5 は失敗模倣の外 — そのまま速い
        assertThat(adapter("test-key", Duration.ofMillis(3000)).track("CM-" + start + "-100-x5", false).isOk()).isTrue();
    }

    @Test
    @DisplayName("거절 코드: 형식 오류(-18010012)는 영구, 택배사 쪽 시간 초과(-18019815)는 다시 시도")
    void rejectionCodes() throws Exception {
        stub(rejectStub("BADFMT", -18010012));
        stub(rejectStub("CARRTO", -18019815));
        assertThat(adapter().track("BADFMT", false).status()).isEqualTo(TrackingResult.Status.PERMANENT);
        assertThat(adapter().track("CARRTO", false).status()).isEqualTo(TrackingResult.Status.RETRYABLE);
    }

    private static String rejectStub(String number, int code) {
        return "{\"priority\":1,\"request\":{\"method\":\"POST\",\"url\":\"/track/v2.4/gettrackinfo\",\"bodyPatterns\":[{\"contains\":\"" + number + "\"}]},"
                + "\"response\":{\"status\":200,\"headers\":{\"Content-Type\":\"application/json\"},\"body\":\"{\\\"code\\\":0,\\\"data\\\":{\\\"accepted\\\":[],"
                + "\\\"rejected\\\":[{\\\"number\\\":\\\"" + number + "\\\",\\\"carrier\\\":100062,\\\"error\\\":{\\\"code\\\":" + code + ",\\\"message\\\":\\\"x\\\"}}]}}\"}}";
    }

    private void stub(String json) throws Exception {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(base() + "/__admin/mappings"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
