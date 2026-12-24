package com.project.userservice.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.common.constants.StatusMessages;
import com.project.common.message.dto.request.UserCreatedRequest;
import com.project.userservice.constants.AppRole;
import com.project.userservice.dto.AddressDto;
import com.project.userservice.dto.UserProfileDto;
import com.project.userservice.model.PasswordResetToken;
import com.project.userservice.model.Role;
import com.project.userservice.model.ShippingAddress;
import com.project.userservice.model.User;
import com.project.userservice.model.VerificationToken;
import com.project.userservice.repository.jpa.PasswordResetTokenRepository;
import com.project.userservice.repository.jpa.RoleRepository;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.repository.jpa.VerificationTokenRepository;
import com.project.userservice.security.request.SignupRequest;
import com.project.userservice.service.AddressService;
import com.project.userservice.service.EmailService;
import com.project.userservice.service.TotpService;
import com.project.userservice.service.UserService;
import com.project.userservice.security.jwt.JwtUtils;
import com.project.userservice.security.response.LoginResponse;
import com.project.userservice.security.service.UserDetailsImpl;
import com.project.userservice.security.service.UserDetailsServiceImpl;
import com.project.userservice.security.util.VerificationResult;
import com.warrenstrange.googleauth.GoogleAuthenticatorKey;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.project.userservice.message.model.OutboxEvent;
import com.project.userservice.message.producer.UserCreatedProducer;
import com.project.userservice.message.repository.jpa.OutboxEventRepository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Transactional
@Service
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class UserServiceImpl implements UserService {

    @Value("${frontend.url}")
    String frontendUrl;

    private final JwtUtils jwtUtils;

    private final AuthenticationManager authenticationManager;
    
    private final UserDetailsServiceImpl userDetailsService;

    private final PasswordEncoder passwordEncoder;

    private final SessionRegistry sessionRegistry;

    private final UserRepository userRepository;

    private final RoleRepository roleRepository;

    private final VerificationTokenRepository tokenRepository;

    private final PasswordResetTokenRepository passwordResetTokenRepository;


    /** 로그인 중 "현재 비밀번호" 의 시도 제한(비밀번호 변경). */
    // [JA] ログイン中の「現在のパスワード」の試行制限(パスワード変更)。
    private final com.project.userservice.security.CurrentPasswordGuard currentPasswordGuard;

    /**
     * 로그인 세션 기록(Redis). 비밀번호를 바꾸면 <b>여기 남은 옛 세션도 지운다.</b>
     *
     * <p>지우지 않으면 다음 로그인에서 "다중 로그인" 경고가 뜬다 — 혼자 쓰는데도.
     * 실제로 비밀번호를 재설정하고 로그인한 사용자가 그 경고를 봤다.
     *
     * <p>[JA] ログインセッション記録(Redis)。パスワードを変えると<b>ここに残った古いセッションも消す。</b>
     * <p>消さないと次のログインで「多重ログイン」警告が出る — 一人で使っているのに。実際にパスワードを再設定してログインしたユーザーがその警告を見た。
     */
    private final com.project.userservice.security.RedisSessionManager sessionManager;

    /** 로그인 기기 목록·삭제. 판단 로직은 그쪽이 갖고 있다. */
    // [JA] ログイン機器の一覧・削除。判断ロジックはそちらが持っている。
    private final com.project.userservice.service.DeviceRecognitionService deviceRecognitionService;
    /** 등급 기준(기간·금액). 화면이 "왜 이 등급인가" 를 설명하려면 기준이 필요하다. */
    // [JA] 等級基準(期間・金額)。画面が「なぜこの等級か」を説明するには基準が必要。
    private final com.project.userservice.config.TierProperties tierProperties;

    private final TotpService totpService;

    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;

    private final com.project.userservice.message.UserOutboxHelper userOutboxHelper;

    /** OTP 재사용 거절 · 로그인 중 2FA 변경 시도 제한(docs/68 §14). */
    // [JA] OTP 再利用の拒否 · ログイン中の 2FA 変更の試行制限(docs/68 §14)。
    private final com.project.userservice.security.totp.TotpReplayGuard totpReplayGuard;

    /** 2FA 를 켜고 끄면 계정 주인에게 알린다(docs/68 §14). */
    // [JA] 2FA を有効化・無効化したらアカウントの持ち主に知らせる(docs/68 §14)。
    private final com.project.userservice.message.producer.SecurityAlertProducer securityAlertProducer;

    /** 관리자가 계정을 막을 때 이미 열린 로그인도 끊는다(docs/68 §13). */
    // [JA] 管理者がアカウントを止めるとき既に開いているログインも切る(docs/68 §13)。
    private final com.project.userservice.service.RefreshTokenService refreshTokenService;

    /** 유출 · 흔한 비밀번호를 거절한다 — 비밀번호를 정하는 모든 경로(가입 · 변경 · 재설정)에서(docs/68 §18). */
    // [JA] 漏洩 · ありふれたパスワードを拒否する — パスワードを決めるすべての経路(登録 · 変更 · 再設定)で(docs/68 §18)。
    private final com.project.userservice.security.password.BreachedPasswordChecker breachedPasswordChecker;

    /**
     * 짧은 DB 구간 — 유출 확인(HIBP, 외부 호출 최대 2초)을 그 밖에 두기 위해 비밀번호를 정하는 메서드는 클래스의 @Transactional 대신 쓴다.
     * 트랜잭션 안에서 HIBP 를 기다리면 그동안 DB 커넥션(풀 5개)을 쥐어, HIBP 가 느릴 때 같은 풀을 쓰는 로그인 · 조회까지 기다린다.
     * [JA] 短い DB 区間。漏えい確認(HIBP、最大 2 秒)をその外に置く — トランザクション内で待つと DB 接続(プール 5)を握り続ける。
     */
    private final org.springframework.transaction.support.TransactionTemplate tx;

    
    /**
     * 확인 토큰 유효 기간. 기본 24시간 — 메일 배달만으로도 몇 분이 걸릴 수 있어 짧게 두지 않는다.
     *
     * <p>[JA] 確認トークンの有効期間。既定 24 時間 — メール配達だけでも数分かかり得るので短くしない。
     */
    @Value("${app.verification.token-ttl:PT24H}")
    private java.time.Duration verificationTokenTtl;

    /**
     * 가입 직후 계정을 비활성으로 둘지 여부.
     *
     * <p>⚠️ 기본값 false 는 안전해서가 아니라, <b>메일이 실제로 나가지 않는 환경에서 켜면
     * 아무도 로그인할 수 없기 때문</b>이다(notification-service 의 기본 발송기는 logging).
     * 메일 발송을 확인한 뒤 {@code APP_REQUIRE_EMAIL_VERIFICATION=true} 로 켠다.
     * 자세한 순서는 application-local.yml 의 주석 참조.
     *
     * <p>[JA] 登録直後のアカウントを無効にしておくかどうか。
     * <p>⚠️ 既定値 false は安全だからではなく、<b>メールが実際に出ない環境で有効にすると誰もログインできないから</b>である(notification-service の既定の送信器は logging)。
     * メール送信を確認した後に APP_REQUIRE_EMAIL_VERIFICATION=true で有効にする。詳しい手順は application-local.yml のコメント参照。
     */
    @Value("${app.verification.require-email-verification:false}")
    private boolean requireEmailVerification;

    /** 비밀번호 재설정 링크의 수명(docs/68 §15). */
    // [JA] パスワード再設定リンクの寿命(docs/68 §15)。
    @Value("${auth.password-reset.ttl:PT1H}")
    private java.time.Duration passwordResetTtl = java.time.Duration.ofHours(1);

    public static final String TOKEN_INVALID = "invalidToken";
    public static final String TOKEN_EXPIRED = "expired";
    public static final String TOKEN_VALID = "valid";

    @Override
    public void updateUserRole(Long userId, String roleName) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        AppRole appRole = AppRole.valueOf(roleName);
        Role role = roleRepository.findByRoleName(appRole)
                .orElseThrow(() -> new RuntimeException("Role not found"));
        user.setRole(role);
        userRepository.save(user);
        // 역할은 토큰에 실린다 — 잠금 · 정지와 같이 모든 로그인을 끊어, 내린 계정이 리프레시로 옛 역할의 토큰을 받지 못하게 한다.
        //    다시 로그인하면 새 역할의 토큰을 받는다.
        // [JA] ロールはトークンに載る — 全ログインを切り、降格したアカウントがリフレッシュで古いロールのトークンを受けないようにする。
        endSessions(userId, "역할 변경");
    }

    @Override
    public List<User> getAllUsers() {
        return userRepository.findAll();
    }

    @Override
    @Transactional(readOnly = true)
    public List<UserProfileDto> getAllUserProfiles() {
        // 역할을 함께 읽는다 — 사용자마다 따로 SELECT 하지 않는다.
        // [JA] ロールを一緒に読む — ユーザーごとに SELECT しない。
        return userRepository.findAllWithRole().stream()
                .map(u -> UserProfileDto.toDto(u, u.getRole() == null ? List.of() : List.of(u.getRole().getRoleName().name())))
                .toList();
    }

    @Override
    public UserProfileDto getUserProfileById(Long id) {

        User user = userRepository.findById(id).orElseThrow();

        UserDetails userDetails = userDetailsService.loadUserByUsername(user.getEmail());

        List<String> roles = userDetails.getAuthorities().stream()
        .map(item -> item.getAuthority())
        .collect(Collectors.toList());

        return UserProfileDto.toDto(user, roles);
    }

    // ── 내 프로필 ────────────────────────────────────────────────────────────
    //
    // 화면은 프로필(이름 · 이미지)을 여기서 읽는다 — JWT 페이로드에는 { email, userId, roles } 뿐이다.
    //
    //    JWT 는 **신원 증명**이지 프로필 저장소가 아니다. 이름을 바꿔도 이미 발급된
    //    토큰은 그대로이므로, 프로필은 그때그때 서버에서 읽어야 한다.
    // [JA] ── 自分のプロフィール ──
    //      🐛 これまで**プロフィールを返す GET がなかった。** そのため画面は JWT ペイロードからユーザーオブジェクトを作って使っていたが(util/jwtUser.js の toUser)、
    //      そこには { email, userId, roles } しかない。画面が user.name · user.image を読むと常に undefined で、プロフィールのサイドバーは名前が空欄、アバターが壊れたまま出ていた。
    //      `/profile` の本文は一度も作られたことがない。JWT は**身元の証明**でありプロフィールの保存場所ではない。名前を変えても発行済みトークンはそのままなので、プロフィールはその都度サーバから読むべきだ。

    /**
     * 내가 로그인한 적 있는 기기들.
     *
     * <p>보안 알림을 받은 사용자가 확인하러 오는 화면이다. 토큰 해시는 내보내지 않는다 —
     * 그 값을 알면 그 기기인 척해서 <b>알림을 끌 수 있다</b>(KnownDevice 주석).
     *
     * <p>[JA] 自分がログインしたことのある機器。
     * <p>セキュリティ通知を受けたユーザーが確認しに来る画面である。トークンのハッシュは出さない — その値を知ればその機器のふりをして<b>通知を止められる</b>(KnownDevice のコメント)。
     */
    @Transactional(readOnly = true)
    public java.util.List<com.project.userservice.dto.DeviceDto> myDevices(String email) {
        User user = findByUsername(email);
        if (user == null) {
            throw new RuntimeException("사용자를 찾을 수 없습니다.");
        }
        return deviceRecognitionService.devicesOf(user.getUserId()).stream()
                .map(com.project.userservice.dto.DeviceDto::of)
                .toList();
    }

    /**
     * 내 등급 — 저장된 값을 읽기만 한다.
     *
     * <p>🔴 <b>여기서 계산하지 않는다.</b> 등급은 하루 한 번 배치가 채운다
     * ({@link com.project.userservice.service.CustomerTierService}). 화면을 열 때마다
     * order-service 를 부르면 주문 서비스 장애가 프로필 화면 장애로 번지고, 같은 사람이
     * 새로고침할 때마다 등급이 달라 보일 수 있다.
     *
     * <p>기준 금액을 함께 내려보내는 이유는 화면이 <b>"왜 내가 실버인가"</b> 에 답해야
     * 하기 때문이다. 기준을 클라이언트에 하드코딩하면 설정을 바꾼 날부터 화면이 거짓말을
     * 한다.
     *
     * <p>[JA] 自分の等級 — 保存された値を読むだけ。
     * <p>🔴 <b>ここで計算しない。</b> 等級は一日一回バッチが埋める(CustomerTierService)。画面を開くたびに order-service を呼ぶと注文サービスの障害がプロフィール画面の障害に広がり、
     * 同じ人が再読み込みするたびに等級が違って見えうる。
     * <p>基準金額を一緒に返す理由は、画面が<b>「なぜ自分はシルバーなのか」</b>に答えなければならないからだ。基準をクライアントにハードコードすると設定を変えた日から画面が嘘をつく。
     */
    @Transactional(readOnly = true)
    public com.project.userservice.dto.TierStatusDto myTier(String email) {
        User user = findByUsername(email);
        if (user == null) {
            throw new RuntimeException("사용자를 찾을 수 없습니다.");
        }

        com.project.common.constants.event.CustomerTier tier = user.tierOrBasic();

        return com.project.userservice.dto.TierStatusDto.builder()
                .tier(tier.name())
                .displayName(tier.displayName())
                .computedAt(user.getTierComputedAt())
                .recentPaidAmount(user.getRecentPaidAmount())
                .lifetimeOrderCount(user.getLifetimeOrderCount())
                .months(tierProperties.getMonths())
                .silverAmount(tierProperties.getSilverAmount())
                .goldAmount(tierProperties.getGoldAmount())
                .vipAmount(tierProperties.getVipAmount())
                .build();
    }

    /** 기기 기억을 지운다. 세션은 끊지 않는다(컨트롤러 주석). */
    // [JA] 機器の記憶を消す。セッションは切らない(コントローラのコメント)。
    @Transactional
    public boolean forgetDevice(String email, Long deviceId) {
        User user = findByUsername(email);
        if (user == null) {
            return false;
        }
        return deviceRecognitionService.forget(user.getUserId(), deviceId);
    }

    /** 이메일(검증된 신원)로 내 프로필. */
    // [JA] メール(検証済みの身元)で自分のプロフィール。
    @Transactional(readOnly = true)
    public UserProfileDto getMyProfile(String email) {
        User user = findByUsername(email);
        if (user == null) {
            throw new RuntimeException("사용자를 찾을 수 없습니다.");
        }
        return UserProfileDto.toDto(user, rolesOf(user));
    }

    /**
     * 표시 이름을 바꾼다.
     *
     * <p>{@code username}(로그인 id = 이메일)과 {@code email} 은 <b>바꾸지 않는다.</b>
     * 둘은 신원 그 자체이고, JWT 의 subject 이며 다른 서비스가 사용자를 찾는 키다
     * (order·cart·coupon 이 전부 이메일로 조회한다). 여기서 바꾸면 이미 발급된 토큰과
     * 다른 서비스의 참조가 한꺼번에 어긋난다. 표시 이름({@code name})만 바꾼다.
     *
     * <p>[JA] 表示名を変える。
     * <p>username(ログイン id = メール)と email は<b>変えない。</b> 二つは身元そのものであり、JWT の subject で、他のサービスがユーザーを探すキーだ
     * (order・cart・coupon がすべてメールで検索する)。ここで変えると発行済みトークンと他サービスの参照が一斉にずれる。表示名(name)だけを変える。
     */
    @Transactional
    public UserProfileDto updateMyProfile(String email, String newName) {
        User user = findByUsername(email);
        if (user == null) {
            throw new RuntimeException("사용자를 찾을 수 없습니다.");
        }

        String trimmed = newName == null ? "" : newName.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("이름을 입력해 주세요.");
        }
        // 열(users.name)이 20자다 — 더 긴 이름은 저장에서 실패하므로 여기서 막는다(ProfileUpdateRequest 와 같은 한도).
        // [JA] 列(users.name)が 20 字 — それより長い名前は保存で失敗するのでここで止める(ProfileUpdateRequest と同じ上限)。
        if (trimmed.length() > 20) {
            throw new IllegalArgumentException("이름은 20자까지 입력할 수 있습니다.");
        }

        user.setName(trimmed);
        userRepository.save(user);
        // 복제본(chat_member)이 새 이름을 따라오게 — 같은 트랜잭션의 아웃박스(docs/48 §6-⑤).
        // [JA] 複製(chat_member)が新しい名前に追随するよう — 同じトランザクションのアウトボックス(docs/48 §6-⑤)。
        userOutboxHelper.recordUserUpdated(user);

        return UserProfileDto.toDto(user, rolesOf(user));
    }

    /** 프로필 이미지 주소를 바꾼다. null 이면 지운다(기본 아바타로 돌아간다). */
    // [JA] プロフィール画像のアドレスを変える。null なら消す(既定のアバターに戻る)。
    @Transactional
    public UserProfileDto updateMyProfileImage(String email, String imageUrl) {
        User user = findByUsername(email);
        if (user == null) {
            throw new RuntimeException("사용자를 찾을 수 없습니다.");
        }
        user.setImage(imageUrl);
        userRepository.save(user);
        userOutboxHelper.recordUserUpdated(user);

        return UserProfileDto.toDto(user, rolesOf(user));
    }

    private List<String> rolesOf(User user) {
        UserDetails userDetails = userDetailsService.loadUserByUsername(user.getEmail());
        return userDetails.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toList());
    }

    @Override
    public LoginResponse getLoginInfoByEmail(String email) {
        
        UserDetails userDetails = userDetailsService.loadUserByUsername(email);

        List<String> roles = userDetails.getAuthorities().stream()
        .map(item -> item.getAuthority())
        .collect(Collectors.toList());

        // 토큰 갱신 경로다 — 사용자에게 알릴 것이 없으므로 문구도 코드도 없다.
        // [JA] トークン更新経路 — ユーザーに知らせることがないので文言もコードもない。
        return new LoginResponse(email, roles, null, null);
    }
    
    

    @Override
    public User findByUsername(String username) {
        Optional<User> user = userRepository.findByUsername(username);
        return user.orElse(null);
    }

    @Override
    public void updateAccountLockStatus(Long userId, boolean lock) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        user.setAccountNonLocked(!lock);
        userRepository.save(user);
        if (lock) {
            endSessions(userId, "잠금");
        }
    }

    /**
     * 관리자가 계정을 정지 · 잠금 · 만료하면 DB 값만이 아니라 로그인도 끊는다 — 그러지 않으면 이미 로그인한 사용자가 리프레시 토큰으로
     * 최대 30일 동안 계속 쓴다. 막는 순간 모든 로그인 묶음을 끊고 채팅 · 알림 연결도 닫는다(revokeAll).
     * 갱신 경로도 계정 상태를 다시 본다(RefreshTokenController) — 이것이 실패해도 다음 갱신에서 끊긴다.
     * 로그인 5회 실패의 자동 잠금은 다른 곳(Redis, LoginAttemptService)이라 여기에 오지 않는다 — 공격자가 남의 로그인을 끊는 데 쓸 수 없다.
     */
    // [JA] 管理者がアカウントを停止 · ロック · 期限切れにしたら DB の値だけでなくログインも切る(さもないと最大 30 日使い続けられる)。
    //      止めた瞬間に全ファミリーを切り、チャット · 通知の接続も閉じる。自動ロック(5 回失敗)は別フィールドなのでここには来ない。
    private void endSessions(Long userId, String why) {
        int revoked = refreshTokenService.revokeAll(userId);
        log.info("관리자 {} — 로그인 {}개를 끊었다. userId={}", why, revoked, userId);
    }

    @Override
    public List<Role> getAllRoles() {
        return roleRepository.findAll();
    }

    @Override
    public void updateAccountExpiryStatus(Long userId, boolean expire) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        user.setAccountNonExpired(!expire);
        userRepository.save(user);
        if (expire) {
            endSessions(userId, "계정 만료");
        }
    }

    @Override
    public void updateAccountEnabledStatus(Long userId, boolean enabled) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        user.setEnabled(enabled);
        userRepository.save(user);
        if (!enabled) {
            endSessions(userId, "정지");
        }
    }

    @Override
    public void updateCredentialsExpiryStatus(Long userId, boolean expire) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        user.setCredentialsNonExpired(!expire);
        userRepository.save(user);
        if (expire) {
            endSessions(userId, "자격 증명 만료");
        }
    }

    /**
     * 로그인 상태에서 비밀번호를 바꾼다.
     *
     * <p>현재 비밀번호가 틀리면 {@link InvalidCurrentPasswordException} 을 던진다 — 조용히 빠져나가면 컨트롤러가 200 을 돌려줘
     * 사용자는 바뀐 줄 안다. 예외를 뭉뚱그려 감싸지 않는다(구체적인 사유가 그대로 나간다).
     *
     * <p>[JA] ログイン状態でパスワードを変える。
     * 現在のパスワードが違えば {@link InvalidCurrentPasswordException} を投げる — 黙って抜けるとコントローラが 200 を返し
     * ユーザーは変わったと思う。例外をひとまとめに包まない(具体的な理由がそのまま出る)。
     */
    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public void updatePassword(Long userId, String currPassword, String password) {
        // ① 현재 비밀번호(읽기 한 번) → ② 새 비밀번호 정책 · 유출 확인(트랜잭션 밖) → ③ 저장(짧은 트랜잭션) —
        //    현재 비밀번호가 틀리면 유출 확인까지 가지 않는다.
        // [JA] ① 現在のパスワード(読み取り一回) → ② 新パスワードのポリシー · 漏洩確認(トランザクションの外) → ③ 保存(短いトランザクション)。順序は以前と同じ —
        //      現在のパスワードが間違っていれば漏洩確認まで行かない。
        User current = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));

        // 🔒 비교 전에 센다 — 세션만 가진 사람이 이 엔드포인트로 비밀번호를 대입하지 못하게.
        // [JA] 🔒 比較の前に数える — セッションだけを持つ人がこのエンドポイントでパスワードを総当たりできないように。
        currentPasswordGuard.reserve(userId);
        if (!passwordEncoder.matches(currPassword, current.getPassword())) {
            throw new InvalidCurrentPasswordException();
        }
        currentPasswordGuard.clear(userId);

        AcceptedPassword accepted = acceptNewPassword(password);
        tx.executeWithoutResult(status -> applyNewPassword(userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND)), accepted));
        log.info("비밀번호 변경: userId={}", userId);
    }

    /** 현재 비밀번호가 맞지 않는다. 컨트롤러가 400 으로 바꾼다. */
    // [JA] 現在のパスワードが合わない。コントローラが 400 に変える。
    public static class InvalidCurrentPasswordException extends RuntimeException {
        public InvalidCurrentPasswordException() {
            super("현재 비밀번호가 올바르지 않습니다.");
        }
    }

    /**
     * 새 비밀번호를 적용하고 <b>기존 세션을 끊는다.</b>
     *
     * <p>세션을 끊지 않으면, 계정이 털려서 비밀번호를 바꾼 경우에도 공격자는 로그인 상태로
     * 남는다 — 비밀번호를 바꾼 의미가 사라진다.
     *
     * <p>{@code passwordChangedAt} 보다 <b>먼저 발급된</b> 리프레시 토큰이 거절되는 방식이다
     * ({@code RefreshTokenController}). 이미 가진 액세스 토큰은 호출부의 {@code revokeAll} 이 쓰는
     * 로그인 해제 시각으로 게이트웨이가 곧바로 거절한다(docs/57 §22).
     *
     * <p>[JA] 新しいパスワードを適用し<b>既存のセッションを切る。</b>
     * セッションを切らないと、アカウントを乗っ取られてパスワードを変えた場合でも攻撃者はログイン状態のまま残る —
     * パスワードを変えた意味がなくなる。{@code passwordChangedAt} より<b>前に発行された</b>リフレッシュトークンが拒否される仕組み
     * ({@code RefreshTokenController})。既に持っているアクセストークンは呼び出し側の {@code revokeAll} が書くログイン解除時刻で
     * ゲートウェイがすぐに拒否する(docs/57 §22)。
     */
    /** 가입과 같은 길이(SignupRequest @Size(min = 6, max = 40)). */
    // [JA] 登録と同じ長さ(SignupRequest @Size(min = 6, max = 40))。
    static final int PASSWORD_MIN = 6;
    static final int PASSWORD_MAX = 40;

    /**
     * 새 비밀번호가 정책(길이 · 유출 목록)을 지났다는 표 — {@link #acceptNewPassword} 만 만든다. 저장하는 {@link #applyNewPassword} 는
     * 이것만 받으므로, 정책을 건너뛰고 저장하는 길이 타입으로 막힌다.
     *
     * <p>[JA] 新しいパスワードがポリシー(長さ · 漏洩リスト)を通ったという証 — acceptNewPassword だけが作る。保存する applyNewPassword はこれしか受け取らないので、ポリシーを飛ばして保存する道が型で塞がれる。
     */
    static final class AcceptedPassword {
        private final String raw;

        private AcceptedPassword(String raw) {
            this.raw = raw;
        }

        @Override
        public String toString() {
            return "AcceptedPassword[***]";
        }
    }

    /**
     * 새 비밀번호의 정책 — <b>트랜잭션 밖에서</b> 부른다(유출 확인은 외부 호출이다, {@link #tx} 주석).
     *
     * <p>새 비밀번호는 가입 · 변경 · 재설정 · 관리자 경로 모두 여기를 지난다 — 길이를 여기서 보므로 빈 문자열이나(로그인 필터가 빈
     * 비밀번호를 거부해 본인이 잠긴다), 유출 확인이 판단하지 못할 때(fail-open)의 한 글자 비밀번호도 막힌다.
     * 유출 목록에 있으면 바꾸지 않는다(재설정 링크도 소진되지 않아 다시 시도할 수 있다).
     *
     * <p>[JA] 新しいパスワードの方針 — <b>トランザクションの外で</b>呼ぶ(漏洩確認は外部呼び出しだ、{@link #tx} のコメント)。
     *
     * <p>[JA] 🐛 パスワード方針が登録にしかなかった — 変更 · 再設定 · 管理者の経路は空文字列("")も受け取って保存し(ログインフィルターが
     * 空パスワードを拒否するので本人がロックアウトされた)、漏洩確認が判断できないと(fail-open)一文字のパスワードも通った。新しい
     * パスワードはすべてここを通る。漏洩リストにあれば変えない(再設定リンクも消費されないので再試行できる)。
     *
     * <p>[JA] 新しいパスワードの方針 — トランザクションの外で呼ぶ。新しいパスワードはすべてここを通る。
     */
    private AcceptedPassword acceptNewPassword(String rawPassword) {
        if (rawPassword == null || rawPassword.length() < PASSWORD_MIN || rawPassword.length() > PASSWORD_MAX) {
            throw new IllegalArgumentException("비밀번호는 6~40자로 입력해 주세요.");
        }
        breachedPasswordChecker.assertAcceptable(rawPassword);
        return new AcceptedPassword(rawPassword);
    }

    private void applyNewPassword(User user, AcceptedPassword accepted) {
        String rawPassword = accepted.raw;
        user.setPassword(passwordEncoder.encode(rawPassword));
        user.setPasswordChangedAt(java.time.LocalDateTime.now());
        userRepository.save(user);

        // 옛 세션 기록을 지운다. passwordChangedAt 이 그 세션을 이미 <b>쓸 수 없게</b>
        // 만들지만, 기록이 남아 있으면 다음 로그인이 "다중 로그인" 으로 보인다 —
        // 죽은 세션을 살아 있다고 말하는 셈이다.
        // [JA] 古いセッション記録を消す。passwordChangedAt がそのセッションを既に<b>使えなく</b>しているが、記録が残っていると次のログインが「多重ログイン」に見える — 死んだセッションを生きていると言うのと同じだ。
        sessionManager.removeSession(user.getEmail());
    }

    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public void updatePassword(Long userId, String password) {
        AcceptedPassword accepted = acceptNewPassword(password);   // 트랜잭션 밖 — 이유는 그대로 던진다 [JA] トランザクションの外 — 理由はそのまま投げる
        try {
            tx.executeWithoutResult(status -> {
                User user = userRepository.findById(userId)
                        .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));

                // 본인 변경 · 재설정과 같은 길(applyNewPassword)로 가고 모든 로그인을 끊는다 — 탈취된 계정을 관리자가 비밀번호로
                //    되찾을 때 공격자가 리프레시 토큰으로 계속 갱신하지 못하게.
                // [JA] 本人の変更 · 再設定と同じ道を通り、全ログインを切る — 攻撃者がリフレッシュで更新し続けられないように。
                applyNewPassword(user, accepted);
                endSessions(userId, "비밀번호 변경");
            });
        } catch (Exception e) {
            throw new RuntimeException("Failed to update password");
        }
    }

    /**
     * 비밀번호 재설정 링크를 보낸다.
     *
     * <p>🔒 <b>가입되지 않은 주소에도 조용히 성공한다.</b> 응답이 다르면 응답 코드만으로 그 주소의 가입 여부를 알 수 있다
     * ({@code resend-verification} 도 모든 경우에 같은 응답을 준다).
     *
     * <p>여기서 조용히 끝내는 것이 유일하게 맞는 선택이다 — 오타를 알려주는 편의보다
     * "이 주소가 이 서비스에 가입돼 있다"가 훨씬 값진 정보이고, 그 목록은 피싱의 재료가 된다.
     *
     * <p>[JA] パスワード再設定リンクを送る。
     * <p>🔒 <b>登録されていないアドレスにも黙って成功する。</b> 以前は orElseThrow(USER_NOT_FOUND) で、コントローラがそれを 500 に変えていた — 未登録は 500、登録済みは 200。
     * <b>応答コードだけでそのアドレスの登録有無が分かった。</b> 同じリポジトリの resend-verification はこの漏洩を防ぐため全ケースで同じ応答を返すのに、肝心のパスワード検索が穴だった。
     * <p>ここで黙って終えるのが唯一正しい選択である — タイプミスを知らせる便利さより「このアドレスがこのサービスに登録されている」の方がはるかに価値のある情報で、その一覧はフィッシングの材料になる。
     */
    @Override
    @Transactional
    public void generatePasswordResetToken(String email) {
        User user = userRepository.findByEmail(email).orElse(null);
        if (user == null) {
            // 로그에만 남긴다. 호출자는 성공과 구분할 수 없어야 한다.
            // [JA] ログにだけ残す。呼び出し側は成功と区別できてはならない。
            log.debug("비밀번호 재설정 요청이지만 가입되지 않은 주소다");
            return;
        }

        // 아웃박스에 적는다 — 토큰은 릴레이가 보낼 때 만든다(issuePasswordResetToken, 4단계 ⑤). Kafka 가 흔들려도 릴레이가 다시
        // 보내므로 메일이 사라지지 않는다. 응답 시간은 가입 여부와 상관없이 같다(행 하나를 쓸 뿐 — 발행을 기다리지 않는다).
        // [JA] アウトボックスに書く — トークンはリレーが送るときに作る。Kafka が揺れてもリレーが再送するのでメールは消えない。
        userOutboxHelper.recordPasswordResetMail(user);
        log.info("비밀번호 재설정 메일 요청: userId={}", user.getUserId());
    }

    @Override
    @Transactional
    public String issuePasswordResetToken(User user) {
        String token = UUID.randomUUID().toString();
        // 1시간(docs/68 §15) — 길수록 메일함이 털렸을 때 쓸 수 있는 시간이 길다. 메일은 보통 몇 분 안에 온다.
        // [JA] 1 時間(docs/68 §15) — 長いほどメールボックスを乗っ取られたときに使える時間が長い。メールは普通数分以内に届く。
        Instant expiryDate = Instant.now().plus(passwordResetTtl);

        // 🔒 같은 행을 재사용한다 — 사용자당 살아 있는 링크가 하나여야 한다. 요청마다 새 행을 넣으면
        //    메일함이 털렸을 때 고를 수 있는 유효 링크가 그만큼 는다. (V10 이 user_id 에 UNIQUE 를 걸어 두 번째 행 자체를 막는다.)
        // [JA] 🔒 同じ行を再利用する — ユーザーあたり生きたリンクは一つであるべき。リクエストごとに新しい行を入れると
        //      メールボックスを乗っ取られたとき選べる有効リンクがその分増える。(V10 が user_id に UNIQUE をかけて二行目自体を防ぐ。)
        PasswordResetToken resetToken = passwordResetTokenRepository.findByUser(user)
                .orElseGet(() -> new PasswordResetToken(token, expiryDate, user));
        resetToken.refresh(token, expiryDate);
        passwordResetTokenRepository.save(resetToken);
        // ⚠️ 원문은 메일 링크에만 — 로그에 남기지 않는다. [JA] 原文はメールのリンクにだけ。
        return token;
    }

    /**
     * 재설정 링크로 비밀번호를 바꾼다.
     *
     * <p>🔒 조회는 <b>해시로</b> 한다. 저장된 값이 해시이므로 원문을 그대로 찾으면 아무것도
     * 걸리지 않는다 — 해싱을 넣으면서 이 줄을 빠뜨리면 재설정이 통째로 죽는다.
     *
     * <p>바꾼 뒤 토큰을 소진 처리하고, {@code passwordChangedAt} 으로 기존 세션을 끊는다.
     * 비밀번호를 되찾는 사람의 절반은 <b>계정을 도둑맞아서</b> 오는데, 그때 공격자의 세션이
     * 살아 있으면 되찾은 것이 아니다.
     *
     * <p>[JA] 再設定リンクでパスワードを変える。
     * <p>🔒 検索は<b>ハッシュで</b>行う。保存値がハッシュなので原文のまま探しても何も当たらない — ハッシュ化を入れながらこの行を漏らすと再設定が丸ごと死ぬ。
     * <p>変えた後トークンを使用済みにし、passwordChangedAt で既存セッションを切る。パスワードを取り戻しに来る人の半分は<b>アカウントを盗まれて</b>来るのであり、そのとき攻撃者のセッションが生きていれば取り戻したことにならない。
     */
    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public void resetPassword(String token, String newPassword) {
        // ① 링크부터 — 유효하지 않으면 유출 확인(외부 호출)까지 가지 않는다(인증 없는 경로가 HIBP 호출을 만들지 않게).
        // [JA] ① リンクから — 無効なら漏洩確認(外部呼び出し)まで行かない(認証のない経路が HIBP 呼び出しを生まないように)。
        validResetToken(token);
        // ② 정책 · 유출 확인 — 트랜잭션 밖
        // [JA] ② ポリシー · 漏洩確認 — トランザクションの外
        AcceptedPassword accepted = acceptNewPassword(newPassword);
        // ③ 다시 확인하고 바꾼다 — ① 과 ③ 사이에 같은 링크가 쓰였을 수 있다.
        // [JA] ③ もう一度確認して変える — ① と ③ の間に同じリンクが使われたかもしれない。
        tx.executeWithoutResult(status -> resetInTransaction(validResetToken(token), accepted));
    }

    private PasswordResetToken validResetToken(String token) {
        PasswordResetToken resetToken = passwordResetTokenRepository
                .findByToken(PasswordResetToken.hash(token))
                .orElseThrow(() -> new RuntimeException("유효하지 않은 링크입니다. 비밀번호 찾기를 다시 요청해 주세요."));

        if (resetToken.isUsed())
            throw new RuntimeException("이미 사용된 링크입니다. 비밀번호 찾기를 다시 요청해 주세요.");

        if (resetToken.getExpiryDate().isBefore(Instant.now()))
            throw new RuntimeException("링크의 유효기간이 지났습니다. 비밀번호 찾기를 다시 요청해 주세요.");
        return resetToken;
    }

    private void resetInTransaction(PasswordResetToken resetToken, AcceptedPassword accepted) {
        User user = resetToken.getUser();
        applyNewPassword(user, accepted);
        // 메일의 링크를 눌렀다 = 그 주소의 주인이다. 소셜 연결 때 이 비밀번호를 "확인된 적 없음" 으로 다루지 않게(docs/68 §15).
        // [JA] メールのリンクを押した = そのアドレスの持ち主である。ソーシャル連携のときこのパスワードを「確認されたことがない」として扱わないように(docs/68 §15)。
        user.setEmailVerified(true);
        userRepository.save(user);

        resetToken.markUsed();
        passwordResetTokenRepository.save(resetToken);

        // 모든 로그인을 끊는다 — passwordChangedAt 만으로는 리프레시만 막히고 액세스 토큰(15분)과 채팅 · 알림 연결이 남는다.
        //    비밀번호를 되찾는 사람의 상당수는 계정을 도둑맞아서 온다 — 그때 공격자를 바로 내보내야 한다. 그리고 알린다
        //    (본인이 요청하지 않은 재설정이면 메일함이 털렸다는 뜻이다).
        // [JA] 全ログインを切り、知らせる — passwordChangedAt だけではアクセストークン(15 分)とチャット · 通知の接続が残る。
        int revoked = refreshTokenService.revokeAll(user.getUserId());
        securityAlertProducer.publishAccountEvent(user.getUserId(), user.getEmail(),
                com.project.userservice.message.producer.SecurityAlertProducer.ALERT_PASSWORD_RESET, null);
        log.info("비밀번호 재설정 완료: userId={}, 끊은 로그인={}", user.getUserId(), revoked);
    }

    @Override
    @Transactional(readOnly = true)
    public User findByEmail(String email) {
        return userRepository.findByEmailWithRoles(email).        
        orElse(null);
    }

    @Override
    @Transactional(readOnly = true)
    public User findById(Long userId) {
        return userRepository.findById(userId).
        orElse(null);
    }

    @Override
    public User registerOAuthUser(User user) {
        if (user.getPassword() != null)
            user.setPassword(passwordEncoder.encode(user.getPassword()));
        return userRepository.save(user);
    }

    @Override
    public User getUser(final String verificationToken) {
        final VerificationToken token = tokenRepository.findByToken(verificationToken);
        if (token != null) {
            return token.getUser();
        }
        return null;
    }

    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public User registerNewUserAccount(SignupRequest request) {

        // 유출 · 흔한 비밀번호로는 가입하지 않는다(docs/68 §18) — 다른 사이트에서 샌 목록을 그대로 넣는 크리덴셜 스터핑의 재료다.
        // 트랜잭션 밖에서(외부 호출 — tx 주석). 계정 · 가입 이벤트(아웃박스, MANDATORY)는 아래 한 트랜잭션이다.
        // [JA] 漏洩 · ありふれたパスワードでは登録しない(docs/68 §18) — 他サイトから漏れたリストをそのまま入れるクレデンシャルスタッフィングの材料である。
        //      トランザクションの外で(外部呼び出し — tx のコメント)。アカウント · 登録イベント(アウトボックス、MANDATORY)は下の一つのトランザクション。
        breachedPasswordChecker.assertAcceptable(request.getPassword());
        return tx.execute(status -> createAccount(request));
    }

    /**
     * 가입 + 확인 메일 의도를 한 트랜잭션에(docs/93 ③ 2단계) — 계정과 메일 행이 함께 커밋되고, 릴레이가 보낼 때까지 다시 보낸다
     * (발행 실패로 메일이 사라지지 않는다, docs/29 §5). 옛 /public/signup(화면이 쓰지 않는다)은 메일 없이 {@link #registerNewUserAccount}.
     * [JA] 登録 + 確認メールの意図を一つのトランザクションで。リレーが送れるまで再送するので、発行失敗でメールは消えない。
     */
    @Override
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public User registerNewUserAccountWithConfirmationMail(SignupRequest request, java.util.Locale locale) {
        return registerNewUserAccountWithConfirmationMail(request, locale, false);
    }

    @Override
    public User registerNewUserAccountWithConfirmationMail(SignupRequest request, java.util.Locale locale, boolean synthetic) {
        breachedPasswordChecker.assertAcceptable(request.getPassword());
        return tx.execute(status -> {
            User saved = createAccount(request, synthetic);
            userOutboxHelper.recordRegistrationMail(saved, locale);
            return saved;
        });
    }

    @Override
    @Transactional
    public void requestVerificationMail(User user, java.util.Locale locale) {
        userOutboxHelper.recordRegistrationMail(user, locale);
    }

    private User createAccount(SignupRequest request) {
        return createAccount(request, false);
    }

    private User createAccount(SignupRequest request, boolean synthetic) {
        // Create new user's account
        User user = new User(request.getUsername(),
                request.getEmail(),
                passwordEncoder.encode(request.getPassword()));

        Set<String> strRoles = request.getRole();
        Role role;

        // ⚠️ 회원가입으로 받는 역할은 **언제나 ROLE_USER 다.**
        //
        // 이 엔드포인트는 /api/auth/public/register — **무인증 공개 경로**다. 본문의 role 을 따르면
        // 누구나 { "role": ["admin"] } 한 번으로 관리자가 된다(docs/34). 그래서 본문의 role 은 무시한다.
        //
        // 관리자 승격은 DB 에서 사람이 한다(docs/34 의 UPDATE 문). 승격 API 를 만든다면
        // 그때는 반드시 인증된 관리자만 호출할 수 있는 별도 경로여야 한다.
        // [JA] ⚠️ 会員登録で得るロールは**常に ROLE_USER である。**
        //      以前はリクエスト本文の role が "admin" なら ROLE_ADMIN をそのまま与えていた。ところがこのエンドポイントは /api/auth/public/register — **認証なしの公開経路**だ。
        //      つまり誰でも上の POST 一回で管理者になれた。カタログ書き込みを ROLE_ADMIN で施錠したことが丸ごと無意味になる穴だった(docs/34)。
        //      管理者への昇格は DB で人が行う(docs/34 の UPDATE 文)。昇格 API を作るなら、そのときは必ず認証済み管理者だけが呼べる別経路にすること。
        if (strRoles != null && !strRoles.isEmpty()) {
            // 이메일은 남기지 않는다(보안 경로 로그에는 userId 만, 이 시점에는 아직 없다).
            // [JA] メールは残さない(セキュリティ経路のログには userId だけ、この時点ではまだない)。
            log.warn("회원가입 요청이 역할을 지정했다 — 무시하고 ROLE_USER 로 만든다.");
        }
        role = roleRepository.findByRoleName(AppRole.ROLE_USER)
                .orElseThrow(() -> new IllegalStateException(
                        "users.roles 에 ROLE_USER 가 없습니다. 마이그레이션 V3__seed_roles.sql 이"
                                + " 적용됐는지 확인하세요 — 이 행이 없으면 회원가입이 아무도 되지 않습니다."));

        // ⚠️ 역할과 아무 상관 없는 계정 초기화라 조건 없이 실행한다 — 프론트엔드는 role 을 보내지 않으므로
        //    `strRoles` 에 묶으면 만료일과 가입 방식이 빈 사용자가 만들어진다.
        // [JA] ⚠️ 役割とは無関係なアカウント初期化なので無条件に実行する — フロントエンドは role を送らないので、
        //      `strRoles` に結びつけると有効期限と登録方式が空のユーザーができる。
        user.setAccountNonLocked(true);
        user.setAccountNonExpired(true);
        user.setCredentialsNonExpired(true);
        user.setCredentialsExpiryDate(LocalDate.now().plusYears(1));
        user.setAccountExpiryDate(LocalDate.now().plusYears(1));
        user.setTwoFactorEnabled(false);
        // 합성 고객은 열쇠를 확인한 가입에서만(docs/133 §5-1) — 집계 · 세그먼트가 이 값으로 뺀다.
        // [JA] 合成顧客はキーを確かめた登録でだけ — 集計 · セグメントがこの値で外す。
        user.setSignUpMethod(synthetic ? User.SYNTHETIC_SIGN_UP_METHOD : "email");

        // ⚠️ User 엔티티의 enabled 기본값은 true 다 — 여기서 정하지 않으면 메일 인증이 아무것도 막지 않는다
        //    (verifyRegistration → setEnabled(true) 가 의미를 가지려면 그 전에 false 여야 한다).
        //
        //    끄고 켜는 스위치로 둔 이유는 메일 발송 여부에 의존하기 때문이다. 자세한
        //    내용은 필드 선언부와 application-local.yml 주석 참조.
        // [JA] ⚠️ User エンティティの enabled 既定値は true。そのため誰もこの値に触れていなかった間**メール認証は何も止めていなかった** — 確認リンクを押さなくてもログインでき、
        //      他人のメールアドレスで登録してもそのまま使えた。認証確認コード(verifyRegistration → setEnabled(true))は既にあったが、通過前から true なので意味がなかった。
        //      オンオフのスイッチにした理由はメール送信の有無に依存するからだ。詳細はフィールド宣言部と application-local.yml のコメント参照。
        user.setEnabled(!requireEmailVerification);
        if (requireEmailVerification) {
            log.info("가입 계정을 비활성으로 만든다 — 확인 메일의 링크로 활성화된다.");
        }

        user.setRole(role);

        User saved = userRepository.save(user);

        // 🔴 가입 확정 이벤트를 **여기서** 적는다 — 같은 트랜잭션이다(docs/48 ②·④).
        //
        //    확인 링크(validateAndGetUser)가 아니라 가입 시점에 적는다 — `require-email-verification` 기본값이
        //    **false** 라 확인 링크를 누를 일이 없다. 이 이벤트가 없으면 order 의 주문자 행(docs/47) · chat_member ·
        //    가입 축하 쿠폰이 생기지 않는다.
        //
        //    가입 시점에 적으므로 인증 설정과 무관하게 언제나 발행된다. 인증을 켠 환경
        //    에서는 미인증 계정에도 행이 생기는데, 그 계정은 로그인 자체가 안 되므로
        //    해가 없다 — 반대로 "계정은 있는데 하위 서비스에는 없는" 상태가 훨씬 나쁘다.
        //
        //    ⚠️ 나중에 인증 여부를 하위 서비스가 알아야 하면 UserCreatedRequest 에
        //       emailVerified 를 더한다. 이벤트 스키마(Avro 매핑) + 소비자 셋을 함께
        //       고쳐야 한다(docs/48 ④).
        // [JA] 🔴 登録確定イベントを**ここで**書く — 同じトランザクション(docs/48 ②·④)。
        //      確認リンク(validateAndGetUser)ではなく登録時点で書く — `require-email-verification` の既定値が **false** なので
        //      確認リンクを押すことがない。このイベントがないと order の注文者行(docs/47) · chat_member · 登録お祝いクーポンができない。
        //      登録時点で書くので認証設定に関係なく常に発行される。認証を有効にした環境では未認証アカウントにも行ができるが、
        //      そのアカウントはログイン自体ができないので害はない — 逆に「アカウントはあるのに下流サービスにはない」状態のほうがずっと悪い。
        //      ⚠️ 後で下流サービスが認証の有無を知る必要が出たら UserCreatedRequest に emailVerified を足す。イベントスキーマ(Avro
        //      マッピング) + 消費者三つを一緒に直す必要がある(docs/48 ④)。
        userOutboxHelper.recordUserCreated(saved);

        return saved;
    }

    @Override
    public GoogleAuthenticatorKey generate2FASecret(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        GoogleAuthenticatorKey key = totpService.generateSecret();
        user.setTwoFactorSecret(key.getKey());
        userRepository.save(user);
        return key;
    }

    /**
     * 코드가 맞고, 그 시간 구간의 코드가 <b>아직 쓰이지 않았으면</b> true(docs/68 §14).
     *
     * <p>쓴 구간을 기억하지 않으면 같은 6자리를 약 90초 동안 몇 번이고 쓸 수 있다(피싱 중계 · 어깨 너머).
     */
    // [JA] コードが合い、その時間区間のコードがまだ使われていなければ true。同じ 6 桁を約 90 秒の間に再使用させない。
    @Override
    public boolean validate2FACode(Long userId, int code) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        java.util.OptionalLong step = totpService.matchedStep(user.getTwoFactorSecret(), code, System.currentTimeMillis());
        return step.isPresent() && totpReplayGuard.claim(userId, step.getAsLong());
    }

    /*
     * 로그인 중의 2FA 변경은 확인을 거친다(docs/68 §14).
     *   · 끄려면 지금 코드가 맞아야 한다 — 남은 세션 · 탈취한 세션 하나로 2FA 를 끄고 계정을 가져가지 못하게.
     *   · 켜져 있으면 다시 설정할 수 없다(끄고 켠다) — 공격자가 비밀을 자기 앱으로 바꿔 끼우지 못하게.
     * 틀린 시도는 세어 막고, 바뀌면 주인에게 알린다.
     * [JA] ログイン中の 2FA 変更は確認を経る。無効化には現在のコードが要り、有効なら再設定できず(無効化して有効化)、
     *      失敗を数えて止め、変わったら持ち主に知らせる。
     */
    @Override
    public TwoFactorChange start2FASetup(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        return user.isTwoFactorEnabled() ? TwoFactorChange.ALREADY_ENABLED : TwoFactorChange.OK;
    }

    @Override
    public TwoFactorChange confirm2FASetup(Long userId, int code) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        if (user.isTwoFactorEnabled()) {
            return TwoFactorChange.ALREADY_ENABLED;
        }
        TwoFactorChange checked = checkCode(user, code);
        if (checked != TwoFactorChange.OK) {
            return checked;
        }
        enable2FA(userId);
        securityAlertProducer.publishTwoFactorChanged(userId, user.getEmail(), true);
        return TwoFactorChange.OK;
    }

    @Override
    public TwoFactorChange disable2FA(Long userId, int code) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        if (!user.isTwoFactorEnabled()) {
            return TwoFactorChange.NOT_ENABLED;
        }
        TwoFactorChange checked = checkCode(user, code);
        if (checked != TwoFactorChange.OK) {
            return checked;
        }
        // 비밀도 지운다 — 남겨 두면 다시 켤 때 이전 앱의 코드가 그대로 맞는다.
        // [JA] 秘密も消す — 残しておくと再び有効にしたとき以前のアプリのコードがそのまま合う。
        user.setTwoFactorEnabled(false);
        user.setTwoFactorSecret(null);
        userRepository.save(user);
        securityAlertProducer.publishTwoFactorChanged(userId, user.getEmail(), false);
        return TwoFactorChange.OK;
    }

    /*
     * 로그인 2단계의 코드는 관리 경로와 같은 사용자별 칸에서 센다(docs/68 §15) — 대기 토큰마다 세면 다시 로그인할 때마다 한도가
     *    새로 생겨, 비밀번호를 아는 공격자에게는 사실상 무제한이 된다. 한도에 닿는 순간 한 번 알린다 — 비밀번호가 샜다는 신호다.
     * [JA] ログイン 2 段階のコードはユーザー単位で数える — 待機トークンごとだと再ログインのたびに上限が戻る。上限に達した瞬間に一度知らせる。
     */
    @Override
    public TwoFactorChange verifyLoginTwoFactor(Long userId, int code) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        if (!user.isTwoFactorEnabled()) {
            return TwoFactorChange.NOT_ENABLED;
        }
        return checkCode(user, code);
    }

    private TwoFactorChange checkCode(User user, int code) {
        Long userId = user.getUserId();
        // 🔒 시도를 **검증하기 전에** 원자적으로 센다(INCR) — 읽고 → 검증하고 → 틀리면 더하면, 동시에 보낸 코드 수백 개가 모두
        //    "잠기지 않음" 을 읽고 검증된다. 한도를 넘은 시도는 검증하지 않는다. 맞으면 아래에서 지운다.
        // [JA] 試行を検証の前に原子的に数える — 読む → 検証 → 失敗なら加算だと、同時に数百のコードを試せる。
        long attempt = totpReplayGuard.reserveAttempt(userId);
        if (attempt > totpReplayGuard.maxFailures()) {
            return TwoFactorChange.TOO_MANY_ATTEMPTS;
        }
        if (!validate2FACode(userId, code)) {
            long failures = attempt;
            log.info("2FA 코드 확인 실패: userId={}, 실패={}", userId, failures);
            if (failures == totpReplayGuard.maxFailures()) {
                securityAlertProducer.publishAccountEvent(userId, user.getEmail(),
                        com.project.userservice.message.producer.SecurityAlertProducer.ALERT_2FA_FAILURES, null);
            }
            return TwoFactorChange.INVALID_CODE;
        }
        totpReplayGuard.clearFailures(userId);
        return TwoFactorChange.OK;
    }

    @Override
    public void enable2FA(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        user.setTwoFactorEnabled(true);
        userRepository.save(user);
    }

    @Override
    public void disable2FA(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        user.setTwoFactorEnabled(false);
        userRepository.save(user);
    }

    /**
     * 사용자와 그에 딸린 토큰들을 지운다.
     *
     * <p>비밀번호 재설정 토큰은 재설정을 한 번도 요청하지 않은 사용자에게는 <b>없는 것이 정상</b>이다 — 있으면 지우고 없으면
     * 건너뛴다(없다고 예외를 던지면 대부분의 사용자를 지우지 못한다).
     *
     * <p>[JA] ユーザーとそれに付随するトークンを消す。
     * パスワード再設定トークンは再設定を一度も要求していないユーザーには<b>ないのが正常</b> — あれば消し、なければ飛ばす
     * (ないからと例外を投げると大半のユーザーを消せない)。
     */
    @Override
    @Transactional
    public void deleteUser(User user) {

        if (user == null) {
            return;
        }

        final VerificationToken verificationToken = tokenRepository.findByUser(user);
        if (verificationToken != null) {
            tokenRepository.delete(verificationToken);
        }

        // 없는 것이 정상이다 — 있으면 지우고 없으면 넘어간다.
        // [JA] ないのが正常 — あれば消し、なければ進む。
        passwordResetTokenRepository.findByUser(user)
                .ifPresent(passwordResetTokenRepository::delete);

        userRepository.delete(user);
    }

    /**
     * 확인 토큰을 만든다. <b>사용자당 한 행만</b> 유지한다.
     *
     * <p>재발송할 때마다 새 행을 넣으면 한 사용자에게 유효한 토큰이 여러 개 생기고, 옛 링크도 살아 있어
     * 메일함이 노출됐을 때 위험 창이 불필요하게 넓어진다.
     *
     * <p>[JA] 確認トークンを作る。<b>ユーザーあたり一行だけ</b>を保つ。
     * 再送のたびに新しい行を入れると一人のユーザーに有効なトークンが複数でき、古いリンクも生きていて
     * メールボックスが漏れたときの危険な窓が不必要に広がる。
     */
    @Override
    @Transactional
    public void createVerificationTokenForUser(User user, String rawToken) {
        final VerificationToken existing = tokenRepository.findByUser(user);

        if (existing != null) {
            existing.refresh(rawToken, verificationTokenTtl);
            tokenRepository.save(existing);
            return;
        }

        tokenRepository.save(new VerificationToken(rawToken, user, verificationTokenTtl));
    }

    /**
     * 재발송용 토큰을 새로 만들고 <b>원문</b>을 돌려준다.
     *
     * <p>DB 에는 해시만 남으므로 여기서 원문을 반환하지 않으면 메일에 실을 값을 다시 얻을
     * 방법이 없다. 호출부는 이 값을 메일로만 보내고 로그에 남기지 않아야 한다.
     *
     * <p>옛 토큰 문자열을 인자로 받지 않는다 — <b>재발송을 요청하는 사용자는 그 값을 모른다</b>
     * (메일이 오지 않아서 재발송하는 것이다).
     *
     * <p>[JA] 再送用トークンを新しく作り<b>原文</b>を返す。
     * DB にはハッシュしか残らないので、ここで原文を返さないとメールに載せる値を再び得る方法がない。
     * 呼び出し側はこの値をメールでだけ送り、ログに残してはならない。
     * 古いトークン文字列を引数に取らない — <b>再送を求めるユーザーはその値を知らない</b>(メールが来なかったから再送するのだ)。
     */
    @Override
    @Transactional
    public String regenerateVerificationToken(final User user) {
        final String rawToken = UUID.randomUUID().toString();
        createVerificationTokenForUser(user, rawToken);
        return rawToken;
    }

    // 확인 토큰의 판정은 validateAndGetUser 한 곳에만 둔다 — 같은 판정을 두 곳에 두면 한쪽만 고치게 된다.
    // [JA] 確認トークンの判定は validateAndGetUser 一か所にだけ置く — 同じ判定を二か所に置くと片方だけ直すことになる。

    @Override
    public List<String> getUsersFromSessionRegistry() {
        return sessionRegistry.getAllPrincipals()
                .stream()
                .filter((u) -> !sessionRegistry.getAllSessions(u, false)
                        .isEmpty())
                .map(o -> {
                    if (o instanceof User) {
                        return ((User) o).getEmail();
                    } else {
                        return o.toString();
                    }
                }).collect(Collectors.toList());
    }

    public UserProfileDto findUserWithAddresses(User user) {

        List<AddressDto> dtos = new ArrayList<>();
        for (ShippingAddress src : user.getShippingAddresses()) {
            AddressDto address = new AddressDto();
            AddressDto.deepCopyShippingAddressDto(address, src);
            address.setId(Long.toString(src.getShippingAddressId()));
            dtos.add(address);
        }

        UserProfileDto result = UserProfileDto.builder()
                .username(user.getUsername())
                .email(user.getEmail())
                .image(user.getImage())
                .addresses(dtos)
                .build();

        return result;

    }

    
    @Transactional(readOnly = true)
    public UserProfileDto findUserWithdefaultPaymentMethod(User user) {

        UserProfileDto result = UserProfileDto.builder()
                .username(user.getUsername())
                .email(user.getEmail())
                .image(user.getImage())
                .defaultPaymentMethod(user.getDefaultPaymentMethod())
                .build();

        return result;

    }

    /**
     * 인증 확정 직후의 마무리.
     *
     * <p>여기서 Kafka 로 직접 보내지 않는다 — 이 메서드는 {@code validateAndGetUser} 와 <b>다른 트랜잭션</b>이라
     * 발행이 실패하면 되돌릴 것이 없다(dual-write, docs/47).
     *
     * <p>이벤트 기록은 {@code validateAndGetUser} 가 <b>활성화와 같은 트랜잭션</b>에서
     * 한다({@link com.project.userservice.message.UserOutboxHelper}). 여기 남은 일은
     * SecurityContext 설정뿐이다.
     *
     * <p>[JA] 認証確定直後の後始末。
     * <p>🐛 <b>ここで Kafka に直接送っていた — それが dual-write だった。</b> 以前はこのメソッドに上の三行があった。アウトボックスは<b>作ってコメントアウト</b>されており、
     * 実際に動いていたのは非同期の kafkaTemplate.send だった。しかもこのメソッドは validateAndGetUser と<b>別のトランザクション</b>である — アカウント有効化は既にコミット済みなので、
     * 発行が失敗しても戻すものがない。実際にそうなり誰も気付かなかった(docs/47)。
     * <p>今はイベント記録を validateAndGetUser が<b>有効化と同じトランザクション</b>で行う(UserOutboxHelper)。ここに残った仕事は SecurityContext の設定だけ。
     */
    @Override        
    public void registerConfirmed(User user) throws JsonProcessingException {

        UserDetails userDetails = userDetailsService.loadUserByUsername(user.getEmail());

        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(userDetails,
                null,
                userDetails.getAuthorities());
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }
    
    public String updatePaymentMethod(String username, String paymentMethod) {

        Optional<User> user = userRepository.findByUsername(username);

        if (!user.isPresent())
            return null;

        user.get().setDefaultPaymentMethod(paymentMethod);

        if (userRepository.updateDefaultPaymentMethod(user.get().getUserId(), paymentMethod) > 0) {
            return paymentMethod;
        }
        return null;

    }

    /**
     * 확인 토큰을 검증하고 계정을 활성화한다.
     *
     * <p>규칙:
     *
     * <ul>
     *   <li><b>토큰을 해시로 조회한다.</b> 저장된 값이 해시이므로 입력도 같은 방식으로
     *       해싱해서 찾는다.</li>
     *   <li><b>실패해도 사용자 정보를 함께 돌려준다.</b> 재발송 안내를 하려면
     *       누구의 토큰이었는지 알아야 한다.</li>
     *   <li><b>이미 인증된 계정은 성공으로 취급한다.</b> 메일 스캐너나 사용자의 재클릭으로
     *       같은 링크가 두 번 열리는 일은 흔하다. 두 번째를 실패로 처리하면 멀쩡히 가입한
     *       사용자에게 오류 화면이 뜬다.</li>
     *   <li><b>만료된 토큰을 지우지 않는다.</b> 지워 버리면 "재발송" 화면에서 누구의
     *       토큰이었는지 알 수 없다. 만료분 정리는 스케줄러의 몫이다
     *       ({@code deleteAllExpiredSince}).</li>
     * </ul>
     *
     * <p>[JA] 確認トークンを検証しアカウントを有効化する。
     * <p>変わった点: <b>トークンをハッシュで検索する</b>(保存値がハッシュなので入力も同じ方式でハッシュして探す)。
     * <b>失敗してもユーザー情報を一緒に返す</b>(以前は失敗時 user の位置に null を入れ、呼び出し側(RegistrationController)がその値で deleteUser(...) を呼んで <b>NPE で爆発した</b>。再送案内をするには誰のトークンだったかも知る必要がある)。
     * <b>既に認証済みのアカウントは成功として扱う</b>(メールスキャナやユーザーの再クリックで同じリンクが二回開かれるのはよくある。二回目を失敗にすると正常に登録したユーザーにエラー画面が出る)。
     * <b>期限切れトークンを消さない</b>(消すと「再送」画面で誰のトークンだったか分からない。期限切れの片付けはスケジューラの役目 — deleteAllExpiredSince)。
     */
    @Override
    @Transactional
    public VerificationResult validateAndGetUser(String token) {

        if (token == null || token.isBlank()) {
            return new VerificationResult(TOKEN_INVALID, null);
        }

        final VerificationToken verificationToken =
                tokenRepository.findByToken(VerificationToken.hash(token));

        if (verificationToken == null) {
            return new VerificationResult(TOKEN_INVALID, null);
        }

        final User user = verificationToken.getUser();

        // 이미 활성화된 계정이면 몇 번을 눌러도 성공이다(멱등).
        //
        // 그래도 emailVerified 는 켠다 — 기본값(require-email-verification=false)은 가입 즉시 enabled 라 **모든** 사용자가 이
        //    길로 온다. 켜지 않으면 링크로 주소를 증명한 사용자도 "확인된 적 없음" 으로 남아, 같은 주소로 소셜 로그인할 때
        //    SocialAccountLinker 가 비밀번호를 지우고 세션을 끊는다. 토큰은 지우지 않는다 — 메일 스캐너가 먼저
        //    열어도 사용자의 클릭이 실패하지 않게(이 계정에서 토큰이 할 수 있는 일은 이 표시를 켜는 것뿐이다).
        // [JA] ここでも emailVerified を立てる — 既定ではすべての利用者がこの経路を通り、立てないとリンクで証明しても未確認のままになる。
        if (user != null && user.isEnabled()) {
            if (!user.isEmailVerified() && !verificationToken.isExpired()) {
                user.setEmailVerified(true);
                userRepository.save(user);
            }
            return new VerificationResult(TOKEN_VALID, user);
        }

        if (verificationToken.isExpired()) {
            // 계정도 토큰도 지우지 않는다 — 사용자는 재발송으로 복구할 수 있어야 한다.
            // [JA] アカウントもトークンも消さない — ユーザーは再送で復旧できなければならない。
            return new VerificationResult(TOKEN_EXPIRED, user);
        }

        user.setEnabled(true);
        // 메일의 링크를 눌렀다 = 주소의 주인이다(docs/68 §15 — 소셜 연결이 이 값을 본다).
        // [JA] メールのリンクを押した = アドレスの持ち主である(docs/68 §15 — ソーシャル連携がこの値を見る)。
        user.setEmailVerified(true);
        userRepository.save(user);

        // ⚠️ user-created 이벤트는 여기가 아니라 **가입 시점**에 적는다
        //    (registerUserAccount 주석 참조). 여기 두면 require-email-verification 이
        //    꺼진 환경에서 이 경로를 아무도 지나지 않아 이벤트가 영영 발행되지 않는다.
        // [JA] ⚠️ user-created イベントはここではなく<b>登録時点</b>で書く(registerUserAccount のコメント参照)。
        //      ここに置くと require-email-verification が無効な環境ではこの経路を誰も通らず、イベントが永遠に発行されない。

        // 토큰은 1회용이다. 활성화에 성공했으면 즉시 버려 재사용을 막는다.
        // [JA] トークンは一回用。有効化に成功したら即座に捨てて再利用を防ぐ。
        tokenRepository.delete(verificationToken);

        return new VerificationResult(TOKEN_VALID, user);
    }
}
