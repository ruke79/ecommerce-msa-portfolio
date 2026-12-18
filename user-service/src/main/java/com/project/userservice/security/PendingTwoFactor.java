package com.project.userservice.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import lombok.extern.slf4j.Slf4j;

/**
 * 2단계 인증 <b>대기</b> 토큰 — 첫 단계(비밀번호·소셜)는 통과했고 코드 확인이 남은 상태.
 *
 * <h3>🔴 왜 따로 두는가 — 대기 토큰이 액세스 토큰으로 쓰이면 안 된다</h3>
 *
 * <p>비밀번호 · 소셜 두 경로 모두 2FA 계정에는 액세스 토큰 · REFRESH 쿠키 대신 이 대기 토큰만 준다. 대기 토큰이
 * 액세스 토큰과 <b>같은 키로 서명한 보통 JWT</b>({@code uid} 포함)라면, 게이트웨이는 서명과 {@code uid} 만 보므로
 * 그 값을 Bearer 로 보내 2FA 를 건너뛸 수 있다.
 *
 * <p>그래서 대기 토큰은 <b>액세스 토큰 키에서 파생한 별도 키</b>로 서명한다. 게이트웨이·chat·user-service
 * 필터 등 액세스 토큰을 검증하는 모든 곳이 <b>아무것도 고치지 않고</b> 이 토큰을 서명 불일치로 거부한다.
 * {@code uid} 클레임도 넣지 않는다(이중 잠금).
 *
 * <h3>시도 횟수 · 1회용</h3>
 *
 * <p>6자리 TOTP 는 100만 가지다. 횟수 제한이 없으면 5분 안에 훑을 수 있다. 토큰마다 시도를
 * {@value #MAX_ATTEMPTS} 번까지 세고 넘으면 그 토큰을 태운다 — 처음(비밀번호)부터 다시 해야 하고, 거기에는
 * 로그인 잠금(docs/27)이 걸려 있다. 성공하면 곧바로 태워 같은 토큰으로 세션을 두 번 받지 못하게 한다.
 *
 * <p>{@link #reserveAttempt} 가 <b>검증 전에</b> Lua 한 번(증가 + 첫 시도면 TTL)으로 센다 — LoginAttemptService · CurrentPasswordGuard · TotpReplayGuard 와 같은 모양.
 * 읽고 → 검증하고 → 틀리면 더하면 동시에 보낸 코드가 모두 "아직 0번" 을 읽고, {@code INCR} 와 {@code expire} 를 따로 부르면
 * 그 사이에 끊길 때 TTL 없는 키가 남아 2FA 가 영영 막힌다.
 *
 * <p>[JA] 2 段階認証の<b>待機</b>トークン — 第 1 段階(パスワード · ソーシャル)は通過し、コード確認が残っている状態。
 * <b>🔴 なぜ分けるか — 待機トークンがアクセストークンとして使われてはならない。</b>パスワード · ソーシャルの両経路とも、
 * 2FA アカウントにはアクセストークン · REFRESH クッキーの代わりにこの待機トークンだけを渡す。待機トークンがアクセストークンと
 * <b>同じ鍵で署名した普通の JWT</b>({@code uid} 含む)なら、ゲートウェイは署名と {@code uid} しか見ないので Bearer で送って 2FA を飛ばせる。
 * そこで待機トークンは<b>アクセストークンの鍵から派生した別の鍵</b>で署名する。ゲートウェイ · chat · user-service のフィルタなど
 * アクセストークンを検証するすべての場所が<b>何も直さずに</b>このトークンを署名不一致で拒否する。{@code uid} クレームも入れない(二重ロック)。
 * <b>試行回数 · 使い捨て</b>: 6 桁の TOTP は 100 万通り。回数制限がなければ 5 分で総当たりできる。トークンごとに試行を
 * {@value #MAX_ATTEMPTS} 回まで数え、超えたらそのトークンを焼く — 最初(パスワード)からやり直しになり、そこにはログインロック
 * (docs/27)がかかっている。成功したらすぐ焼いて同じトークンで二度セッションを取れないようにする。
 * {@link #reserveAttempt} が<b>検証前に</b> Lua 一回(増加 + 初回なら TTL)で数える — LoginAttemptService · CurrentPasswordGuard · TotpReplayGuard と同じ形。
 * 読む → 検証する → 間違えたら足す、だと同時に送ったコードが皆「まだ 0 回」を読み、{@code INCR} と {@code expire} を別々に呼ぶと
 * その間に切れたとき TTL のないキーが残り 2FA が永久に塞がる。
 */
