package com.project.notification_service.synthetic;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.common.synthetic.SyntheticJourney;

/**
 * 합성 우편함 — 합성 계정({@code @synthetic.invalid})에 가는 메일을 SMTP 대신 여기에 둔다(docs/133 §5-3).
 * 실행기가 인증 메일의 링크를 읽어 실제 인증 경로를 탄다.
 * [JA] 合成メールボックス — 合成アカウント宛のメールを SMTP の代わりにここへ置く。実行器が認証メールのリンクを読み、本物の認証経路を通る。
 *
 * <p>받는 사람마다 Redis 목록 하나 · 최근 {@value #MAX_MAILS}통 · TTL 1시간 · 제목과 본문의 링크만(본문 전체 · HTML 은 두지 않는다).
 * 링크에는 합성 계정의 인증 토큰이 들어 있다 — 로그 · 지표에 남기지 않는다.
 * [JA] 受信者ごとに Redis のリスト一つ · 最近 20 通 · TTL 1 時間 · 件名と本文のリンクだけ。リンクには合成アカウントの認証トークンが入る — ログ · 指標に残さない。
 *
 * <p>스위치({@code SYNTHETIC_JOURNEY_ENABLED})가 꺼져 있으면 받지도 읽히지도 않는다 — 그때 합성 주소의 메일은 다른 {@code .invalid} 처럼 닫힌다.
 * [JA] スイッチが切れていれば受けも読ませもしない — そのとき合成アドレスのメールは他の .invalid と同じく閉じる。
 */
@Component
public class SyntheticMailbox {

    static final String KEY_PREFIX = "synthetic:mailbox:";
    static final int MAX_MAILS = 20;
    static final Duration TTL = Duration.ofHours(1);

    /** 본문의 링크 — 공백 · 따옴표 · 꺾쇠에서 끊는다. [JA] 本文のリンク — 空白 · 引用符 · 山括弧で切る。 */
    private static final Pattern LINK = Pattern.compile("https?://[^\\s\"'<>]+");

    /** 우편함의 한 통. [JA] メールボックスの一通。 */
    public record Mail(String subject, List<String> links, String receivedAt) {
    }

    private final boolean enabled;
    private final String key;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public SyntheticMailbox(@Value("${SYNTHETIC_JOURNEY_ENABLED:false}") boolean enabled,
            @Value("${SYNTHETIC_JOURNEY_KEY:}") String key,
            StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.enabled = enabled;
        this.key = key == null ? "" : key;
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    /** 꺼진 우편함 — 빈이 없는 곳(단위 시험)의 기본값. [JA] 切れたメールボックス — Bean の無い所の既定値。 */
    public static SyntheticMailbox disabled() {
        return new SyntheticMailbox(false, "", null, null);
    }

    /** 이 주소의 메일을 우편함이 받는가 — 스위치가 켜졌고 합성 도메인일 때만. [JA] このアドレスのメールを受けるか。 */
    public boolean accepts(String to) {
        return enabled && SyntheticJourney.isSyntheticAddress(to);
    }

    /** 실행기의 열쇠가 맞는가. [JA] 実行器のキーが合うか。 */
    public boolean keyMatches(String presentedKey) {
        return SyntheticJourney.keyMatches(enabled, key, presentedKey);
    }

    /**
     * 한 통을 넣는다 — 맨 앞에 넣고 {@value #MAX_MAILS}통만 남기고 TTL 을 다시 건다. Redis 가 실패하면 던진다(부르는 쪽이 재시도).
     * [JA] 一通入れる — 先頭に入れて 20 通だけ残し TTL を掛け直す。Redis が失敗したら投げる(呼ぶ側が再試行)。
     */
    public void deliver(String to, String subject, String text) {
        if (!accepts(to)) {
            throw new IllegalStateException("synthetic mailbox does not accept this address");
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(new Mail(subject, linksIn(text), Instant.now().toString()));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("synthetic mail could not be serialized", e);
        }
        String k = keyOf(to);
        redis.opsForList().leftPush(k, json);
        redis.opsForList().trim(k, 0, MAX_MAILS - 1);
        redis.expire(k, TTL);
    }

    /** 최근 것부터. 없으면 빈 목록. [JA] 新しい順。なければ空。 */
    public List<Mail> read(String to) {
        if (!accepts(to)) {
            return List.of();
        }
        List<String> raw = redis.opsForList().range(keyOf(to), 0, MAX_MAILS - 1);
        List<Mail> mails = new ArrayList<>();
        if (raw == null) {
            return mails;
        }
        for (String r : raw) {
            try {
                mails.add(objectMapper.readValue(r, Mail.class));
            } catch (JsonProcessingException e) {
                // 읽지 못하는 한 통은 건너뛴다 — 다른 메일까지 막지 않는다. [JA] 読めない一通は飛ばす。
            }
        }
        return mails;
    }

    static List<String> linksIn(String text) {
        LinkedHashSet<String> links = new LinkedHashSet<>();
        if (text != null) {
            Matcher m = LINK.matcher(text);
            while (m.find()) {
                links.add(m.group());
            }
        }
        return List.copyOf(links);
    }

    static String keyOf(String to) {
        return KEY_PREFIX + to.trim().toLowerCase(Locale.ROOT);
    }
}
