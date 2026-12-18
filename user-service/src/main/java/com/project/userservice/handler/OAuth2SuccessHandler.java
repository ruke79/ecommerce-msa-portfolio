package com.project.userservice.handler;

import java.io.IOException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

import com.project.userservice.constants.TokenType;
import com.project.userservice.dto.CustomOAuth2User;
import com.project.userservice.model.redis.RefreshToken;
import com.project.userservice.model.User;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.security.jwt.JwtUtils;
import com.project.userservice.service.RefreshTokenService;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 소셜 로그인 마무리 — 세션을 심고 프론트엔드로 돌려보낸다.
 *
 * <p>핵심 결정: <b>정상 로그인과 같은 REFRESH 쿠키 하나만 심는다.</b> 액세스 토큰은
 * 만들지 않는다. 이 앱의 세션 복구 경로가 이미 그렇게 생겼기 때문이다 — SPA 는 처음
 * 뜰 때(STATUS.PENDING) {@code GET /api/token/refresh} 를 부르고, REFRESH 쿠키가
 * 유효하면 access 토큰을 헤더로 받아 세션을 복구한다(TokenRefresher.js). 리다이렉트로
 * 돌아온 페이지도 "처음 뜬 페이지"라 같은 경로가 그대로 동작한다.
 *
 * <p>사용자는 {@code getUsername()}("google 12345" 꼴)이 아니라 프로바이더가 준 이메일({@code getEmail()})로 찾는다.
 *
 * <p>[JA] ソーシャルログインの仕上げ — セッションを植えてフロントエンドへ戻す。
 * 要点: <b>通常ログインと同じ REFRESH クッキー一つだけを植える。</b>アクセストークンは作らない。この
 * アプリのセッション復旧経路がすでにそうなっているから — SPA は初回表示時(STATUS.PENDING)に {@code GET /api/token/refresh} を
 * 呼び、REFRESH クッキーが有効ならアクセストークンをヘッダーで受けてセッションを復旧する(TokenRefresher.js)。リダイレクトで
 * 戻ったページも「初回表示のページ」なので同じ経路がそのまま動く。
 * ユーザーは {@code getUsername()}("google 12345" 形式)ではなくプロバイダーが渡したメール({@code getEmail()})で探す。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OAuth2SuccessHandler extends SimpleUrlAuthenticationSuccessHandler {

    private final JwtUtils jwtUtils;
    private final UserRepository userRepository;
    private final RefreshTokenService refreshTokenService;
    private final com.project.userservice.security.PendingTwoFactor pendingTwoFactor;
    private final com.project.userservice.service.DeviceRecognitionService deviceRecognitionService;
    private final com.project.userservice.message.producer.SecurityAlertProducer securityAlertProducer;

    @Value("${frontend.url}")
    private String frontendUrl;

    /** 2FA 확인 대기 쿠키 — verify 엔드포인트(AuthController)와 이름을 공유한다. */
    // [JA] 2FA 確認待ち Cookie — verify エンドポイント(AuthController)と名前を共有する。
    public static final String PENDING_2FA_COOKIE = com.project.userservice.security.PendingTwoFactor.COOKIE;
    /** 5분 — TOTP 한두 번 넣어 볼 시간이면 충분하고, 방치된 브라우저에 오래 남지 않는다. */
    // [JA] 5 分 — TOTP を一、二回入れてみる時間なら十分で、放置されたブラウザに長く残らない。
    public static final long PENDING_2FA_TTL_MS = com.project.userservice.security.PendingTwoFactor.TTL_MS;

    @Override
    public void onAuthenticationSuccess(HttpServletRequest request, HttpServletResponse response,
            Authentication authentication) throws IOException, ServletException {

        CustomOAuth2User principal = (CustomOAuth2User) authentication.getPrincipal();

        User user = userRepository.findByEmail(principal.getEmail()).orElse(null);
        if (user == null) {
            // CustomOAuth2UserService 가 방금 만들었거나 찾았어야 한다. 여기 왔다는 것은
            // 트랜잭션·타이밍 문제라는 뜻이므로 명확히 실패시킨다.
            // [JA] CustomOAuth2UserService がたった今作ったか見つけていたはずだ。ここに来たということは
            //      トランザクション・タイミングの問題という意味なので明確に失敗させる。
            log.error("소셜 인증은 통과했는데 사용자 레코드가 없다 — email 기준 조회 실패");
            response.sendRedirect(frontendUrl + "/signin?error=oauth_user_not_found");
            return;
        }

        // 🔒 관리자가 잠그거나 만료한 계정은 소셜로도 들어오지 못한다 — 소셜 버튼이 잠금 우회로가 되지 않게.
        //    본인 인증(소셜 제공자)은 이미 끝났으므로 이유를 알려도 가입 여부가 새지 않는다.
        // [JA] 管理者がロック · 期限切れにしたアカウントはソーシャルでも入れない — 抜け道にしない。
        if (!user.canSignIn()) {
            log.info("소셜 로그인 거부 — 이용이 제한된 계정. userId={}", user.getUserId());
            response.sendRedirect(frontendUrl + "/signin?error=account_restricted");
            return;
        }

        // 기기를 기록하고 처음 보는 기기면 알린다 — 비밀번호 로그인(AuthLoginFilter)과 같은 자리(본인 확인 뒤 · 2FA 앞).
        // 소셜 계정을 가져간 사람도 "새로운 기기에서 로그인" 알림을 피하지 못한다(docs/44 §4 · docs/57 §22).
        //    [JA] 端末を記録し、初めての端末なら知らせる — ソーシャルログインでも新しい端末の通知を出す。
        recordDevice(request, response, user);

        if (user.requiresTwoFactor()) {   // TOTP 든 SMS 든(docs/24 §10) [JA] TOTP でも SMS でも(docs/24 §10)
            // 2FA 계정은 여기서 세션을 주지 않는다 — 주면 소셜 버튼이 2FA 우회로가 된다.
            // 대신 5분짜리 보류 토큰을 httpOnly 쿠키로 심고 2FA 입력 화면으로 보낸다.
            // 코드 확인(/api/auth/public/oauth2/verify-2fa)이 통과해야 REFRESH 가 발급된다.
            //
            // 토큰을 URL 이 아니라 쿠키로 나르는 이유: URL 의 토큰은 브라우저 히스토리·
            // 리퍼러·프록시 로그에 남는다. httpOnly 라 JS 도 못 읽는다 — 프론트는
            // 쿠키의 존재조차 모른 채 코드만 보내면 된다.
            //
            // 🔴 이 값은 액세스 토큰과 다른 키로 서명한다(PendingTwoFactor 주석) — 같은 키의 보통 JWT 면 게이트웨이에 Bearer 로
            //    보내 통과해 2FA 가 무의미해진다.
            // [JA] 2FA アカウントにはここでセッションを渡さない — 渡すとソーシャルボタンが 2FA の抜け道になる。
            //      代わりに 5 分の保留トークンを httpOnly クッキーで植え、2FA 入力画面へ送る。
            //      コード確認(/api/auth/public/oauth2/verify-2fa)が通って初めて REFRESH が発行される。
            //      トークンを URL ではなくクッキーで運ぶ理由: URL のトークンはブラウザ履歴 · リファラ · プロキシログに残る。
            //      httpOnly なので JS も読めない — フロントはクッキーの存在すら知らずにコードだけ送ればよい。
            //      🔴 この値はアクセストークンと別の鍵で署名する(PendingTwoFactor のコメント) — 同じ鍵の普通の JWT だとゲートウェイに
            //      Bearer で送って通過でき、2FA が無意味になる。
            String pending = pendingTwoFactor.issue(user.getUserId());
            response.addCookie(jwtUtils.createCookie(PENDING_2FA_COOKIE, pending,
                    java.time.Duration.ofMillis(PENDING_2FA_TTL_MS)));
            log.info("소셜 로그인 — 2FA 확인 대기. userId={}", user.getUserId());
            response.sendRedirect(frontendUrl + "/signin?oauth2fa=1");
            return;
        }

        RefreshToken refreshToken = refreshTokenService.createRefreshToken(user.getUserId());
        response.addCookie(jwtUtils.createCookie(
                TokenType.REFRESH.getType(), refreshToken.getToken(), jwtUtils.refreshTokenLifetime()));

        log.info("소셜 로그인 성공. userId={}, method={}", user.getUserId(), user.getSignUpMethod());
        response.sendRedirect(frontendUrl);
    }

    /** 기록도 알림도 로그인의 성공 조건이 아니다 — 실패하면 남기고 계속한다(AuthLoginFilter#recordDevice 와 같다). */
    // [JA] 記録も通知もログインの成功条件ではない — 失敗したら記録して続ける(AuthLoginFilter#recordDevice と同じ)。
    private void recordDevice(HttpServletRequest request, HttpServletResponse response, User user) {
        try {
            var recognition = deviceRecognitionService.recognize(user.getUserId(),
                    com.project.userservice.security.DeviceIdentity.tokenFrom(request),
                    request.getHeader("User-Agent"), com.project.userservice.security.DeviceIdentity.clientIp(request));
            if (recognition.cookieToken() != null) {
                response.addCookie(jwtUtils.createCookie(com.project.userservice.security.DeviceIdentity.COOKIE_NAME,
                        recognition.cookieToken(),
                        java.time.Duration.ofSeconds(com.project.userservice.security.DeviceIdentity.COOKIE_MAX_AGE_SECONDS)));
            }
            if (recognition.shouldAlert()) {
                securityAlertProducer.publishNewDevice(user.getUserId(), user.getEmail(), recognition.device());
            }
        } catch (RuntimeException e) {
            log.error("기기 기록에 실패했습니다 — 로그인은 계속합니다: {}", e.getClass().getSimpleName());
        }
    }
}
