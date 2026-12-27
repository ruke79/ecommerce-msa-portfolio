package com.project.userservice.security.passkey;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.time.Duration;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;
import com.project.common.exception.ClientMessage;
import com.project.userservice.message.producer.SecurityAlertProducer;
import com.project.userservice.model.User;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.security.DeviceIdentity;
import com.project.userservice.security.jwt.JwtUtils;
import com.project.userservice.security.service.UserDetailsImpl;
import com.project.userservice.service.DeviceRecognitionService;
import com.project.userservice.service.RefreshTokenService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 패스키 등록 · 관리(로그인 필요)와 패스키 로그인(공개) — docs/68 §20.
 *
 * <p>신원은 토큰에서만 온다 — userId 를 경로 · 본문으로 받지 않는다. 남의 패스키 id 는 404(존재 여부를 흘리지 않는다).
 */
// [JA] パスキーの登録 · 管理(要ログイン)とパスキーログイン(公開)。身元はトークンからだけ。他人のパスキー id は 404。
@Slf4j
@RestController
@RequiredArgsConstructor
public class PasskeyController {

    private final PasskeyService passkeyService;
    private final UserRepository userRepository;
    private final RefreshTokenService refreshTokenService;
    private final JwtUtils jwtUtils;
    private final DeviceRecognitionService deviceRecognitionService;
    private final SecurityAlertProducer securityAlertProducer;

    /** 등록 전 "최근 로그인" 창 — 탈퇴(§16)와 같은 생각. */
    // [JA] 登録前の「最近のログイン」ウィンドウ — 退会(§16)と同じ考え方。
    @Value("${auth.passkey.reauth-window:PT10M}")
    private Duration reauthWindow = Duration.ofMinutes(10);

    // ── 관리(로그인 필요) ────────────────────────────────────────────────
    // [JA] ── 管理(ログイン必須) ──

