package com.project.userservice.security.jwt;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;
import java.util.stream.Collectors;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.util.WebUtils;

import com.project.common.constants.TokenStatus;
import com.project.userservice.model.User;
import com.project.userservice.security.RedisSessionManager;
import com.project.userservice.security.service.UserDetailsImpl;

import io.jsonwebtoken.*;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Getter
@Component
public class JwtUtils {
  private static final Logger logger = LoggerFactory.getLogger(JwtUtils.class);

  @Value("${spring.app.jwtSecret}")
  private String jwtSecret;

  /**
   * 서명 키 링(docs/68 §17) — {@code JWT_SIGNING_KEYS}("kid=비밀,...") · {@code JWT_ACTIVE_KID} · {@code JWT_ACCEPT_LEGACY}.
   * 비워 두면 {@code JWT_SECRET_KEY} 하나(kid "legacy")로 서명 · 검증한다. 교체 절차는 ops/46.
   */
  // [JA] 署名鍵リング。空なら JWT_SECRET_KEY 一つ(kid "legacy")で署名・検証する。交換手順は ops/46。
  @Value("${spring.app.jwtSigningKeys:}")
  private String jwtSigningKeys = "";

  @Value("${spring.app.jwtActiveKid:}")
  private String jwtActiveKid = "";

  @Value("${spring.app.jwtAcceptLegacy:true}")
  private boolean jwtAcceptLegacy = true;

  @Value("${spring.app.jwtExpirationMs}")
  private int jwtExpirationMs;

  @Value("${spring.app.jwtRefreshExpirationMs}")
  private int jwtRefreshExpirationMs;

  /**
   * 로그인의 <b>절대 수명</b> — 최초 로그인({@code auth_time})부터 이 시간이 지나면 갱신해도 다시 로그인한다(docs/68 §12).
   * 기본 30일. 리프레시 토큰은 갱신마다 14일씩 늘어나므로, 이것이 없으면 가끔 쓰기만 해도 로그인이 끝나지 않는다.
   * 필드 기본값은 스프링 밖(단위 테스트)에서도 같은 값이 되게 둔다.
   */
  // [JA] ログインの絶対寿命 — 最初のログイン(auth_time)からこの時間が過ぎたら、更新しても再ログイン。既定 30 日。
  @Value("${spring.app.jwtRefreshAbsoluteMs:2592000000}")
  private long jwtRefreshAbsoluteMs = 2_592_000_000L;

  @Value("${spring.app.jwtCookieName}")
  private String jwtCookie;

  @Value("${spring.app.jwtRefreshCookieName}")
  private String jwtRefreshCookie;

  /**
   * ⚠️ 주입받는다 — Redis 를 쓰는 스프링 빈이라 레플리카가 같은 기억을 본다(정적 싱글턴 · 인메모리로 두지 않는다).
   *
   * <p>[JA] ⚠️ インジェクションで受け取る — Redis を使う Spring Bean なのでレプリカが同じ記憶を見る(静的シングルトン · インメモリにしない)。
   */
  private final RedisSessionManager redisSessionMgr;

  public JwtUtils(RedisSessionManager redisSessionMgr) {
    this.redisSessionMgr = redisSessionMgr;
  }

  /** 설정 문자열이 같으면 다시 만들지 않는다(테스트가 값을 바꾸면 그에 맞춰 다시 만든다). */
  // [JA] 設定文字列が同じなら作り直さない(テストが値を変えればそれに合わせて作り直す)。
  private volatile String ringSource;
  private volatile com.project.common.security.JwtKeyRing ring;

  com.project.common.security.JwtKeyRing ring() {
    String source = jwtSecret + "\u0000" + jwtSigningKeys + "\u0000" + jwtActiveKid + "\u0000" + jwtAcceptLegacy;
    if (!source.equals(ringSource)) {
      ring = com.project.common.security.JwtKeyRing.of(jwtSecret, jwtSigningKeys, jwtActiveKid, jwtAcceptLegacy);
      ringSource = source;
    }
    return ring;
  }

  /** 기동할 때 한 번 만들어 본다 — 키 설정이 틀렸으면 틀린 키로 서명하기 전에 뜨지 않는다. */
  // [JA] 起動時に一度作ってみる — 鍵の設定が誤っていれば、誤った鍵で署名する前に起動しない。
  @PostConstruct
  void checkKeyRing() {
    var r = ring();
    // 이름만 남긴다 — 값 · 길이는 남기지 않는다.
    // [JA] 名前だけを残す — 値・長さは残さない。
    log.info("[jwt] 서명 키={} · 아는 키={} · legacy 허용={}", r.activeKid(), r.kids(), r.acceptsLegacy());
  }

  private static SecretKey hmac(byte[] bytes) {
    return new SecretKeySpec(bytes, "HmacSHA256");
  }