@Slf4j
@Component
public class PendingTwoFactor {

    /** 쿠키 이름 — 소셜 경로(OAuth2SuccessHandler)와 비밀번호 경로(AuthLoginFilter)가 같이 쓴다. */
    // [JA] Cookie 名 — ソーシャル経路(OAuth2SuccessHandler)とパスワード経路(AuthLoginFilter)が共用する。
    public static final String COOKIE = "PENDING_2FA";
    public static final long TTL_MS = 5 * 60 * 1000L;
    static final int MAX_ATTEMPTS = 5;
    static final String PURPOSE = "2fa_pending";
    private static final String KEY_PREFIX = "2fa:pending:";

    /** 이번 시도를 세고(첫 시도면 토큰 수명만큼 TTL) 지금까지의 수를 돌려준다 — 읽기 · 증가 · 만료가 한 덩어리다. */
    // [JA] 今回の試行を数え(初回ならトークンの寿命だけ TTL)これまでの数を返す — 読み取り・増加・期限が一塊である。
    private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then
              redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return n
            """, Long.class);

    private final SecretKey key;
    private final StringRedisTemplate redis;

    public PendingTwoFactor(@Value("${spring.app.jwtSecret}") String jwtSecret, StringRedisTemplate redis) {
        this.key = derive(jwtSecret);
        this.redis = redis;
    }

    /** 액세스 토큰 키에서 용도가 다른 키를 파생한다 — 같은 비밀 하나로 운영하되 서로 섞이지 않는다. */
    // [JA] アクセストークンの鍵から用途の異なる鍵を派生する — 同じ秘密一つで運用しつつ互いに混ざらない。
    private static SecretKey derive(String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return new SecretKeySpec(mac.doFinal(PURPOSE.getBytes(StandardCharsets.UTF_8)), "HmacSHA256");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("2FA 대기 토큰 키를 만들지 못했다", e);
        }
    }

    /** 대기 토큰을 만든다. 세션을 등록하지 않는다 — 아직 로그인한 것이 아니다. */
    // [JA] 待機トークンを作る。セッションは登録しない — まだログインしたわけではない。
    public String issue(Long userId) {
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .id(UUID.randomUUID().toString())
                .claim("purpose", PURPOSE)
                .issuedAt(new Date(now))
                .expiration(new Date(now + TTL_MS))
                .signWith(key)
                .compact();
    }

    /**
     * 이번 시도의 결과 — 누구인지와, 이 토큰으로 <b>더</b> 시도할 수 있는지.
     *
     * <p>[JA] 今回の試行の結果 — 誰なのかと、このトークンでさらに試行できるか。
     *
     *
     * @param userId         대기 중인 사용자
     *     [JA] 待機中のユーザー
     * @param moreAfterThis  이번이 마지막 시도가 아니면 true(틀렸을 때의 안내 문구가 갈린다)
     *     [JA] 今回が最後の試行でなければ true(間違えたときの案内文言が分かれる)
     */
    public record Attempt(long userId, boolean moreAfterThis) {
    }

    /**
     * 코드를 <b>검증하기 전에</b> 부른다 — 이번 시도를 토큰의 몫에서 먼저 센다(Lua 한 번).
     *
     * <p>비어 있으면 그 토큰으로는 더 할 수 없다: 서명 · 만료 · 용도가 맞지 않거나, 이미 탔거나
     * ({@link #consume}), 시도를 {@value #MAX_ATTEMPTS} 번 다 썼다. 맞았으면 {@link #consume} 으로 태운다.
     *
     * <p>읽고-검증하고-더하는 순서면 동시에 보낸 코드가 모두 "아직 0번" 을 읽고 전부 검증된다.
     */
    // [JA] 検証の前に呼ぶ — 今回の試行を先に数える(Lua 一回)。空なら、そのトークンではもう試せない。
    public Optional<Attempt> reserveAttempt(String token) {
        Claims claims = parse(token);
        if (claims == null) {
            return Optional.empty();
        }
        long userId;
        try {
            userId = Long.parseLong(claims.getSubject());
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        Long n = redis.execute(RESERVE, List.of(KEY_PREFIX + claims.getId()), String.valueOf(TTL_MS));
        if (n == null || n > MAX_ATTEMPTS) {
            return Optional.empty();
        }
        return Optional.of(new Attempt(userId, n < MAX_ATTEMPTS));
    }

    /** 통과했다(또는 더 받지 않는다) — 같은 토큰을 다시 쓰지 못하게 태운다: 다음 {@link #reserveAttempt} 는 한도를 넘는다. */
    // [JA] 通過した(またはもう受け付けない) — 同じトークンを再び使えないよう焼く: 次の {@link #reserveAttempt} は上限を超える。
    public void consume(String token) {
        Claims claims = parse(token);
        if (claims != null) {
            redis.opsForValue().set(KEY_PREFIX + claims.getId(), String.valueOf(MAX_ATTEMPTS),
                    Duration.ofMillis(TTL_MS));
        }
    }

    /**
     * 이 대기 토큰의 주인 — 시도를 세지 않고 본다(로그인 화면이 "어떤 수단을 보여 줄까" 를 묻는다). 이미 탔거나 시도를 다 쓴 토큰은 비어 있다.
     * [JA] この待機トークンの持ち主 — 試行を数えずに見る(ログイン画面がどの手段を見せるかを聞く)。燃えた · 使い切ったトークンは空。
     */
    public Optional<Long> peekUserId(String token) {
        Claims claims = parse(token);
        if (claims == null) {
            return Optional.empty();
        }
        String used = redis.opsForValue().get(KEY_PREFIX + claims.getId());
        if (used != null && Long.parseLong(used) >= MAX_ATTEMPTS) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(claims.getSubject()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** 대기 토큰 하나로 SMS 를 보낼 수 있는 횟수 — 재전송 두 번까지. 비밀번호를 아는 사람이 문자를 쏟아내지 못하게(요금은 우리가 낸다). */
    // [JA] 待機トークン一つで SMS を送れる回数 — 再送 2 回まで。パスワードを知る人が SMS を大量に送れないように(料金はこちらが払う)。
    static final int MAX_SMS_SENDS = 3;
    private static final String SMS_KEY_PREFIX = "2fa:pending-sms:";

    /**
     * SMS 발송 한 번을 이 대기 토큰의 몫에서 센다 — 넘었으면 false. 번호 · 계정 · 전체 한도는 notification 이 따로 센다(docs/57 §10).
     * [JA] SMS 送信一回をこの待機トークンの枠で数える — 超えたら false。番号 · アカウント · 全体の上限は notification が別に数える。
     */
    public boolean reserveSmsSend(String token) {
        Claims claims = parse(token);
        if (claims == null) {
            return false;
        }
        Long n = redis.execute(RESERVE, List.of(SMS_KEY_PREFIX + claims.getId()), String.valueOf(TTL_MS));
        return n != null && n <= MAX_SMS_SENDS;
    }

    private Claims parse(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
            return PURPOSE.equals(claims.get("purpose")) && claims.getId() != null ? claims : null;
        } catch (JwtException | IllegalArgumentException e) {
            // 만료·위조·형식 오류를 구분해 알려주지 않는다 — 어차피 처음부터 다시 하면 된다.
            // [JA] 期限切れ・偽造・形式エラーを区別して知らせない — どのみち最初からやり直せばよい。
            return null;
        }
    }
}