    @Operation(summary = "登録済みのパスキー")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(array = @ArraySchema(schema = @Schema(implementation = PasskeyService.PasskeyView.class))))
    @GetMapping("/api/user/passkeys")
    ResponseEntity<?> list(@AuthenticationPrincipal UserDetails principal) {
        Long userId = idOf(principal);
        if (userId == null) {
            return unauthorized();
        }
        return ResponseEntity.ok(passkeyService.list(userId));
    }

    /**
     * 등록 옵션. 🔒 최근 로그인을 요구한다 — 훔친 세션(열려 있는 공용 PC · 탈취된 쿠키)으로 공격자가 <b>자기</b> 패스키를 심으면,
     * 주인이 비밀번호를 바꾸고 모든 기기를 로그아웃시켜도 그 패스키로 다시 들어온다. 비밀번호 변경이 지우지 못하는 뒷문이다.
     *
     * <p>[JA] 登録オプション。🔒 最近のログインを要求する — 盗んだセッション(開いたままの共用 PC・奪われた Cookie)で攻撃者が自分の
     * パスキーを仕込むと、持ち主がパスワードを変えて全端末をログアウトさせてもそのパスキーで再び入ってくる。パスワード変更では
     * 消せない裏口である。
     */
    @Operation(summary = "パスキーの登録を始める",
            description = "navigator.credentials.create() に渡すオプションを返す。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"challenge\":\"…\",\"rp\":{\"id\":\"…\",\"name\":\"…\"},\"user\":{\"id\":\"…\"}}")))
    @ApiResponse(responseCode = "400", description = "登録できない状態")
    @ApiResponse(responseCode = "403", description = "最近ログインしていない(code = reauth_required) — ログインし直してから")
    @PostMapping("/api/user/passkeys/options")
    ResponseEntity<?> registrationOptions(@AuthenticationPrincipal UserDetails principal,
            @CookieValue(name = "REFRESH", required = false) String refresh) {   // = TokenType.REFRESH
        Long id = idOf(principal);
        User user = id == null ? null : userRepository.findById(id).orElse(null);
        if (user == null) {
            return unauthorized();
        }
        if (!recentlyAuthenticated(user, refresh)) {
            return reauthRequired();
        }
        try {
            return ResponseEntity.ok(passkeyService.registrationOptions(user));
        } catch (PasskeyException e) {
            return ResponseEntity.badRequest().body(Map.of("message", ClientMessage.of(e)));
        }
    }

    /** 등록 — 본문 {@code {"name": "...", "credential": PublicKeyCredential JSON}}. */
    // [JA] 登録 — 本文 {@code {"name": "...", "credential": PublicKeyCredential JSON}}。
    @Operation(summary = "パスキーを登録する",
            description = "本文は {\"credential\": create() の結果, \"name\":\"…\"}。")
    @ApiResponse(responseCode = "201", description = "登録した", content = @Content(schema = @Schema(implementation = PasskeyService.PasskeyView.class)))
    @ApiResponse(responseCode = "400", description = "確認できない登録")
    @ApiResponse(responseCode = "403", description = "最近ログインしていない(code = reauth_required) — ログインし直してから")
    @PostMapping("/api/user/passkeys")
    ResponseEntity<?> register(@AuthenticationPrincipal UserDetails principal,
            @CookieValue(name = "REFRESH", required = false) String refresh,
            @RequestBody JsonNode body) {
        Long id = idOf(principal);
        User user = id == null ? null : userRepository.findById(id).orElse(null);
        if (user == null) {
            return unauthorized();
        }
        // 옵션과 등록 사이(최대 5분)에 창이 닫혔을 수도 있다 — 저장하는 순간에 다시 본다.
        // [JA] オプションと登録の間(最大 5 分)にウィンドウが閉じたかもしれない — 保存する瞬間にもう一度見る。
        if (!recentlyAuthenticated(user, refresh)) {
            return reauthRequired();
        }
        try {
            var saved = passkeyService.register(user.getUserId(), body.path("credential").toString(),
                    body.path("name").asString(""));
            // 본인이 한 일이 아니면 누군가 이 계정에 들어올 새 열쇠를 만든 것이다 — 수신 설정과 무관하게 알린다.
            // [JA] 本人の操作でなければ、誰かがこのアカウントに入る新しい鍵を作ったということ — 受信設定に関係なく通知する。
            securityAlertProducer.publishAccountEvent(user.getUserId(), user.getEmail(),
                    SecurityAlertProducer.ALERT_PASSKEY_ADDED, null);
            return ResponseEntity.status(HttpStatus.CREATED).body(new PasskeyService.PasskeyView(saved.getPasskeyId(),
                    saved.getName(), saved.getCreatedAt(), saved.getLastUsedAt(), Boolean.TRUE.equals(saved.getBackupEligible())));
        } catch (PasskeyException e) {
            return ResponseEntity.badRequest().body(Map.of("message", ClientMessage.of(e)));
        }
    }

    @Operation(summary = "パスキーを消す")
    @ApiResponse(responseCode = "204", description = "OK", content = @Content)
    @ApiResponse(responseCode = "404", description = "存在しない、または他人のパスキー")
    @DeleteMapping("/api/user/passkeys/{passkeyId}")
    ResponseEntity<?> delete(@AuthenticationPrincipal UserDetails principal, @PathVariable("passkeyId") Long passkeyId) {
        Long id = idOf(principal);
        User user = id == null ? null : userRepository.findById(id).orElse(null);
        if (user == null) {
            return unauthorized();
        }
        if (!passkeyService.delete(user.getUserId(), passkeyId)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "패스키를 찾을 수 없습니다."));
        }
        securityAlertProducer.publishAccountEvent(user.getUserId(), user.getEmail(),
                SecurityAlertProducer.ALERT_PASSKEY_REMOVED, null);
        return ResponseEntity.noContent().build();
    }

    // ── 로그인(공개) ─────────────────────────────────────────────────────
    // [JA] ── ログイン(公開) ──

    /** 로그인 옵션 — challenge 를 PENDING_PASSKEY(HttpOnly) 쿠키로 이 브라우저에 묶는다. */
    // [JA] ログインオプション — challenge を PENDING_PASSKEY(HttpOnly)Cookie でこのブラウザに結び付ける。
    @Operation(summary = "パスキーログインを始める",
            description = "navigator.credentials.get() に渡すオプションを返し、このブラウザーの Cookie に結び付ける。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"challenge\":\"…\",\"rpId\":\"…\",\"userVerification\":\"required\"}")))
    @PostMapping("/api/auth/public/passkey/options")
    ResponseEntity<?> loginOptions(HttpServletResponse response) {
        var issued = passkeyService.authenticationOptions();
        response.addCookie(jwtUtils.createCookie(PasskeyService.COOKIE, issued.pending(), PasskeyService.CHALLENGE_TTL));
        return ResponseEntity.ok(issued.options());
    }

    /**
     * 패스키 로그인 — 본문은 navigator.credentials.get() 결과의 JSON.
     *
     * <p>통과하면 비밀번호 로그인의 끝과 같다: 기기 기록(새 기기 알림) · REFRESH 쿠키. 2FA(TOTP)와 위험 기반 확인(§19)은 거치지 않는다 —
     * 기기 소유 + 사용자 확인(UV)이 이미 2단계이고, 피싱 · 스터핑이 통하지 않는 수단이다.
     *
     * <p>[JA] パスキーログイン — 本文は navigator.credentials.get() の結果の JSON。
     * 通過すればパスワードログインの終わりと同じである: 端末の記録(新しい端末の通知)・REFRESH Cookie。2FA(TOTP)とリスクベースの
     * 確認(§19)は通らない — 端末の所有 + ユーザー確認(UV)がすでに 2 段階であり、フィッシング・スタッフィングが通じない手段である。
     */
    @Operation(summary = "パスキーでログイン",
            description = "本文は navigator.credentials.get() の結果の JSON。通ると REFRESH Cookie を発行する。2 段階認証は求めない。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(type = "object", example = "{\"message\":\"…\"}")))
    @ApiResponse(responseCode = "401", description = "確認できないパスキー、または使えないアカウント(理由は区別しない)")
    @PostMapping("/api/auth/public/passkey/login")
    ResponseEntity<?> login(@RequestBody String credentialJson,
            @CookieValue(name = PasskeyService.COOKIE, required = false) String pending,
            HttpServletRequest request, HttpServletResponse response) {
        response.addCookie(jwtUtils.createCookie(PasskeyService.COOKIE, null, Duration.ZERO));
        var userId = passkeyService.authenticate(pending, credentialJson);
        if (userId.isEmpty()) {
            return failed();
        }
        User user = userRepository.findById(userId.get()).orElse(null);
        // 정지 · 탈퇴 계정은 패스키가 있어도 들어오지 못한다. 실패 사유는 구분하지 않는다.
        // [JA] 停止・退会アカウントはパスキーがあっても入れない。失敗理由は区別しない。
        if (user == null || !user.canSignIn()) {
            return failed();
        }

        try {
            var recognition = deviceRecognitionService.recognize(user.getUserId(), DeviceIdentity.tokenFrom(request),
                    request.getHeader("User-Agent"), DeviceIdentity.clientIp(request));
            if (recognition.cookieToken() != null) {
                response.addCookie(jwtUtils.createCookie(DeviceIdentity.COOKIE_NAME, recognition.cookieToken(),
                        Duration.ofSeconds(DeviceIdentity.COOKIE_MAX_AGE_SECONDS)));
            }
            if (recognition.shouldAlert()) {
                securityAlertProducer.publishNewDevice(user.getUserId(), user.getEmail(), recognition.device());
            }
        } catch (RuntimeException e) {
            log.error("기기 기록에 실패했습니다 — 로그인은 계속합니다: {}", e.getClass().getSimpleName());
        }

        var refreshToken = refreshTokenService.createRefreshToken(user.getUserId(), JwtUtils.LoginProof.now(true));
        response.addCookie(jwtUtils.createCookie(com.project.userservice.constants.TokenType.REFRESH.getType(),
                refreshToken.getToken(), jwtUtils.refreshTokenLifetime()));
        log.info("패스키 로그인 — userId={}", user.getUserId());
        return ResponseEntity.ok(Map.of("message", "ok"));
    }

    // ── 도우미 ────────────────────────────────────────────────────────────
    // [JA] ── ヘルパー ──

    private boolean recentlyAuthenticated(User user, String refresh) {
        var authTime = refreshTokenService.authTimeOf(refresh, user);
        long now = java.time.Instant.now().getEpochSecond();
        return authTime.isPresent() && now - authTime.getAsLong() <= reauthWindow.toSeconds();
    }

    private ResponseEntity<?> reauthRequired() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "code", "reauth_required",
                "message", "보안을 위해 다시 로그인한 뒤 " + reauthWindow.toMinutes() + "분 안에 등록해 주세요."));
    }

    private static ResponseEntity<?> failed() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("message", "패스키로 로그인하지 못했습니다. 다시 시도하거나 다른 방법으로 로그인해 주세요."));
    }

    private static ResponseEntity<?> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "로그인이 필요합니다."));
    }

    // 엔티티(User)를 돌려주는 도우미는 두지 않는다 — 컨트롤러 메서드의 반환형을 검사하는 가드(TotpSecretExposureTest)가 있다.
    // [JA] エンティティ(User)を返すヘルパーは置かない — コントローラーメソッドの戻り型を検査するガード(TotpSecretExposureTest)がある。
    private static Long idOf(UserDetails principal) {
        return principal instanceof UserDetailsImpl impl ? impl.getId() : null;
    }
}