  /** 서명 키 — 지금 켜진 kid 의 키. */
  // [JA] 署名鍵 — 今有効な kid の鍵。
  private SecretKey signingKey() {
    return hmac(ring().activeKey());
  }

  /**
   * 검증 키를 토큰 머리의 kid 로 고른다. kid 가 없으면 이 변경 전의 토큰 — legacy 키. 모르는 kid · 은퇴한 legacy 면 거절
   * (UnsupportedJwtException → {@link TokenStatus#UNSUPPORTED}).
   *
   * <p>[JA] 検証鍵をトークンヘッダーの kid で選ぶ。kid がなければこの変更以前のトークン — legacy 鍵。未知の kid・引退した legacy なら
   * 拒否する(UnsupportedJwtException → {@link TokenStatus#UNSUPPORTED})。
   */
  private Locator<Key> keyLocator() {
    return header -> {
      String kid = header instanceof ProtectedHeader ph ? ph.getKeyId() : null;
      return ring().verificationKey(kid).map(b -> (Key) hmac(b))
          .orElseThrow(() -> new UnsupportedJwtException("알 수 없는 서명 키"));
    };
  }

  private String generateSessionId() {
    return UUID.randomUUID().toString();
  }
  
  public void removeSession(String id) {
    redisSessionMgr.removeSession(id);
  }

  public String getJwtFromHeader(HttpServletRequest request) {
    String bearerToken = request.getHeader("Authorization");
    logger.debug("Authorization Header: {}", bearerToken);
    if (bearerToken != null && bearerToken.startsWith("Bearer ")) {
      return bearerToken.substring(7); // Remove Bearer prefix
    }
    return null;
  }

  /**
   * 안정적인 숫자 사용자 id 를 담는 클레임 이름.
   *
   * <p><b>왜 필요한가.</b> 게이트웨이는 이 값을 {@code User-Id} 헤더로 하위 서비스에 넘긴다 — 하위 서비스는 사용자를
   * <b>숫자 id</b> 로 저장하고 그 헤더를 {@code Long} 으로 받는다(subject 의 이메일을 넘기면 타입 변환에 실패해 400).
   *
   * <p>이메일을 식별자로 쓰는 것 자체도 문제다. 이메일은 <b>바뀔 수 있는 값</b>이라 사용자가
   * 이메일을 변경하면 과거 데이터와의 연결이 끊긴다. 소유권 판정의 기준은 불변 id 여야 한다.
   *
   * <p>[JA] 安定した数値のユーザー id を入れるクレーム名。
   *
   * <p><b>なぜ必要か。</b> ゲートウェイはこの値を {@code User-Id} ヘッダーとして下流サービスに渡す — 下流サービスは
   * ユーザーを<b>数値 id</b> で保存し、そのヘッダーを {@code Long} で受ける(subject のメールアドレスを渡すと型変換に失敗し 400)。
   *
   * <p>メールアドレスを識別子として使うこと自体も問題である。メールアドレスは<b>変わり得る値</b>なので、ユーザーが
   * メールアドレスを変更すると過去データとの紐付けが切れる。所有権判定の基準は不変の id でなければならない。
   */
  public static final String UID_CLAIM = "uid";

  /**
   * 🔒 토큰 종류 클레임 — {@code access} · {@code refresh}.
   *
   * <p>둘은 같은 키로 서명되므로 이 클레임으로만 구분된다 — 구분하지 않으면 14일짜리 리프레시 토큰을
   * {@code Authorization: Bearer} 에 넣어 액세스 토큰으로 쓸 수 있고, 로그아웃은 리프레시를 Redis 에서 지울 뿐이라
   * <b>로그아웃한 뒤에도 14일 동안</b> API 를 부를 수 있다(리프레시 쿠키는 경로 {@code /} 라 모든 요청에 실린다).
   *
   * <p>게이트웨이·user-service·chat-service 는 {@code access} 인 토큰만 신원으로 받고, 리프레시 경로는 {@code access} 를
   * 거절한다. 이 클레임이 없는 옛 액세스 토큰은 배포 뒤 한 번 401 을 받는다 — 화면은 401 이면 리프레시로 새 토큰을 받는다.
   * 옛 리프레시 토큰(클레임 없음)은 리프레시 경로에서만 계속 통한다(최대 14일, 그 뒤로 자연히 사라진다).
   *
   * <p>[JA] 🔒 トークン種別クレーム — {@code access} ・ {@code refresh}。
   *
   * <p>両者は同じ鍵で署名されるので、このクレームでだけ区別される — 区別しないと14日有効のリフレッシュトークンを
   * {@code Authorization: Bearer} に入れてアクセストークンとして使え、ログアウトはリフレッシュトークンを Redis から消すだけなので
   * <b>ログアウト後も14日間</b> API を呼べてしまう(リフレッシュ Cookie はパス {@code /} ですべてのリクエストに付く)。
   *
   * <p>ゲートウェイ・user-service・chat-service は {@code access} のトークンだけを身元として受け入れ、リフレッシュ経路は
   * {@code access} を拒否する。このクレームの無い古いアクセストークンはデプロイ後に一度 401 を受ける — 画面は 401 なら
   * リフレッシュで新しいトークンを取得する。古いリフレッシュトークン(クレーム無し)はリフレッシュ経路でのみ引き続き
   * 通用する(最大14日、その後は自然に消える)。
   */
  public static final String TOKEN_TYPE_CLAIM = "tokenType";
  /** 공개 데모 계정 표시(게이트웨이 DemoAccessPolicy 와 같은 이름). [JA] 公開デモアカウントの表示。 */
  public static final String DEMO_CLAIM = "demo";
  /** 매일 합성 고객 여정의 계정 표시(게이트웨이가 {@code User-Synthetic} 로 하위에 넘긴다 — docs/133 §5-1). [JA] 毎日の合成顧客ジャーニーのアカウント表示。 */
  public static final String SYNTHETIC_CLAIM = "synthetic";
  public static final String ACCESS = "access";
  public static final String REFRESH = "refresh";

