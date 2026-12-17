package com.project.notification_service.sms;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.i18n.phonenumbers.NumberParseException;
import com.google.i18n.phonenumbers.PhoneNumberUtil;
import com.google.i18n.phonenumbers.Phonenumber.PhoneNumber;

import lombok.extern.slf4j.Slf4j;

/**
 * 솔라피(SOLAPI · 옛 CoolSMS, 누리고) 발송기 — REST v4 {@code POST /messages/v4/send-many/fast}.
 *
 * <p><b>왜 {@link HttpSmsSender} 로 안 되나(docs/24 §9 ①).</b> 솔라피는 고정 토큰이 아니라
 * <b>요청마다 서명</b>한다: {@code Authorization: HMAC-SHA256 apiKey=…, date=…, salt=…, signature=…},
 * signature = hex(HMAC-SHA256(key = API Secret, data = date + salt)). 본문도 평평하지 않다
 * ({@code {"messages":[{"to","from","text","country","type"}]}}). 설정만으로는 표현할 수 없다.
 * 서명 · 경로 · 본문 모양은 공식 SDK(npm {@code solapi} 6.1.0 의 {@code getAuthInfo} ·
 * {@code MessageService.send})와 같게 맞췄다 — 개발자 문서 사이트는 작업 환경에서 열리지 않았다.
 *
 * <p><b>한국 · 해외.</b>
 * <ul>
 *   <li>한국(+82): {@code to} 는 국내 표기 숫자({@code 01012345678}), {@code country} 없음(기본 82),
 *       {@code type} 없음 — 솔라피가 길이로 SMS · LMS 를 고른다.</li>
 *   <li>해외(일본 +81 등): {@code country} 에 국가 번호(숫자만), {@code type=SMS} 고정 — 해외는
 *       LMS · MMS 를 받지 않는다. 본문은 한 건(UCS-2 70자)으로 자른다. {@code to} 의 모양은
 *       {@link IntlNumberFormat} — ⚠️ 실제 일본 번호 한 건으로 확인하기 전까지는 확정이 아니다
 *       (docs/24 §9-1). 해외 발송은 솔라피 콘솔에서 국가별 권한 승인이 먼저다.</li>
 * </ul>
 *
 * <p><b>응답.</b> {@link HttpSmsSender} 와 같은 구분 — 2xx 접수 · 429 · 5xx · 타임아웃 재시도 · 그 밖의 4xx 영구.
 * 다만 솔라피는 2xx 안에서도 접수 실패를 {@code failedMessageList} 로 돌려준다(발신번호 미등록 · 잔액 부족 ·
 * 수신 거부 등) — 이것은 다시 보내도 같으므로 <b>영구 실패</b>다. 2xx 만 보고 '보냈다' 로 적으면
 * 아무것도 안 나갔는데 성공으로 남는다.
 *
 * <p>[JA] SOLAPI 送信器。リクエストごとの HMAC-SHA256 署名とネストした本文が必要で、汎用 HttpSmsSender では表せない。
 * 2xx でも failedMessageList があれば受付失敗(恒久)。海外は country + type=SMS、日本の番号形式は実機で要確認。
 */
@Slf4j
public class SolapiSmsSender implements SmsSender {

    /** 해외 번호의 {@code to} 모양. 국내 표기(앞 0 포함)인지, 국가 번호 뒤에 붙는 부분(앞 0 없음)인지. */
    // [JA] 海外番号の {@code to} の形。国内表記(先頭 0 含む)か、国番号の後ろに続く部分(先頭 0 なし)か。
    public enum IntlNumberFormat {
        /** 국가 번호 뒤의 번호 — {@code +819012345678} → {@code 9012345678}. E.164 에서 국가 번호를 뗀 것. */
        // [JA] 国番号の後ろの番号 — {@code +819012345678} → {@code 9012345678}。E.164 から国番号を除いたもの。
        SIGNIFICANT,
        /** 그 나라 국내 표기 — {@code +819012345678} → {@code 09012345678}. */
        // [JA] その国の国内表記 — {@code +819012345678} → {@code 09012345678}。
        NATIONAL;

        public static IntlNumberFormat parse(String value) {
            if (value == null || value.isBlank()) {
                return SIGNIFICANT;
            }
            return switch (value.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "significant" -> SIGNIFICANT;
                case "national" -> NATIONAL;
                default -> throw new IllegalArgumentException(
                        "notification.sms.solapi.intl-to-format 는 significant 또는 national: " + value);
            };
        }
    }

    public record SolapiConfig(
            String baseUrl,
            String apiKey,
            String apiSecret,
            String from,
            IntlNumberFormat intlNumberFormat,
            Duration timeout) {

        /** 키 · 비밀이 로그 · 예외 메시지로 새지 않게 — record 의 기본 toString 은 모든 필드를 찍는다. */
        // [JA] キー · シークレットがログ · 例外メッセージに漏れないように — record の既定 toString は全フィールドを出力する。
        @Override
        public String toString() {
            return "SolapiConfig[baseUrl=" + baseUrl + ", from=" + from
                    + ", intlNumberFormat=" + intlNumberFormat + ", timeout=" + timeout + "]";
        }
    }

