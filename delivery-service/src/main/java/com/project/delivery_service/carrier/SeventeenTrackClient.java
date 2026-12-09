package com.project.delivery_service.carrier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.delivery_service.domain.DeliveryStatus;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 17TRACK 추적 API(v2.4) 클라이언트 — 택배사 여럿을 한 계약 · 한 키로 묻는다(docs/108 §8-1).
 *
 * <p>왜 17TRACK 인가: 일본 택배사(야마토 · 사가와 · 일본우편)는 공개 추적 API 가 없거나 법인 계약이 먼저다. 17TRACK 은 그들을 한 형식으로
 * 묶어 준다 — 택배사마다 어댑터를 따로 쓰지 않고 택배사 코드 → 17TRACK 숫자 키만 둔다({@link SeventeenTrackCarrierAdapter}).
 *
 * <p>지키는 것:
 * <ul>
 *   <li><b>먼저 등록</b> — 등록 안 된 송장의 조회는 거절(-18019902)이다. 거절을 받으면 그 자리에서 등록하고 '아직 없음' 으로 돌아간다 —
 *       다음 주기부터 정보가 온다. 송장 등록 순간에 부르지 않는 이유: 송장 등록은 관리자 요청의 트랜잭션 안이라 바깥 HTTP 를 넣지 않는다.</li>
 *   <li><b>초당 3 요청</b>(계정 단위 — 넘으면 429). 파드마다 {@code ratePerSecond} 로 간격을 둔다 — 파드 수 × 값이 3 을 넘지 않게 정한다.
 *       기다릴 수 있는 만큼({@code maxWait})만 기다리고, 그보다 길면 부르지 않고 '다시 시도할 일' 로 돌려준다.</li>
 *   <li><b>실패를 둘로</b> — 429 · 5xx · 시간 초과 · 17TRACK 내부 오류 · 택배사 쪽 오류 · 쿼터는 다시 시도, 키 · 형식 · 택배사 코드 오류는 영구.</li>
 *   <li><b>한 요청에 여러 송장</b>({@link #trackAll}) — 17TRACK 은 한 요청에 송장 최대 40개를 받는다. 초당 상한이 요청 단위라 묶어야 처리량이
 *       오른다 — 🐛 2026-12-07 실습 D: 송장 하나씩 물어 폴러 천장이 분당 약 72건(초당 1.5 × 파드 둘 · 한 바퀴 60초 쉼)이었다(docs/108 §8-3-3).
 *       응답은 송장 번호로 맞춘다(순서를 믿지 않는다) — 요청에 없는 번호는 버리고, 응답에 없는 번호는 다시 시도할 일.</li>
 *   <li>키는 머리 {@code 17token} 에만 — 로그에 남기지 않는다.</li>
 * </ul>
 *
 * <p>[JA] 17TRACK 追跡 API(v2.4)のクライアント。複数の宅配会社を一つの契約 · キーで問い合わせる。未登録の送り状は照会が拒否されるので、拒否を
 * 受けたらその場で登録して「まだない」で返す。アカウント単位で毎秒 3 リクエスト — ポッドごとに間隔を空ける。失敗は再試行可能と恒久に分ける。
 */
@Slf4j
public class SeventeenTrackClient {

    /** 등록 안 된 송장(조회 · 멈춤 · 다시 추적). */
    // [JA] 未登録の送り状(照会 · 停止 · 再追跡)。
    static final int NOT_REGISTERED = -18019902;
    /** 이미 등록된 송장(등록). */
    // [JA] 登録済みの送り状(登録)。
    static final int ALREADY_REGISTERED = -18019901;
    /** 아직 추적 정보 없음. */
    // [JA] まだ追跡情報なし。
    static final int NO_INFO_YET = -18019909;

    /** 17TRACK 이 한 요청에 받는 송장 수 상한. */
    // [JA] 17TRACK が一回のリクエストで受け付ける送り状数の上限。
    public static final int MAX_NUMBERS_PER_REQUEST = 40;

    /** 다시 물으면 지날 수 있는 거절 — 17TRACK 내부 오류 · 택배사 쪽 시간 초과 · 오류 · 하루 상한 · 쿼터. */
    // [JA] 再度問い合わせれば通り得る拒否 — 17TRACK 内部エラー · 宅配業者側のタイムアウト · エラー · 1日上限 · クォータ。
    private static final Set<Integer> RETRYABLE_CODES = Set.of(-18010003, -18019815, -18019816, -18019907, -18019908);

    private final String baseUrl;
    private final String apiKey;
    private final ObjectMapper objectMapper;
    private final HttpClient http;
    private final Duration readTimeout;
    private final long minIntervalNanos;
    private final long maxWaitNanos;
    private final LongSupplier nanoClock;
    private final Sleeper sleeper;
    private final int maxPerRequest;
    private long nextSlot;
    /** synchronized 대신(가상 스레드 — VirtualThreadReadinessTest). 안에서 I/O 는 없다 — 자리만 잡고 기다림은 잠금 밖. */
    // [JA] synchronized の代わり(仮想スレッド — VirtualThreadReadinessTest)。中で I/O はしない — 枠だけ取り、待機はロックの外。
    private final java.util.concurrent.locks.ReentrantLock slotLock = new java.util.concurrent.locks.ReentrantLock();

    /** 시험에서 기다림을 흉내 내려고 뺐다. */
    // [JA] テストで待機を模倣するために切り出した。
    interface Sleeper {
        void sleepNanos(long nanos) throws InterruptedException;
    }

    public SeventeenTrackClient(String baseUrl, String apiKey, double ratePerSecond, Duration maxWait,
                                Duration connectTimeout, Duration readTimeout, ObjectMapper objectMapper) {
        this(baseUrl, apiKey, ratePerSecond, maxWait, connectTimeout, readTimeout, objectMapper, MAX_NUMBERS_PER_REQUEST);
    }

    /** @param maxPerRequest 한 요청의 송장 수(1 ~ {@value #MAX_NUMBERS_PER_REQUEST}) */
    // [JA] @param maxPerRequest 一回のリクエストの送り状数(1 ~ {@value #MAX_NUMBERS_PER_REQUEST})
    public SeventeenTrackClient(String baseUrl, String apiKey, double ratePerSecond, Duration maxWait,
                                Duration connectTimeout, Duration readTimeout, ObjectMapper objectMapper, int maxPerRequest) {
        this(baseUrl, apiKey, ratePerSecond, maxWait, connectTimeout, readTimeout, objectMapper, maxPerRequest,
                System::nanoTime, nanos -> Thread.sleep(nanos / 1_000_000, (int) (nanos % 1_000_000)));
    }

    SeventeenTrackClient(String baseUrl, String apiKey, double ratePerSecond, Duration maxWait,
                         Duration connectTimeout, Duration readTimeout, ObjectMapper objectMapper,
                         LongSupplier nanoClock, Sleeper sleeper) {
        this(baseUrl, apiKey, ratePerSecond, maxWait, connectTimeout, readTimeout, objectMapper, MAX_NUMBERS_PER_REQUEST,
                nanoClock, sleeper);
    }

    SeventeenTrackClient(String baseUrl, String apiKey, double ratePerSecond, Duration maxWait,
                         Duration connectTimeout, Duration readTimeout, ObjectMapper objectMapper, int maxPerRequest,
                         LongSupplier nanoClock, Sleeper sleeper) {
        if (!(ratePerSecond > 0)) {
            throw new IllegalArgumentException("17TRACK 초당 요청 수는 0 보다 커야 한다: " + ratePerSecond);
        }
        if (maxPerRequest < 1 || maxPerRequest > MAX_NUMBERS_PER_REQUEST) {
            throw new IllegalArgumentException("17TRACK 한 요청의 송장 수는 1 ~ " + MAX_NUMBERS_PER_REQUEST + ": " + maxPerRequest);
        }
        this.maxPerRequest = maxPerRequest;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.objectMapper = objectMapper;
        this.readTimeout = readTimeout;
        this.minIntervalNanos = (long) (1_000_000_000L / ratePerSecond);
        this.maxWaitNanos = maxWait.toNanos();
        this.nanoClock = nanoClock;
        this.sleeper = sleeper;
        this.nextSlot = nanoClock.getAsLong();
        // HTTP/1.1 고정 — 실습 모의 서버는 평문 http 라 기본(HTTP/2)이면 요청마다 h2c 올림을 시도한다(시험에서 401 응답이 'EOF' 로 끊겼다).
        // 초당 3 요청에는 keep-alive 하나면 된다. [JA] HTTP/1.1 固定 — 平文のモックで h2c アップグレードが応答を切った。
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connectTimeout).build();
    }

    public boolean hasKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    public int maxPerRequest() {
        return maxPerRequest;
    }

    /**
     * 푸시(웹훅) 서명 확인 — 17TRACK 은 머리 {@code sign} 에 SHA-256(본문 + "/" + 키) 의 16진수를 싣는다(docs/108 §8-3 ②). 본문은 받은
     * 그대로의 바이트(문자열) — 다시 직렬화하면 공백 · 순서가 달라져 맞지 않는다. 키가 없으면 늘 거짓, 비교는 시간 일정.
     *
     * <p>[JA] プッシュ(Webhook)の署名確認 — ヘッダ sign = SHA-256(本文 + "/" + キー) の 16 進。本文は受け取ったまま。キーがなければ常に偽。
     */
    public boolean signatureMatches(String body, String sign) {
        if (!hasKey() || body == null || sign == null || sign.isBlank()) {
            return false;
        }
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((body + "/" + apiKey).getBytes(StandardCharsets.UTF_8));
            byte[] expected = java.util.HexFormat.of().formatHex(digest).getBytes(StandardCharsets.US_ASCII);
            byte[] given = sign.trim().toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
            return java.security.MessageDigest.isEqual(expected, given);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 송장 하나의 이력. 등록 전이면 등록하고 '아직 없음'. */
    // [JA] 送り状一件の履歴。登録前なら登録して「まだない」。
    public TrackingResult track(String trackingNumber, int carrierKey) {
        return trackAll(List.of(trackingNumber), carrierKey).get(trackingNumber);
    }

    /**
     * 송장 여럿의 이력 — {@link #maxPerRequest} 개씩 묶어 묻는다. 등록 전인 것은 묶음째 등록하고 '아직 없음'.
     * 돌려주는 표에는 요청한 번호가 모두 있다.
     *
     * <p>[JA] 複数の送り状の履歴 — maxPerRequest 件ずつまとめて問い合わせる。未登録はまとめて登録し「まだない」。返す表には依頼した番号がすべてある。
     */
    public Map<String, TrackingResult> trackAll(List<String> trackingNumbers, int carrierKey) {
        Map<String, TrackingResult> out = new LinkedHashMap<>();
        List<String> numbers = trackingNumbers.stream().distinct().toList();
        if (!hasKey()) {
            // 조용히 빈 결과를 주지 않는다 — 그러면 '왜 갱신이 안 되지' 가 된다(우체국 어댑터와 같다).
            // [JA] 黙って空の結果を返さない — そうすると「なぜ更新されないのか」になる(郵便局アダプターと同じ)。
            numbers.forEach(n -> out.put(n, TrackingResult.permanent("17TRACK API 키가 설정되지 않았습니다 (DELIVERY_17TRACK_API_KEY)")));
            return out;
        }
        for (int from = 0; from < numbers.size(); from += maxPerRequest) {
            trackChunk(numbers.subList(from, Math.min(numbers.size(), from + maxPerRequest)), carrierKey, out);
        }
        return out;
    }

    private void trackChunk(List<String> numbers, int carrierKey, Map<String, TrackingResult> out) {
        Call info = post("/gettrackinfo", numbers, carrierKey);
        if (info.failure() != null) {
            numbers.forEach(n -> out.put(n, info.failure()));
            return;
        }
        Map<String, JsonNode> accepted = byNumber(info.body().path("data").path("accepted"));
        Map<String, JsonNode> rejected = byNumber(info.body().path("data").path("rejected"));
        List<String> toRegister = new ArrayList<>();
        for (String n : numbers) {
            JsonNode a = accepted.get(n);
            if (a != null) {
                out.put(n, parseTrackInfo(a.path("track_info")));
                continue;
            }
            JsonNode r = rejected.get(n);
            if (r == null) {
                out.put(n, missing("조회", accepted, rejected, info.body()));
                continue;
            }
            int code = r.path("error").path("code").asInt(0);
            if (code == NOT_REGISTERED) {
                toRegister.add(n);
            } else if (code == NO_INFO_YET) {
                out.put(n, TrackingResult.notFound());
            } else {
                out.put(n, rejection("조회", code, r, info.body()));
            }
        }
        if (!toRegister.isEmpty()) {
            register(toRegister, carrierKey, out);
        }
    }

    private void register(List<String> numbers, int carrierKey, Map<String, TrackingResult> out) {
        Call reg = post("/register", numbers, carrierKey);
        if (reg.failure() != null) {
            numbers.forEach(n -> out.put(n, reg.failure()));
            return;
        }
        Map<String, JsonNode> accepted = byNumber(reg.body().path("data").path("accepted"));
        Map<String, JsonNode> rejected = byNumber(reg.body().path("data").path("rejected"));
        int registered = 0;
        for (String n : numbers) {
            if (accepted.containsKey(n)) {
                registered++;
                out.put(n, TrackingResult.notFound());
                continue;
            }
            JsonNode r = rejected.get(n);
            int code = r == null ? 0 : r.path("error").path("code").asInt(0);
            if (r == null) {
                out.put(n, missing("등록", accepted, rejected, reg.body()));
            } else if (code == ALREADY_REGISTERED) {
                out.put(n, TrackingResult.notFound());
            } else {
                out.put(n, rejection("등록", code, r, reg.body()));
            }
        }
        if (registered > 0) {
            log.info("17TRACK 에 송장 등록: carrier={} {}건 — 다음 조회부터 이력이 온다", carrierKey, registered);
        }
    }

    /**
     * 응답에 그 번호가 없다. accepted · rejected 가 모두 비었으면 요청 형식 오류(data.errors)라 예전처럼 판정하고, 다른 번호는 왔는데 이것만
     * 없으면 다시 시도할 일이다.
     * [JA] 応答にその番号がない。accepted · rejected がどちらも空ならリクエスト形式エラー(data.errors)なので従来どおり判定し、他の番号は来たのにこれだけないなら再試行対象だ。
     */
    private TrackingResult missing(String what, Map<String, JsonNode> accepted, Map<String, JsonNode> rejected, JsonNode body) {
        if (accepted.isEmpty() && rejected.isEmpty()) {
            return rejection(what, 0, null, body);
        }
        return TrackingResult.retryable("17TRACK " + what + " 응답에 이 송장이 없음");
    }

    /** 응답 배열을 송장 번호로 — 순서를 믿지 않는다. 요청에 없는 번호(빈 번호 포함)는 찾을 일이 없어 그대로 남겨도 된다. */
    // [JA] 応答配列を送り状番号で — 順序を信用しない。リクエストにない番号(空の番号を含む)は探されることがないのでそのまま残してよい。
    private static Map<String, JsonNode> byNumber(JsonNode array) {
        Map<String, JsonNode> map = new HashMap<>();
        for (JsonNode item : iterable(array)) {
            String number = text(item, "number");
            if (number != null && !number.isEmpty()) {
                map.putIfAbsent(number, item);
            }
        }
        return map;
    }

    private TrackingResult rejection(String what, int code, JsonNode rejected, JsonNode body) {
        if (rejected == null) {
            // accepted · rejected 모두 없으면 요청 형식 오류(data.errors)다 — 다시 보내도 같다.
            // [JA] accepted · rejected がどちらもなければリクエスト形式エラー(data.errors)だ — 再送しても同じ。
            JsonNode err = first(body.path("data").path("errors"));
            int errCode = err == null ? body.path("code").asInt(0) : err.path("code").asInt(0);
            return RETRYABLE_CODES.contains(errCode)
                    ? TrackingResult.retryable("17TRACK " + what + " 오류 " + errCode)
                    : TrackingResult.permanent("17TRACK " + what + " 요청 거절 " + errCode);
        }
        String message = rejected.path("error").path("message").asText("");
        return RETRYABLE_CODES.contains(code)
                ? TrackingResult.retryable("17TRACK " + what + " 거절 " + code + " " + message)
                : TrackingResult.permanent("17TRACK " + what + " 거절 " + code + " " + message);
    }

    private record Call(JsonNode body, TrackingResult failure) {}

    private Call post(String path, List<String> trackingNumbers, int carrierKey) {
        if (!acquire()) {
            return new Call(null, TrackingResult.retryable("17TRACK 초당 상한 — 이번 주기에는 부르지 않음"));
        }
        try {
            String json = objectMapper.writeValueAsString(
                    trackingNumbers.stream().map(n -> Map.of("number", n, "carrier", carrierKey)).toList());
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + path))
                            .timeout(readTimeout)
                            .header("17token", apiKey)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status == 429 || status >= 500) {
                return new Call(null, TrackingResult.retryable("17TRACK HTTP " + status));
            }
            if (status == 401 || status == 403) {
                return new Call(null, TrackingResult.permanent("17TRACK 인증 실패 (HTTP " + status + ") — 키 · IP 허용 목록을 확인하세요"));
            }
            if (status != 200) {
                return new Call(null, TrackingResult.permanent("17TRACK HTTP " + status));
            }
            return new Call(objectMapper.readTree(response.body()), null);
        } catch (java.net.http.HttpTimeoutException e) {
            return new Call(null, TrackingResult.retryable("17TRACK timeout"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Call(null, TrackingResult.retryable("interrupted"));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // 200 인데 JSON 이 아니다 — 앞단(프록시 · 점검 화면)일 수 있어 다시 시도로 둔다.
            // [JA] 200 なのに JSON ではない — 前段(プロキシ · メンテナンス画面)の可能性があるので再試行にする。
            return new Call(null, TrackingResult.retryable("17TRACK 응답이 JSON 이 아님"));
        } catch (Exception e) {
            log.warn("17TRACK 호출 실패: {} {}", path, e.toString());
            return new Call(null, TrackingResult.retryable(e.getClass().getSimpleName()));
        }
    }

    /** 다음 자리까지 기다린다. 기다림이 상한을 넘으면 부르지 않는다. */
    // [JA] 次の枠まで待つ。待機が上限を超えるなら呼ばない。
    boolean acquire() {
        long wait;
        slotLock.lock();
        try {
            long now = nanoClock.getAsLong();
            long slot = Math.max(now, nextSlot);
            wait = slot - now;
            if (wait > maxWaitNanos) {
                return false;
            }
            nextSlot = slot + minIntervalNanos;
        } finally {
            slotLock.unlock();
        }
        if (wait > 0) {
            try {
                sleeper.sleepNanos(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * track_info → 표준 이벤트. 택배사(providers)가 여럿이면(국제 배송 — 출발국 · 도착국) 모두 모아 시각 순으로.
     *
     * <p>[JA] track_info → 標準イベント。プロバイダが複数(国際配送)なら全部集めて時刻順に。
     */
    public TrackingResult parseTrackInfo(JsonNode trackInfo) {
        if (trackInfo == null || trackInfo.isMissingNode() || trackInfo.isNull()) {
            return TrackingResult.notFound();
        }
        List<TrackingEvent> events = new ArrayList<>();
        for (JsonNode provider : iterable(trackInfo.path("tracking").path("providers"))) {
            for (JsonNode event : iterable(provider.path("events"))) {
                LocalDateTime at = eventTime(event);
                String subStatus = text(event, "sub_status");
                String stage = text(event, "stage");
                if (at == null) {
                    log.debug("시각이 없어 건너뛴 17TRACK 이벤트: {}", event);
                    continue;
                }
                String raw = subStatus != null ? subStatus : stage;
                events.add(new TrackingEvent(mapStatus(subStatus, stage), at,
                        text(event, "location"), text(event, "description"), raw, event.toString()));
            }
        }
        if (events.isEmpty()) {
            return TrackingResult.notFound();
        }
        events.sort(Comparator.comparing(TrackingEvent::occurredAt));
        return TrackingResult.ok(events, estimatedDelivery(trackInfo));
    }

    /**
     * 17TRACK 하위 상태 → 표준 상태. 없으면 단계(stage)로, 그것도 모르면 IN_TRANSIT(우체국 어댑터와 같은 이유 — 모르는 값을 EXCEPTION 으로 두면
     * 문구 하나에 정상 배송이 모두 '문제 있음' 이 된다).
     *
     * <p>판단: 보관 중 받으러 오기(AvailableForPickup — 편의점 · 영업소 보관)는 IN_TRANSIT 로 둔다 — 표준 상태에 '받으러 오기' 가 없고,
     * ATTEMPT_FAILED · OUT_FOR_DELIVERY 는 손님 알림 문구('배달 실패' · '배달 출발')가 틀린다. 택배사 문구는 이벤트 설명으로 그대로 보인다.
     * 추적 만료(Expired — 오래 갱신 없음)는 EXCEPTION — 사람이 볼 일이다.
     * <p>[JA] 17TRACK のサブ状態 → 標準状態。なければ段階(stage)で、それも不明なら IN_TRANSIT(郵便局アダプターと同じ理由 — 未知の値を EXCEPTION にすると文言一つで正常配送がすべて「問題あり」になる)。
     * <p>[JA] 判断: 保管中の受け取り(AvailableForPickup — コンビニ · 営業所保管)は IN_TRANSIT にする — 標準状態に「受け取り」がなく、ATTEMPT_FAILED · OUT_FOR_DELIVERY は客への通知文言(「配達失敗」 · 「配達出発」)が誤る。宅配業者の文言はイベント説明としてそのまま見える。追跡期限切れ(Expired — 長く更新なし)は EXCEPTION — 人が見るべきことだ。
     */
    static DeliveryStatus mapStatus(String subStatus, String stage) {
        String s = subStatus != null ? subStatus : (stage != null ? stage : "");
        if (s.startsWith("InfoReceived")) return DeliveryStatus.INFO_RECEIVED;
        if (s.equals("InTransit_PickedUp") || s.equals("PickedUp")) return DeliveryStatus.PICKED_UP;
        if (s.equals("InTransit_CustomsProcessing") || s.equals("InTransit_CustomsRequiringInformation")) return DeliveryStatus.CUSTOMS_HOLD;
        if (s.equals("InTransit_CustomsReleased")) return DeliveryStatus.CUSTOMS_CLEARED;
        if (s.startsWith("OutForDelivery")) return DeliveryStatus.OUT_FOR_DELIVERY;
        if (s.startsWith("DeliveryFailure")) return DeliveryStatus.ATTEMPT_FAILED;
        if (s.startsWith("Delivered")) return DeliveryStatus.DELIVERED;
        if (s.equals("Exception_Returned") || s.equals("Returned")) return DeliveryStatus.RETURNED;
        if (s.startsWith("Exception") || s.startsWith("Expired")) return DeliveryStatus.EXCEPTION;
        if (!s.startsWith("InTransit") && !s.startsWith("AvailableForPickup")
                && !s.equals("Departure") && !s.equals("Arrival") && !s.equals("Returning")) {
            log.info("매핑되지 않은 17TRACK 상태: '{}' — IN_TRANSIT 으로 처리", s);
        }
        return DeliveryStatus.IN_TRANSIT;
    }

    /** time_iso(오프셋 있음)를 UTC 로, 없으면 time_utc. 둘 다 없으면 null — 타임라인에 놓을 수 없다. */
    // [JA] time_iso(オフセットあり)を UTC に、なければ time_utc。どちらもなければ null — タイムラインに置けない。
    static LocalDateTime eventTime(JsonNode event) {
        for (String field : List.of("time_iso", "time_utc")) {
            String value = text(event, field);
            if (value == null || value.isBlank()) {
                continue;
            }
            try {
                return OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
            } catch (DateTimeParseException e) {
                try {
                    return LocalDateTime.parse(value);
                } catch (DateTimeParseException ignored) {
                    // 다음 필드로
                    // [JA] 次のフィールドへ
                }
            }
        }
        return null;
    }

    private static LocalDateTime estimatedDelivery(JsonNode trackInfo) {
        String to = text(trackInfo.path("time_metrics").path("estimated_delivery_date"), "to");
        if (to == null || to.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(to).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        } catch (DateTimeParseException e) {
            try {
                return LocalDate.parse(to.length() >= 10 ? to.substring(0, 10) : to).atStartOfDay();
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
    }

    private static JsonNode first(JsonNode array) {
        return array != null && array.isArray() && !array.isEmpty() ? array.get(0) : null;
    }

    private static Iterable<JsonNode> iterable(JsonNode array) {
        return array != null && array.isArray() ? array : List.of();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }
}