  /**
   * 이 로그인이 강한 인증(2단계 인증 코드 · 복구 코드 · 패스키)을 거쳤다는 표시 — 리프레시 토큰에 싣고 회전해도 이어진다(docs/141).
   * [JA] このログインが強い認証(2 段階認証 · リカバリーコード · パスキー)を通った印 — リフレッシュトークンに載せ、更新しても引き継ぐ。
   */
  public static final String STRONG_CLAIM = "mfa";

  /** 관리자 역할을 주지 않은 까닭 — 화면이 "2단계 인증으로 다시 로그인" 을 안내한다. [JA] 管理者の役割を与えなかった理由 — 画面が案内に使う。 */
  public static final String ADMIN_BLOCKED_CLAIM = "adminBlocked";
  public static final String TWO_FACTOR_REQUIRED = "two_factor";

  /** 로그인의 근거 — 언제 시작됐고(epoch 초, 모르면 0) 강한 인증을 거쳤나. [JA] ログインの根拠 — いつ始まり、強い認証を通ったか。 */
  public record LoginProof(long authTimeEpochSec, boolean strong) {
    public static LoginProof now(boolean strong) {
      return new LoginProof(System.currentTimeMillis() / 1000, strong);
    }
  }

  /**
   * 관리자는 2단계 인증 · 패스키로 로그인했을 때만 관리자다(docs/141) — 끄는 곳은 부하 시험용 실습뿐, 운영 매니페스트에는 적지 않는다(가드 B-129).
   * [JA] 管理者は 2 段階認証 · パスキーでログインしたときだけ管理者。切るのは負荷試験の実習だけで、本番マニフェストには書かない(ガード B-129)。
   */
  @Value("${auth.admin.require-two-factor:${ADMIN_TWO_FACTOR_REQUIRED:true}}")
  private boolean adminTwoFactorRequired = true;

  @jakarta.annotation.PostConstruct
  void warnIfAdminTwoFactorOff() {
    if (!adminTwoFactorRequired) {
      logger.warn("관리자 2단계 인증 필수가 꺼져 있다(ADMIN_TWO_FACTOR_REQUIRED=false) — 비밀번호만으로 관리자가 된다");
    }
  }

  /**
   * 역할 클레임 — 강한 인증을 거치지 않은 관리자에게는 일반 회원 역할을 준다. 게이트웨이 · 채팅 · 이 서비스가 모두 이 클레임을 보므로
   * 여기 한 곳이면 된다.
   * [JA] 役割クレーム — 強い認証を通っていない管理者には一般会員の役割を与える。ゲートウェイ · チャット · このサービスが皆これを見るのでここ一か所でよい。
   */
  private void applyRole(io.jsonwebtoken.JwtBuilder builder, String role, boolean strong) {
    if (adminTwoFactorRequired && !strong && com.project.common.security.InternalCallGuard.isAdmin(role)) {
      builder.claim("role", com.project.userservice.constants.AppRole.ROLE_USER.name());
      builder.claim(ADMIN_BLOCKED_CLAIM, TWO_FACTOR_REQUIRED);
      return;
    }
    builder.claim("role", role);
  }

  /** 검증된 리프레시 토큰의 로그인 근거 — 표시가 없는 옛 토큰은 약한 로그인이다. [JA] 検証済みリフレッシュトークンのログイン根拠。 */
  public LoginProof getLoginProofFromJwtToken(String refreshToken) {
    boolean strong = Boolean.TRUE.equals(Jwts.parser().keyLocator(keyLocator()).build()
        .parseSignedClaims(refreshToken).getPayload().get(STRONG_CLAIM, Boolean.class));
    return new LoginProof(getAuthTimeFromJwtToken(refreshToken), strong);
  }