    static final String SEND_PATH = "/messages/v4/send-many/fast";
    private static final String KOREA_DIAL_CODE = "82";
    private static final String SALT_CHARS = "1234567890abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final int SALT_LENGTH = 32;
    /** 공급자 메시지에 섞여 올 수 있는 전화번호를 로그에서 가린다. */
    // [JA] プロバイダーのメッセージに混ざりうる電話番号をログで伏せる。
    private static final Pattern DIGIT_RUN = Pattern.compile("\\d{7,}");
    /**
     * 공급자 메시지의 IP 를 가린다 — 해외 IP 차단(403 OverseasAccessBlocked)은 우리 운영 공인 IP 를
     * 메시지에 그대로 싣는다(docs/24 §9-1). 공용 마스커는 IP 를 일부러 가리지 않으므로 여기서 가린다.
     * [JA] プロバイダのメッセージ中の IP を隠す — 海外 IP 遮断(403)は運用の公開 IP をそのまま載せる。共通マスカーは IP を隠さない。
     */
    private static final Pattern IPV4 = Pattern.compile("(?<![\\d.])(?:\\d{1,3}\\.){3}\\d{1,3}(?![\\d.])");
    /** IPv6(축약 :: 포함) — 시각 꼴(12:34:56)도 걸리지만 공급자 오류 문구에서는 가려도 해가 없다. */
    // [JA] IPv6(省略形 :: を含む) — 時刻の形(12:34:56)にもかかるが、プロバイダのエラー文言では隠しても害はない。
    private static final Pattern IPV6 = Pattern.compile(
            "(?i)(?<![0-9a-z:])(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{1,4}(?![0-9a-z:])");
    private static final PhoneNumberUtil UTIL = PhoneNumberUtil.getInstance();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SolapiConfig config;
    private final HttpClient client;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final Supplier<String> saltSupplier;

    public SolapiSmsSender(SolapiConfig config, ObjectMapper objectMapper) {
        this(config, objectMapper, Clock.systemUTC(), SolapiSmsSender::randomSalt);
    }

    SolapiSmsSender(SolapiConfig config, ObjectMapper objectMapper, Clock clock, Supplier<String> saltSupplier) {
        this.config = config;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.saltSupplier = saltSupplier;
        this.client = HttpClient.newBuilder()
                .connectTimeout(config.timeout())
                .build();
    }

