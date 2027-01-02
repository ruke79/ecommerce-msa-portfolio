package com.project.catalog_service.searchlog;

import com.project.common.security.ClientNetwork;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 검색 기록의 '출처' — 손님 IP 를 주마다 바뀌는 비밀 소금으로 HMAC 한 값(앞 16바이트, 16진 32자).
 *
 * <p>왜 필요한가: 제안 후보는 '서로 다른 출처 N 개 이상' 이 찾은 검색어만이다(docs/103 §3 신뢰 경계). 화면이 만든 세션 id 는
 * 몇 개든 새로 만들 수 있어 출처가 될 수 없다 — 서버가 정하는 값이어야 한다.
 *
 * <p>개인정보: IP 원문은 저장하지도 로그에 찍지도 않는다. 소금은 Redis {@code catalog:search-log:salt:<주의 월요일>} 에
 * 처음 쓴 파드가 정하고(SET NX — 모든 파드가 같은 소금), <b>15일 뒤 사라진다</b> — 그 뒤로는 표에 남은 해시를 다시 IP 로 이을
 * 방법이 없다. 같은 IP 라도 주가 바뀌면 다른 해시다(주를 넘어 한 사람을 잇지 않는다).
 *
 * <p>IP: Cloudflare 가 엣지에서 덮어쓰는 {@code CF-Connecting-IP}(운영 — 손님이 보낸 값은 남지 않는다), 없으면
 * {@code X-Forwarded-For} 첫 항목(실습 · 개발 — 위조할 수 있다), 그것도 없으면 연결 주소. 게이트웨이 유입 제한의 키와 같은 순서다.
 *
 * <p>IPv6 는 앞 64비트만 해시한다({@link ClientNetwork}) — 회선 하나가 그 안의 주소를 마음대로 골라 '서로 다른 출처 N 개' 를 혼자
 * 채울 수 있다(docs/138 §7-1 ②-가). [JA] IPv6 は先頭 64 ビットだけをハッシュする — 一回線が出所 N 件を一人で満たせないように。
 *
 * <p>Redis 에 닿지 못하면 null — 그 검색은 세지 않는다(분석용이라 잃어도 되고, 파드마다 다른 소금으로 세면 출처 수가 부푼다).
 *
 * <p>[JA] 検索ログの「出所」— 客の IP を週ごとに変わる秘密の塩で HMAC した値。IP の原文は保存もログ出力もしない。塩は Redis に
 * 最初に書いた Pod が決め(全 Pod 共通)、15 日で消える — その後は表のハッシュを IP に戻せない。Redis に届かなければ null(数えない)。
 */
@Slf4j
@Component
public class SearchOriginHasher {

    static final String SALT_KEY = "catalog:search-log:salt:";
    static final Duration SALT_TTL = Duration.ofDays(15);
    static final String CF_CONNECTING_IP = "CF-Connecting-IP";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final Map<LocalDate, byte[]> salts = new ConcurrentHashMap<>();

    @Autowired
    public SearchOriginHasher(StringRedisTemplate redis) {
        this(redis, Clock.systemUTC());
    }

    SearchOriginHasher(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    /** 그 시각이 속한 주(UTC 월요일). 집계 표의 {@code week} 열과 같다. [JA] その時刻が属する週(UTC の月曜日)。 */
    public static LocalDate weekOf(Instant at) {
        return LocalDate.ofInstant(at, ZoneOffset.UTC).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    /** 게이트웨이 유입 제한의 키와 같은 순서로 손님 IP 를 고른다. [JA] ゲートウェイの流入制限キーと同じ順で客の IP を選ぶ。 */
    public static String clientIp(HttpServletRequest request) {
        String edge = request.getHeader(CF_CONNECTING_IP);
        if (StringUtils.hasText(edge)) {
            return edge.trim();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (StringUtils.hasText(forwarded)) {
            return forwarded.split(",", 2)[0].trim();
        }
        return request.getRemoteAddr();
    }

    /** 이번 주 소금으로 만든 출처 해시. 소금을 얻지 못하면 null. [JA] 今週の塩による出所ハッシュ。塩が得られなければ null。 */
    public String hash(String clientIp) {
        if (!StringUtils.hasText(clientIp)) {
            return null;
        }
        LocalDate week = weekOf(clock.instant());
        byte[] salt = salts.get(week);
        if (salt == null) {
            salt = loadSalt(week);
            if (salt == null) {
                return null;
            }
            salts.keySet().removeIf(w -> w.isBefore(week));
            salts.put(week, salt);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            byte[] digest = mac.doFinal(ClientNetwork.of(clientIp).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256", e);
        }
    }

    private byte[] loadSalt(LocalDate week) {
        String key = SALT_KEY + week;
        try {
            byte[] fresh = new byte[32];
            RANDOM.nextBytes(fresh);
            String encoded = Base64.getEncoder().encodeToString(fresh);
            Boolean created = redis.opsForValue().setIfAbsent(key, encoded, SALT_TTL);
            String value = Boolean.TRUE.equals(created) ? encoded : redis.opsForValue().get(key);
            return value == null ? null : Base64.getDecoder().decode(value);
        } catch (RuntimeException e) {
            // 값은 찍지 않는다 — 예외 종류만. [JA] 値は出さない — 例外の種類だけ。
            log.warn("검색 기록 출처 소금을 읽지 못했다 — 이번 검색은 세지 않는다: {}", e.getClass().getSimpleName());
            return null;
        }
    }
}