  /** 근거 없는 발급(데모 로그인) — 강한 인증도 최근 로그인도 아니다. [JA] 根拠のない発行(デモログイン)。 */
  public String generateTokenFromUser(User user) {
    return generateTokenFromUser(user, new LoginProof(0, false));
  }

  public String generateTokenFromUser(User user, LoginProof proof) {

    String email = user.getEmail();
    String role = user.getRole().getRoleName().name();

    String sessionId = generateSessionId();
    redisSessionMgr.addSession(email, sessionId);

    var builder = Jwts.builder()
        .subject(email)
        .claim(UID_CLAIM, user.getUserId())
        .claim("is2faEnabled", user.isTwoFactorEnabled())
        .claim("sessionId", sessionId)
        .claim(AUTH_TIME_CLAIM, proof.authTimeEpochSec())
        .claim(TOKEN_TYPE_CLAIM, ACCESS);
    applyRole(builder, role, proof.strong());
    // 공개 데모 계정 — 게이트웨이가 이 표시로 계정 · 자격 · 리뷰 쓰기를 막는다(DemoAccessPolicy). 갱신(리프레시)도 이 메서드라 표시가 이어진다.
    // [JA] 公開デモアカウント — ゲートウェイがこの表示で書き込みを止める。更新(リフレッシュ)もこのメソッドなので表示が続く。
    if (user.isDemo()) {
      builder.claim(DEMO_CLAIM, true);
    }
    // 합성 고객 — 게이트웨이가 검증된 이 클레임에서만 User-Synthetic 을 붙인다(합성 결제 · 합성 상품의 근거, docs/133 §5-1).
    // [JA] 合成顧客 — ゲートウェイが検証済みのこのクレームからだけ User-Synthetic を付ける(合成決済 · 合成商品の根拠)。
    if (user.isSynthetic()) {
      builder.claim(SYNTHETIC_CLAIM, true);
    }
    return builder
        .issuedAt(new Date(System.currentTimeMillis()))
        .expiration(new Date(System.currentTimeMillis() + jwtExpirationMs))
        .header().keyId(ring().activeKid()).and()
        .signWith(signingKey())
        .compact();
  }

  /**
   * 리프레시 토큰의 <b>묶음(family)</b> 클레임 — 한 번의 로그인에서 갱신으로 이어진 토큰들이 같은 값을 갖는다(docs/68).
   * 이미 갱신에 쓴 토큰이 다시 오면(재사용) 이 묶음 전체를 끊는다. 이 클레임이 없는 토큰은 회전 이전에 발급된 것이다.
   */
  // [JA] リフレッシュトークンの「ファミリー」クレーム — 一度のログインから更新でつながったトークンが同じ値を持つ。
  //      更新に使用済みのトークンが再び来たら(再利用)、このファミリー全体を切る。
  public static final String FAMILY_CLAIM = "fam";

  /**
   * 리프레시 토큰의 "최초 로그인 시각"(epoch 초, OIDC 의 {@code auth_time} 과 같은 뜻) — 회전해도 그대로 이어진다.
   * 절대 수명(30일)을 이것으로 잰다(docs/68 §12).
   */
  // [JA] リフレッシュトークンの「最初のログイン時刻」(epoch 秒)。ローテーションしてもそのまま引き継ぐ。絶対寿命をこれで測る。
  public static final String AUTH_TIME_CLAIM = com.project.common.security.AdminLogin.CLAIM;

  /** 새 로그인 — 새 묶음으로 발급한다. */
  // [JA] 新しいログイン — 新しいファミリーで発行する。
  public String generateRefreshTokenFromUser(User user) {
    return generateRefreshToken(user, java.util.UUID.randomUUID().toString());
  }

  /** 새 로그인의 첫 토큰 — 최초 로그인 시각은 지금. */
  // [JA] 新しいログインの最初のトークン — 最初のログイン時刻は現在。
  public String generateRefreshToken(User user, String familyId) {
    return generateRefreshToken(user, familyId, System.currentTimeMillis() / 1000);
  }

  /**
   * 갱신 — 같은 묶음으로, 새 세션 id 로, <b>최초 로그인 시각을 이어받아</b> 발급한다.
   *
   * <p>만료 = min(지금 + 리프레시 수명(14일), 최초 로그인 + 절대 수명(30일)). 절대 수명이 가까우면 14일보다 짧아진다.
   */
  // [JA] 更新 — 同じファミリー、新しいセッション id、最初のログイン時刻を引き継いで発行。期限 = min(今 + 14 日, 最初のログイン + 30 日)。
  public String generateRefreshToken(User user, String familyId, long authTimeEpochSec) {
    return generateRefreshToken(user, familyId, new LoginProof(authTimeEpochSec, false));
  }