    @Override
    public SmsResult send(String e164, String message) {
        Map<String, Object> item;
        try {
            item = messageItem(e164, message);
        } catch (IllegalArgumentException e) {
            // 번호를 읽지 못하면 몇 번을 다시 해도 같다.
            // [JA] 番号を読めなければ何度やり直しても同じ。
            log.error("[SMS:permanent] to={} provider=solapi 번호 변환 실패", PhoneNumbers.mask(e164));
            return SmsResult.permanent("수신 번호 변환 실패");
        }

        String body;
        String authorization;
        try {
            body = objectMapper.writeValueAsString(Map.of("messages", List.of(item)));
            authorization = authorization(OffsetDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS)
                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), saltSupplier.get());
        } catch (Exception e) {
            return SmsResult.permanent("요청 생성 실패: " + e.getClass().getSimpleName());
        }

        HttpRequest request = HttpRequest.newBuilder(URI.create(trimSlash(config.baseUrl()) + SEND_PATH))
                .timeout(config.timeout())
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", authorization)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        try {
            HttpResponse<String> response =
                    client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return interpret(e164, response.statusCode(), response.body());

        } catch (java.net.http.HttpTimeoutException e) {
            // ⚠️ 타임아웃은 '안 갔다' 가 아니라 '모른다' — HttpSmsSender 와 같다(상위가 알림당 시도 횟수를 관리한다).
            // [JA] ⚠️ タイムアウトは「送られなかった」ではなく「分からない」 — HttpSmsSender と同じ(上位が通知ごとの試行回数を管理する)。
            log.warn("[SMS:timeout] to={} provider=solapi — 접수 여부 불명", PhoneNumbers.mask(e164));
            return SmsResult.retryable("timeout");

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SmsResult.retryable("interrupted");

        } catch (Exception e) {
            log.warn("[SMS:error] to={} provider=solapi {}", PhoneNumbers.mask(e164), e.getClass().getSimpleName());
            return SmsResult.retryable(e.getClass().getSimpleName());
        }
    }

    private SmsResult interpret(String e164, int status, String responseBody) {
        if (status >= 200 && status < 300) {
            JsonNode root = readTree(responseBody);
            JsonNode failed = root.path("failedMessageList");
            if (failed.isArray() && !failed.isEmpty()) {
                // 접수 단계에서 걸러진 것 — 발신번호 미등록 · 잔액 부족 · 해외 권한 없음 등. 다시 보내도 같다.
                // [JA] 受付段階で弾かれたもの — 発信番号未登録 · 残高不足 · 海外権限なしなど。再送しても同じ。
                JsonNode first = failed.get(0);
                String detail = "solapi " + first.path("statusCode").asText("?") + " "
                        + scrub(first.path("statusMessage").asText(""));
                log.error("[SMS:permanent] to={} provider=solapi status={} {}", PhoneNumbers.mask(e164), status, detail);
                return SmsResult.permanent(detail);
            }
            String id = firstText(root.path("messageList").path(0).path("messageId"),
                    root.path("groupInfo").path("groupId"));
            log.info("[SMS:sent] to={} provider=solapi status={}", PhoneNumbers.mask(e164), status);
            return SmsResult.sent(id);
        }

        JsonNode error = readTree(responseBody);
        String detail = "HTTP " + status + " " + error.path("errorCode").asText("")
                + " " + scrub(error.path("errorMessage").asText(""));
        if (status == 429 || status >= 500) {
            log.warn("[SMS:retryable] to={} provider=solapi {}", PhoneNumbers.mask(e164), detail);
            return SmsResult.retryable(detail.trim());
        }
        // 401 · 403(키 · 서명 · 시계 어긋남) · 400(본문) · 잔액 부족 — 사람이 고칠 때까지 같다.
        // [JA] 401 · 403(キー · 署名 · 時計のずれ) · 400(本文) · 残高不足 — 人が直すまで同じ。
        log.error("[SMS:permanent] to={} provider=solapi {}", PhoneNumbers.mask(e164), detail);
        return SmsResult.permanent(detail.trim());
    }

    /** 메시지 한 건. 한국은 국내 표기 · 자동 유형, 해외는 국가 번호 · SMS 고정 · 한 건으로 자르기. */
    // [JA] メッセージ一件。韓国は国内表記 · 自動タイプ、海外は国番号 · SMS 固定 · 一件に切り詰める。
    Map<String, Object> messageItem(String e164, String text) {
        PhoneNumber parsed;
        try {
            parsed = UTIL.parse(e164, null);
        } catch (NumberParseException e) {
            throw new IllegalArgumentException("E.164 가 아니다");
        }
        String dialCode = String.valueOf(parsed.getCountryCode());
        Map<String, Object> item = new LinkedHashMap<>();
        if (KOREA_DIAL_CODE.equals(dialCode)) {
            item.put("to", nationalDigits(parsed));
            item.put("from", digitsOnly(config.from()));
            item.put("text", text);
            return item;
        }
        String to = config.intlNumberFormat() == IntlNumberFormat.NATIONAL
                ? nationalDigits(parsed)
                : UTIL.getNationalSignificantNumber(parsed);
        item.put("to", to);
        item.put("from", digitsOnly(config.from()));
        item.put("text", SmsMessage.truncate(text));
        item.put("country", dialCode);
        item.put("type", "SMS");
        return item;
    }

    /** {@code HMAC-SHA256 apiKey=…, date=…, salt=…, signature=…} — 공식 SDK 의 getAuthInfo 와 같다. */
    // [JA] {@code HMAC-SHA256 apiKey=…, date=…, salt=…, signature=…} — 公式 SDK の getAuthInfo と同じ。
    String authorization(String date, String salt) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(config.apiSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String signature = HexFormat.of().formatHex(mac.doFinal((date + salt).getBytes(StandardCharsets.UTF_8)));
            return "HMAC-SHA256 apiKey=" + config.apiKey() + ", date=" + date + ", salt=" + salt
                    + ", signature=" + signature;
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 서명 실패", e);
        }
    }

    @Override
    public boolean isLive() {
        return true;
    }

    @Override
    public String name() {
        return "solapi";
    }

    static String randomSalt() {
        StringBuilder sb = new StringBuilder(SALT_LENGTH);
        for (int i = 0; i < SALT_LENGTH; i++) {
            sb.append(SALT_CHARS.charAt(RANDOM.nextInt(SALT_CHARS.length())));
        }
        return sb.toString();
    }

    private static String nationalDigits(PhoneNumber parsed) {
        return digitsOnly(UTIL.format(parsed, PhoneNumberUtil.PhoneNumberFormat.NATIONAL));
    }

    private static String digitsOnly(String value) {
        return value == null ? "" : value.replaceAll("[^0-9]", "");
    }

    private JsonNode readTree(String body) {
        try {
            return body == null || body.isBlank() ? objectMapper.missingNode() : objectMapper.readTree(body);
        } catch (Exception e) {
            return objectMapper.missingNode();
        }
    }

    private static String firstText(JsonNode... nodes) {
        for (JsonNode n : nodes) {
            if (n != null && n.isTextual() && !n.asText().isBlank()) {
                return n.asText();
            }
        }
        return null;
    }

    /** 공급자 메시지는 길이를 자르고 IP · 긴 숫자(전화번호일 수 있다)를 가린다. */
    // [JA] プロバイダのメッセージは長さを切り、IP · 長い数字(電話番号の可能性)を隠す。
    static String scrub(String message) {
        if (message == null) {
            return "";
        }
        String masked = IPV4.matcher(message).replaceAll("<ip>");
        masked = IPV6.matcher(masked).replaceAll("<ip>");
        masked = DIGIT_RUN.matcher(masked).replaceAll("***");
        return masked.length() <= 200 ? masked : masked.substring(0, 200) + "…";
    }

    private static String trimSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