  public String generateRefreshToken(User user, String familyId, LoginProof proof) {

    String email = user.getEmail();
    String role = user.getRole().getRoleName().name();

    String sessionId = generateSessionId();
    long now = System.currentTimeMillis();
    long expiresAt = Math.min(now + jwtRefreshExpirationMs, proof.authTimeEpochSec() * 1000 + jwtRefreshAbsoluteMs);

    return Jwts.builder()
        .subject(email)
        .claim(UID_CLAIM, user.getUserId())
        .claim("role", role)
        .claim("is2faEnabled", user.isTwoFactorEnabled())
        .claim("sessionId", sessionId)
        .claim(FAMILY_CLAIM, familyId)
        .claim(AUTH_TIME_CLAIM, proof.authTimeEpochSec())
        .claim(STRONG_CLAIM, proof.strong())
        .claim(TOKEN_TYPE_CLAIM, REFRESH)
        .issuedAt(new Date(now))
        .expiration(new Date(expiresAt))
        .header().keyId(ring().activeKid()).and()
        .signWith(signingKey())
        .compact();
  }

  /**
   * @deprecated {@code uid} 클레임이 없는 토큰을 만든다. 게이트웨이가 안정적인 숫자
   *             사용자 id 를 하위 서비스로 넘기지 못하므로 새 코드에서는 쓰지 말 것.
   *             {@link #generateToken(Long, String, String, boolean, long)} 을 쓴다.
   *             [JA] {@code uid} クレームの無いトークンを作る。ゲートウェイが安定した数値のユーザー id を
   *             下流サービスに渡せないため、新しいコードでは使わないこと。
   *             {@link #generateToken(Long, String, String, boolean, long)} を使う。
   */
  @Deprecated
  public String generateToken(String id, String role, boolean isTwoFactorEnabled, long expirationMs) {
    return generateToken(null, id, role, isTwoFactorEnabled, expirationMs);
  }

  public String generateToken(Long userId, String email, String role,
                              boolean isTwoFactorEnabled, long expirationMs) {

    String sessionId = generateSessionId();
    redisSessionMgr.addSession(email, sessionId);

    var builder = Jwts.builder()
        .subject(email)
        .claim("is2faEnabled", isTwoFactorEnabled)
        .claim("sessionId", sessionId)
        .claim(AUTH_TIME_CLAIM, System.currentTimeMillis() / 1000)
        .claim(TOKEN_TYPE_CLAIM, ACCESS);
    applyRole(builder, role, false);   // 2단계 인증을 거치지 않은 로그인만 이 길로 온다 ／ [JA] 2 段階認証を通らないログインだけがここを通る

    if (userId != null) {
      builder.claim(UID_CLAIM, userId);
    }

    return builder
        .issuedAt(new Date(System.currentTimeMillis()))
        .expiration(new Date(System.currentTimeMillis() + expirationMs))
        .header().keyId(ring().activeKid()).and()
        .signWith(signingKey())
        .compact();
  }

  /** @deprecated {@code uid} 클레임이 없다. {@link #generateToken(Long, String, String, boolean, boolean, boolean)} 을 쓴다. */
  // [JA] @deprecated {@code uid} クレームが無い。{@link #generateToken(Long, String, String, boolean, boolean, boolean)} を使う。
  @Deprecated
  public String generateToken(String id, String role, boolean isTwoFactorEnabled) {
    return generateToken(null, id, role, isTwoFactorEnabled, false, false);
  }

  /**
   * 비밀번호 로그인의 액세스 토큰 — 표시({@code demo} · {@code synthetic})는 {@link #generateTokenFromUser} 와 같아야 한다.
   * 🐛 2026-12-29 실습: 이 길만 표시를 빠뜨려, 합성 손님이 로그인하면 보통 손님이 되고 합성 상품을 담지 못했다(갱신한 토큰에는 있었다).
   * [JA] パスワードログインのアクセストークン — 印は generateTokenFromUser と同じでなければならない。以前はこの経路だけ印が抜け、
   *      合成顧客がログインすると普通の顧客になり、合成商品をカートに入れられなかった。
   */
  public String generateToken(Long userId, String email, String role, boolean isTwoFactorEnabled,
                              boolean demo, boolean synthetic) {

    String sessionId = generateSessionId();
    redisSessionMgr.addSession(email, sessionId);

    var builder = Jwts.builder()
        .subject(email)
        .claim("is2faEnabled", isTwoFactorEnabled)
        .claim("sessionId", sessionId)
        .claim(AUTH_TIME_CLAIM, System.currentTimeMillis() / 1000)
        .claim(TOKEN_TYPE_CLAIM, ACCESS);
    applyRole(builder, role, false);   // 2단계 인증을 거치지 않은 로그인만 이 길로 온다 ／ [JA] 2 段階認証を通らないログインだけがここを通る

    if (userId != null) {
      builder.claim(UID_CLAIM, userId);
    }
    if (demo) {
      builder.claim(DEMO_CLAIM, true);
    }
    if (synthetic) {
      builder.claim(SYNTHETIC_CLAIM, true);
    }

    return builder
        .issuedAt(new Date(System.currentTimeMillis()))
        .expiration(new Date(System.currentTimeMillis() + jwtExpirationMs))
        .header().keyId(ring().activeKid()).and()
        .signWith(signingKey())
        .compact();
  }

  /**
   * 검증된 토큰의 subject(이메일).
   *
   * <p>만료면 던진다 — 만료된 토큰의 subject 를 돌려주면 그것만 부르는 곳이 만료된 액세스 토큰을 유효로 취급한다. 부르는 쪽은
   * 모두 먼저 {@link #validateJwtToken} 을 거친다.
   *
   * <p>[JA] 検証済みトークンの subject(メールアドレス)。
   *
   * <p>期限切れなら例外を投げる — 期限切れトークンの subject を返すと、これだけを呼ぶ所が期限切れのアクセストークンを有効と扱う。
   * 呼び出し側はすべて先に {@link #validateJwtToken} を通る。
   */
  public String getIdFromJwtToken(String token) {
    return Jwts.parser()
        .keyLocator(keyLocator())
        .build().parseSignedClaims(token)
        .getPayload().getSubject();
  }

  /** 서명·만료가 유효하고 종류가 {@code access} 인가. 클레임이 없는 옛 토큰은 아니다. */
  // [JA] 署名・有効期限が有効で、種別が {@code access} か。クレームの無い古いトークンは該当しない。
  public boolean isAccessToken(String token) {
    try {
      return ACCESS.equals(Jwts.parser().keyLocator(keyLocator()).build()
          .parseSignedClaims(token).getPayload().get(TOKEN_TYPE_CLAIM, String.class));
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** 리프레시 경로가 받아도 되는 토큰인가 — {@code refresh}, 또는 클레임이 없는 옛 리프레시. 액세스 토큰은 아니다. */
  // [JA] リフレッシュ経路が受け入れてよいトークンか — {@code refresh}、またはクレームの無い古いリフレッシュトークン。
  //      アクセストークンは該当しない。
  public boolean isRefreshTokenType(String token) {
    try {
      String type = Jwts.parser().keyLocator(keyLocator()).build()
          .parseSignedClaims(token).getPayload().get(TOKEN_TYPE_CLAIM, String.class);
      return type == null || REFRESH.equals(type);
    } catch (RuntimeException e) {
      return false;
    }
  }

  public String getRoleFromJwtToken(String token) {

    return Jwts.parser().keyLocator(keyLocator()).build()
        .parseSignedClaims(token).getPayload().get("role", String.class);
  }

  public String getSessionIdFromJwtToken(String token) {

    return Jwts.parser().keyLocator(keyLocator()).build()
        .parseSignedClaims(token).getPayload().get("sessionId", String.class);
  }

  /** 최초 로그인 시각(epoch 초). 이 클레임 이전에 발급된 토큰이면 발급 시각으로 대신한다 — 그 토큰부터 30일. */
  // [JA] 最初のログイン時刻(epoch 秒)。このクレーム以前に発行されたトークンなら発行時刻で代える。
  public long getAuthTimeFromJwtToken(String token) {
    var claims = Jwts.parser().keyLocator(keyLocator()).build().parseSignedClaims(token).getPayload();
    Object v = claims.get(AUTH_TIME_CLAIM);
    if (v instanceof Number n) {
      return n.longValue();
    }
    return claims.getIssuedAt() != null ? claims.getIssuedAt().getTime() / 1000 : System.currentTimeMillis() / 1000;
  }

  /** 액세스 토큰의 로그인 시각 — 클레임이 없거나 읽지 못하면 빈 값(발급 시각으로 대신하지 않는다: 갱신한 토큰이 '방금 로그인' 이 된다). */
  // [JA] アクセストークンのログイン時刻 — クレームがない · 読めないなら空(発行時刻で代えない: 更新したトークンが「今ログインした」になる)。
  public java.util.OptionalLong getLoginAtFromAccessToken(String token) {
    try {
      return Jwts.parser().keyLocator(keyLocator()).build().parseSignedClaims(token).getPayload()
          .get(AUTH_TIME_CLAIM) instanceof Number n ? java.util.OptionalLong.of(n.longValue()) : java.util.OptionalLong.empty();
    } catch (RuntimeException e) {
      return java.util.OptionalLong.empty();
    }
  }

  /** 최초 로그인부터 절대 수명이 지났는가. */
  // [JA] 最初のログインから絶対寿命が過ぎたか。
  public boolean isPastAbsoluteLifetime(long authTimeEpochSec) {
    return System.currentTimeMillis() >= authTimeEpochSec * 1000 + jwtRefreshAbsoluteMs;
  }

  /** 토큰의 남은 수명 — 쿠키 Max-Age 를 토큰과 같이 끝나게. 이미 지났으면 0. */
  // [JA] トークンの残り寿命 — Cookie の Max-Age をトークンと同時に終わらせる。すでに過ぎていれば 0。
  public java.time.Duration remainingLifetime(String token) {
    Date exp;
    try {
      exp = Jwts.parser().keyLocator(keyLocator()).build().parseSignedClaims(token).getPayload().getExpiration();
    } catch (io.jsonwebtoken.ExpiredJwtException e) {
      return java.time.Duration.ZERO;
    }
    long ms = exp == null ? 0 : exp.getTime() - System.currentTimeMillis();
    return java.time.Duration.ofMillis(Math.max(0, ms));
  }

  /** 리프레시 토큰의 묶음 id — 회전 이전에 발급된 토큰이면 null. */
  // [JA] リフレッシュトークンのファミリー id — ローテーション導入前に発行されたトークンなら null。
  public String getFamilyIdFromJwtToken(String token) {
    return Jwts.parser().keyLocator(keyLocator()).build()
        .parseSignedClaims(token).getPayload().get(FAMILY_CLAIM, String.class);
  }

  /**
   * 토큰이 발급된 시각.
   *
   * <p>비밀번호를 바꾼 시각과 견주어 <b>그보다 먼저 발급된 리프레시 토큰을 거절</b>하는 데
   * 쓴다. 리프레시 토큰은 Redis 에 sessionId 로만 저장돼 "이 사용자의 모든 세션" 을 뒤집어
   * 찾을 수 없고, {@code RedisSessionManager} 도 사용자마다 마지막 세션 하나만 기억해 모든 세션을
   * 열거할 수 없다 — 발급 시각으로 거르면 DB 한 곳만 보면 된다.
   *
   * <p>[JA] トークンが発行された時刻。
   *
   * <p>パスワードを変更した時刻と比べ、<b>それより前に発行されたリフレッシュトークンを拒否</b>するのに
   * 使う。リフレッシュトークンは Redis に sessionId でしか保存されておらず「このユーザーの全セッション」を逆引きで
   * 探せないうえ、{@code RedisSessionManager} も利用者ごとに最後のセッション一つしか覚えず全セッションを
   * 列挙できない(当初はインメモリ HashMap、今は Redis)— 発行時刻でふるい分ければ DB 一か所だけを見ればよい。
   *
   * @return 발급 시각. {@code iat} 가 없는 토큰이면 null
   *         [JA] 発行時刻。{@code iat} の無いトークンなら null
   */
  public Date getIssuedAtFromJwtToken(String token) {
    return Jwts.parser().keyLocator(keyLocator()).build()
        .parseSignedClaims(token).getPayload().getIssuedAt();
  }

  /** 긴 연결(SSE)이 필요한 클레임을 한 번에 — 서명 · 만료를 확인한다(docs/68 §9). */
  // [JA] 長い接続(SSE)に必要なクレームを一度に — 署名・期限を確認する(docs/68 §9)。
  public record LiveClaims(Long userId, long issuedAtEpochSec, long expiresAtEpochMs) {
  }

  public LiveClaims liveClaimsOf(String token) {
    var claims = Jwts.parser().keyLocator(keyLocator()).build().parseSignedClaims(token).getPayload();
    Number uid = claims.get(UID_CLAIM, Number.class);
    Date iat = claims.getIssuedAt();
    return new LiveClaims(uid == null ? null : uid.longValue(),
        iat == null ? 0 : iat.getTime() / 1000,
        claims.getExpiration().getTime());
  }

  public Boolean isJwtTokenExpired(String token) {
    return Jwts.parser()
        .keyLocator(keyLocator())
        .build().parseSignedClaims(token)
        .getPayload().getExpiration().before(new Date());
  }

  public Long getValidExpiration(String token) {

    Date now = new Date();

    return Jwts.parser()
        .keyLocator(keyLocator())
        .build().parseSignedClaims(token)
        .getPayload().getExpiration().getTime() - now.getTime();
  }

  public boolean isRequestAuthorized(String token) {
    try {

      Claims claims = Jwts.parser()
          .keyLocator(keyLocator())
          .build().parseSignedClaims(token)
          .getPayload();

      String userId = claims.getSubject();
      String sessionId = (String) claims.get("sessionId");

      return redisSessionMgr.isSessionActive(userId, sessionId);

    } catch (Exception e) {
      return false;
    }
  }

  public TokenStatus validateJwtToken(String authToken) {
    try {
      Jwts.parser().keyLocator(keyLocator())
          .build().parseSignedClaims(authToken);
      return TokenStatus.VALID;
    } catch (MalformedJwtException e) {
      logger.error("Invalid JWT token: {}", e.getMessage());
      return TokenStatus.INVALID;
    } catch (ExpiredJwtException e) {
      logger.error("JWT token is expired: {}", e.getMessage());
      return TokenStatus.EXPIRED;
    } catch (UnsupportedJwtException e) {
      logger.error("JWT token is unsupported: {}", e.getMessage());
      return TokenStatus.UNSUPPORTED;
    } catch (IllegalArgumentException e) {
      logger.error("JWT claims string is empty: {}", e.getMessage());
      return TokenStatus.ILLEGAL_ARGS;
    }
  }

  // Http only cookie + JWT
  //
  // 쿠키는 전부 아래 createCookie 가 만든다.
  // [JA] Cookie はすべて下の createCookie が作る。

  /**
   * 수명은 {@code Duration} 으로 받는다 — 단위를 타입으로 못 박는다({@code Max-Age} 는 초라서, 밀리초를 넘기면 14일짜리
   * 쿠키가 약 38년짜리가 된다, docs/57 §2).
   *
   * <p>[JA] 寿命は {@code Duration} で受ける — 単位を型で固定する({@code Max-Age} は秒なので、ミリ秒を渡すと14日の
   * Cookie が約38年になる、docs/57 §2)。
   *
   * @param maxAge 쿠키 수명. {@link Duration#ZERO} 면 지운다
   *               [JA] Cookie の寿命。{@link Duration#ZERO} なら削除する
   */
  public Cookie createCookie(String key, String value, java.time.Duration maxAge) {

    Cookie cookie = new Cookie(key, value);
    cookie.setMaxAge((int) Math.min(Integer.MAX_VALUE, maxAge.toSeconds()));
    cookie.setSecure(true);
    cookie.setPath("/");
    cookie.setHttpOnly(true);
    // 🔒 SameSite=Lax — 다른 사이트에서 시작한 POST·fetch 에는 쿠키가 실리지 않는다. 쿠키로 신원을 싣는 요청(리프레시 회전,
    //    2FA 확인, 로그아웃)은 모두 POST 라, 남의 사이트가 사용자 브라우저로 그것들을 대신 보내는 CSRF 가 여기서 막힌다.
    //    액세스 토큰은 쿠키가 아니라 Authorization 헤더로 다니므로 애초에 CSRF 대상이 아니다.
    //
    //    속성을 명시한다. 브라우저마다 기본값이 다르다 — Chrome 은 Lax 로 보되 발급 후 2분 동안은 교차 사이트
    //    POST 에도 실어 보내고(Lax+POST), Safari·Firefox 는 None 으로 취급한다. 명시해야 모든 브라우저에서 같다.
    //
    //    Strict 가 아닌 이유: OAuth 제공자(구글·카카오·LINE)에서 돌아오는 것은 다른 사이트에서 시작한 최상위 GET 이동이다.
    //    Strict 면 그 이동에 기존 쿠키(기기 식별 등)가 실리지 않는다. Lax 는 최상위 GET 이동에는 싣고, POST 에는 싣지 않는다.
    //    프론트와 API 가 같은 사이트(같은 도메인 또는 그 하위 도메인)에 있다는 전제다 — 운영 구성(nginx 가 같은 호스트에서 프록시)이 그렇다.
    // [JA] 🔒 SameSite=Lax — 他サイトから始まった POST・fetch には Cookie が載らない。Cookie で身元を運ぶ要求(リフレッシュのローテーション、
    //    2FA 確認、ログアウト)はすべて POST なので、他サイトがユーザーのブラウザで代わりに送る CSRF がここで止まる。
    //    アクセストークンは Cookie ではなく Authorization ヘッダーで運ぶので、そもそも CSRF の対象ではない。
    //    属性を明示する。ブラウザごとに既定値が違う(Chrome は Lax 扱いだが発行後2分は他サイトの POST にも載せる、
    //    Safari・Firefox は None 扱い)。明示してすべてのブラウザで同じにする。
    //    Strict にしない理由: OAuth 提供者から戻るのは他サイト発のトップレベル GET 遷移で、Strict だと既存の Cookie が載らない。
    //    フロントと API が同じサイトにある前提 — 運用構成(nginx が同じホストでプロキシ)はそうなっている。
    cookie.setAttribute("SameSite", SAME_SITE);

    return cookie;
  }

  /** 모든 인증 쿠키의 SameSite 값. */
  // [JA] すべての認証 Cookie の SameSite 値。
  public static final String SAME_SITE = "Lax";

  /** 리프레시 토큰의 수명 — 쿠키 {@code Max-Age} 와 Redis TTL 이 같은 값을 쓴다. */
  // [JA] リフレッシュトークンの寿命 — Cookie の {@code Max-Age} と Redis の TTL が同じ値を使う。
  public java.time.Duration refreshTokenLifetime() {
    return java.time.Duration.ofMillis(jwtRefreshExpirationMs);
  }

  private String getCookieValueByName(HttpServletRequest request, String name) {
    Cookie cookie = WebUtils.getCookie(request, name);
    if (cookie != null) {
      return cookie.getValue();
    } else {
      return null;
    }
  }

  public String getJwtFromCookies(HttpServletRequest request) {
    return getCookieValueByName(request, jwtCookie);
  }

  public String getJwtRefreshFromCookies(HttpServletRequest request) {
    return getCookieValueByName(request, jwtRefreshCookie);
  }

}
