package com.project.userservice.service;

import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.project.common.constants.StatusMessages;
import com.project.userservice.message.producer.SecurityAlertProducer;
import com.project.userservice.model.User;
import com.project.userservice.model.redis.RefreshToken;
import com.project.userservice.repository.jpa.UserRepository;
import com.project.userservice.repository.redis.RefreshTokenRepository;
import com.project.userservice.security.jwt.JwtUtils;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * 리프레시 토큰 — 발급 · <b>회전</b> · 재사용 감지 · 묶음 끊기(docs/68).
 *
 * <h3>규칙</h3>
 *
 * <ul>
 *   <li><b>회전</b> — 갱신할 때 옛 토큰을 비교 후 삭제한다(Redis Lua, 원자적). 한 토큰은 한 번만 쓸 수 있다.</li>
 *   <li><b>묶음</b> — 로그인할 때 묶음 id 를 만들고, 갱신한 토큰은 같은 묶음을 잇는다(JWT {@code fam}).</li>
 *   <li><b>재사용 감지</b> — 서명 · 만료가 멀쩡한데 이미 회전된 토큰이 오면, 누군가 토큰을 복사해 간 것이다. <b>묶음 전체를 끊는다</b>
 *       — 탈취한 쪽도 정상 사용자도 다시 로그인해야 한다. 어느 쪽이 도둑인지 서버는 모르므로, 둘 다 끊는 것이 표준이다(RFC 9700 §4.14.2).</li>
 *   <li><b>동시 갱신 유예</b> — 탭 두 개가 같은 토큰으로 거의 동시에 갱신하면 두 번째는 재사용처럼 보인다. 회전 직후 {@code grace-ms}
 *       동안은 옛 토큰에 <b>방금 발급한 새 토큰</b>을 돌려준다(새로 만들지 않는다).</li>
 *   <li><b>로그아웃 = 묶음 끊기.</b></li>
 *   <li><b>회전 이전 토큰(fam 없음)은 받지 않는다</b> — 묶음이 없어 끊을 수 없는 토큰이다.</li>
 * </ul>
 */
// [JA] リフレッシュトークン — 発行・ローテーション・再利用検知・ファミリー切断。比較して削除(Lua・原子的)、
//      ファミリー(JWT fam)、再利用なら家族ごと切断(RFC 9700 §4.14.2)、同時更新の猶予、ログアウト = ファミリー切断、fam のない旧トークンは拒否。
@Transactional
@Slf4j
@Service
public class RefreshTokenService {

    /** 회전의 결과. 새 토큰은 ROTATED · GRACE 일 때만 있다. */
    // [JA] ローテーションの結果。新トークンは ROTATED · GRACE のときだけある。
    public enum Kind {
        /** 이 요청이 회전했다 — 새 토큰 */
        // [JA] このリクエストがローテーションした — 新トークン
        ROTATED,
        /** 동시 갱신 — 다른 요청이 방금 발급한 새 토큰을 돌려준다 */
        // [JA] 同時更新 — 別のリクエストが今発行した新トークンを返す
        GRACE,
        /** 이미 회전된 토큰이 다시 왔다 — 묶음을 끊었다 */
        // [JA] 既にローテーション済みのトークンがまた来た — 系列を切った
        REUSED,
        /** 끊긴 묶음의 토큰 */
        // [JA] 切られた系列のトークン
        REVOKED,
        /** 회전 이전에 발급된 토큰(fam 없음) — 다시 로그인 */
        // [JA] ローテーション以前に発行されたトークン(fam なし) — 再ログイン
        LEGACY,
        /** 최초 로그인부터 절대 수명(30일)이 지났다 — 다시 로그인(docs/68 §12) */
        // [JA] 最初のログインから絶対寿命(30 日)が過ぎた — 再ログイン(docs/68 §12)
        SESSION_ENDED,
        /** 저장된 값과 다르다 · 다른 요청이 회전 중인데 기다려도 끝나지 않았다 */
        // [JA] 保存値と違う · 別のリクエストがローテーション中で待っても終わらなかった
        REJECTED
    }

    /** 계수기 — Prometheus 에서는 {@code auth_refresh_total{result}}. {@code reused} 는 경보(RefreshTokenReuseDetected). */
    // [JA] カウンタ — Prometheus では auth_refresh_total{result}。reused はアラート(RefreshTokenReuseDetected)。
    static final String METRIC = "auth.refresh";
    /** 모든 기기에서 로그아웃 횟수 — Prometheus {@code auth_logout_all_total}. */
    // [JA] 全機器からのログアウト回数 — Prometheus auth_logout_all_total。
    static final String LOGOUT_ALL_METRIC = "auth.logout.all";

    /**
     * 경보가 {@code increase()} 로 보는 계수기를 기동 때 0 으로 만든다(B-101) — 처음 늘 때 생기면 첫 값이 이미 1 이라 increase() 가
     * 첫 사고를 0 으로 본다.
     * [JA] 警報が increase() で見るカウンターを起動時に 0 で作る — 初回の増加で生まれると最初の値が 1 で、increase() が初回を 0 と見る。
     */
    @jakarta.annotation.PostConstruct
    void registerAlertCounters() {
        for (Kind kind : Kind.values()) {
            meters.counter(METRIC, "result", kind.name().toLowerCase(java.util.Locale.ROOT));
        }
    }

    public record Rotation(Kind kind, String token) {
        public boolean ok() {
            return kind == Kind.ROTATED || kind == Kind.GRACE;
        }
    }

    private final RefreshTokenRepository refreshTokenRepository;
    private final UserRepository userRepository;
    private final JwtUtils jwtUtils;
    private final MeterRegistry meters;
    private final SecurityAlertProducer alerts;
    private final com.project.userservice.security.jwt.GraceTokenCipher graceCipher;
    private final long graceMs;
    private final long pendingWaitMs;

    public RefreshTokenService(RefreshTokenRepository refreshTokenRepository, UserRepository userRepository,
            JwtUtils jwtUtils, MeterRegistry meters, SecurityAlertProducer alerts,
            com.project.userservice.security.jwt.GraceTokenCipher graceCipher,
            @Value("${auth.refresh.grace-ms:20000}") long graceMs,
            @Value("${auth.refresh.pending-wait-ms:2000}") long pendingWaitMs) {
        this.refreshTokenRepository = refreshTokenRepository;
        this.userRepository = userRepository;
        this.jwtUtils = jwtUtils;
        this.meters = meters;
        this.alerts = alerts;
        this.graceCipher = graceCipher;
        this.graceMs = graceMs;
        this.pendingWaitMs = pendingWaitMs;
    }

    @Transactional(readOnly = true)
    public Optional<RefreshToken> findByUserId(String sessionId, String userId) {
        return refreshTokenRepository.findByUserId(sessionId, userId);
    }

    public void deleteByKey(String userId) {
        refreshTokenRepository.delete(userId);
    }

    /** 새 로그인 — 새 묶음. 끝난 묶음을 사용자 색인에서 치운다(로그인은 드물어 여기서 해도 싸다). */
    // [JA] 新規ログイン — 新しい系列。終わった系列をユーザー索引から片付ける(ログインは稀なのでここでやっても安い)。
    public RefreshToken createRefreshToken(Long userId) {
        return createRefreshToken(userId, JwtUtils.LoginProof.now(false));
    }

    /**
     * 새 로그인 — 어떤 인증을 거쳤는지 함께 적는다. 강한 인증(2단계 인증 · 패스키)이 아니면 관리자 역할을 받지 못한다(docs/141).
     * [JA] 新しいログイン — どの認証を通ったかも書く。強い認証でなければ管理者の役割を得られない。
     */
    public RefreshToken createRefreshToken(Long userId, JwtUtils.LoginProof proof) {
        refreshTokenRepository.pruneUserFamilies(userId);
        return createRefreshToken(userId, UUID.randomUUID().toString(), proof);
    }

    /**
     * 같은 묶음으로 발급하고, 묶음의 지금 세션으로 적는다.
     * <p>[JA] 同じ系列で発行し、系列の現在のセッションとして書く。
     *
     * @param proof 최초 로그인 시각과 강한 인증 여부 — 회전할 때는 받은 토큰의 값을 이어받는다(절대 수명, docs/68 §12 · docs/141)
     *     [JA] 最初のログイン時刻と強い認証かどうか — ローテーション時は受け取ったトークンの値を引き継ぐ(絶対寿命、docs/68 §12 · docs/141)
     */
    public RefreshToken createRefreshToken(Long userId, String familyId, JwtUtils.LoginProof proof) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException(StatusMessages.USER_NOT_FOUND));
        String token = jwtUtils.generateRefreshToken(user, familyId, proof);
        String sessionId = jwtUtils.getSessionIdFromJwtToken(token);

        RefreshToken refreshToken = new RefreshToken(sessionId, user.getEmail(), token);
        refreshTokenRepository.save(refreshToken);
        refreshTokenRepository.setFamilyCurrent(familyId, sessionId);
        refreshTokenRepository.addUserFamily(userId, familyId);
        return refreshToken;
    }

    /**
     * 갱신 — 받은 토큰을 회전한다. 서명 · 만료 · 종류 · 비밀번호 변경 확인은 호출자(컨트롤러)가 먼저 했다.
     *
     * <p>[JA] 更新 — 受け取ったトークンをローテーションする。署名 · 期限 · 種類 · パスワード変更の確認は呼び出し側(コントローラ)が先に済ませた。
     *
     *
     *
     * @param presented 쿠키로 받은 리프레시 토큰(서명 확인됨)
     *     [JA] クッキーで受け取ったリフレッシュトークン(署名確認済み)
     * @param userId    토큰 주인
     *     [JA] トークンの持ち主
     */
    // 트랜잭션 밖에서 — 유예를 기다리는 동안 DB 커넥션을 붙잡지 않는다(회전 판단은 Redis 에서 끝난다).
    // [JA] トランザクションの外で — 猶予を待つ間 DB コネクションを掴まない(ローテーションの判断は Redis で終わる)。
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public Rotation rotate(String presented, Long userId) {
        String familyId = jwtUtils.getFamilyIdFromJwtToken(presented);
        String sessionId = jwtUtils.getSessionIdFromJwtToken(presented);
        if (familyId == null || familyId.isBlank()) {
            return outcome(Kind.LEGACY, null, userId);
        }
        if (refreshTokenRepository.isFamilyRevoked(familyId)) {
            return outcome(Kind.REVOKED, null, userId);
        }
        // 절대 수명 — 토큰의 만료가 이미 "최초 로그인 + 30일" 로 잘려 있어 보통은 서명 검사에서 먼저 걸린다. 여기는 그 앞에서
        // 발급된 토큰(클레임 없음 → 발급 시각 기준)과 경계의 방어선이다. 묶음도 끊어 둔다.
        // [JA] 絶対寿命 — 期限が既に「最初のログイン + 30 日」で切られているので通常は署名検査で先に弾かれる。ここは防御線。
        JwtUtils.LoginProof proof = jwtUtils.getLoginProofFromJwtToken(presented);
        if (jwtUtils.isPastAbsoluteLifetime(proof.authTimeEpochSec())) {
            refreshTokenRepository.revokeFamily(familyId);
            return outcome(Kind.SESSION_ENDED, null, userId);
        }

        long r = refreshTokenRepository.rotate(sessionId, presented, graceMs);
        if (r == 1L) {
            RefreshToken next = createRefreshToken(userId, familyId, proof);
            // 유예 키에는 새 토큰의 암호문을 둔다 — 해시는 되돌릴 수 없어 두 번째 탭에 줄 수 없고, 원문은 두지 않는다(§10).
            // [JA] 猶予キーには新トークンの暗号文を置く — ハッシュは元に戻せず二つ目のタブに渡せないし、原文は置かない(§10)。
            refreshTokenRepository.completeGrace(sessionId, graceCipher.seal(sessionId, next.getToken()), graceMs);
            return outcome(Kind.ROTATED, next.getToken(), userId);
        }
        if (r == -1L) {
            // 같은 세션 키에 다른 값 — 정상 흐름에서는 생기지 않는다(세션 id 는 토큰마다 새로 만든다). 끊지 않고 거절만.
            // [JA] 同じセッションキーに別の値 — 正常な流れでは起きない(セッション id はトークンごとに新しく作る)。切らずに拒否だけ。
            return outcome(Kind.REJECTED, null, userId);
        }

        // 키가 없다 — 방금 다른 요청이 회전했거나(유예), 이미 쓴 토큰이 다시 왔다(재사용).
        // [JA] キーがない — 今別のリクエストがローテーションしたか(猶予)、使用済みトークンがまた来た(再利用)。
        String grace = awaitGrace(sessionId);
        if (grace != null && !RefreshTokenRepository.PENDING.equals(grace)) {
            String same = graceCipher.open(sessionId, grace);
            // 풀리지 않는다 = 위변조 · 다른 세션의 값 · 키가 바뀌었다. 재사용 증거는 아니다 — 끊지 않고 거절만.
            // [JA] 復号できない = 改ざん · 別セッションの値 · キーが変わった。再利用の証拠ではない — 切らずに拒否だけ。
            return same == null ? outcome(Kind.REJECTED, null, userId) : outcome(Kind.GRACE, same, userId);
        }
        if (RefreshTokenRepository.PENDING.equals(grace)) {
            // 다른 요청이 회전 중인데 기다려도 끝나지 않았다 — 도둑이라고 단정할 근거가 없다. 끊지 않는다.
            // [JA] 別のリクエストがローテーション中で待っても終わらなかった — 盗人と断定する根拠がない。切らない。
            return outcome(Kind.REJECTED, null, userId);
        }
        // "모든 기기에서 로그아웃" 과 부딪힌 경우 — 그쪽이 방금 이 묶음을 끊어 키가 사라진 것이다. 재사용이 아니다(알림 없음).
        // [JA] 「すべての端末からログアウト」と重なった場合 — 向こうがこのファミリーを切ったのでキーが消えた。再利用ではない。
        if (refreshTokenRepository.isFamilyRevoked(familyId)) {
            return outcome(Kind.REVOKED, null, userId);
        }
        refreshTokenRepository.revokeFamily(familyId);
        // 열려 있는 채팅 · 알림 연결도 끊는다 — 도둑이 이미 붙어 있으면 토큰 만료(최대 15분)까지 메시지를 받는다. 사용자 단위라 같은
        // 사람의 다른 기기도 닫히지만, 그 기기는 로그인이 살아 있어 갱신 뒤 조용히 다시 붙는다(docs/68 §9).
        // [JA] 開いているチャット · 通知接続も切る — 盗人が既に繋いでいればトークン期限(最大 15 分)までメッセージを受け取る。ユーザー単位なので
        //      同じ人の他の機器も閉じるが、その機器はログインが生きているので更新後に静かに繋ぎ直す(docs/68 §9)。
        refreshTokenRepository.cutoffLiveSessions(userId);
        // 계정 주인에게 알린다(앱 · 메일 · SMS, 수신 설정과 무관) — "로그인이 풀렸다" 를 보고 비밀번호를 바꾸게.
        // 주소는 DB 에서 — 토큰의 subject 를 믿지 않는다. 발행 실패는 응답을 바꾸지 않는다(프로듀서가 삼킨다).
        // [JA] アカウントの持ち主に知らせる(アプリ・メール・SMS、受信設定に関係なく)。宛先は DB から。
        userRepository.findById(userId)
                .ifPresent(u -> alerts.publishRefreshReuse(userId, u.getEmail(), familyId));
        return outcome(Kind.REUSED, null, userId);
    }

    /**
     * 이 브라우저의 로그인이 <b>언제 시작됐는가</b>(epoch 초) — 되돌릴 수 없는 동작의 "최근 로그인" 재인증에 쓴다(docs/68 §16).
     *
     * <p>쿠키의 리프레시 토큰이 서명 · 종류 · 만료가 맞고, 주인이 이 사용자이고, 그 묶음이 끊기지 않았을 때만 값을 준다.
     * 회전해도 {@code auth_time} 은 처음 로그인한 시각 그대로라, "몇 분 전에 비밀번호 · 소셜 · 2FA 를 거쳐 들어왔다" 를 뜻한다.
     */
    // [JA] このブラウザのログインがいつ始まったか(epoch 秒)。取り消せない操作の「最近のログイン」再認証に使う。
    public java.util.OptionalLong authTimeOf(String presented, User owner) {
        return loginProofOf(presented, owner == null ? null : owner.getEmail()).map(p -> java.util.OptionalLong.of(p.authTimeEpochSec()))
                .orElseGet(java.util.OptionalLong::empty);
    }

    /** {@link #authTimeOf} 와 같은 확인을 거친 로그인 근거 전체. [JA] 同じ確認を通したログインの根拠全体。 */
    public Optional<JwtUtils.LoginProof> loginProofOf(String presented, String ownerEmail) {
        if (presented == null || presented.isBlank() || ownerEmail == null) {
            return Optional.empty();
        }
        try {
            if (jwtUtils.validateJwtToken(presented) != com.project.common.constants.TokenStatus.VALID
                    || !jwtUtils.isRefreshTokenType(presented)
                    || !ownerEmail.equals(jwtUtils.getIdFromJwtToken(presented))) {
                return Optional.empty();
            }
            String familyId = jwtUtils.getFamilyIdFromJwtToken(presented);
            if (familyId == null || familyId.isBlank() || refreshTokenRepository.isFamilyRevoked(familyId)) {
                return Optional.empty();
            }
            return Optional.of(jwtUtils.getLoginProofFromJwtToken(presented));
        } catch (RuntimeException e) {
            // 깨진 · 만료된 토큰 — 재인증 근거가 아니다.
            // [JA] 壊れた · 期限切れのトークン — 再認証の根拠ではない。
            return Optional.empty();
        }
    }

    /** 로그아웃 — 그 토큰의 묶음 전체를 끊는다(회전 이전 토큰이면 그 키만). */
    // [JA] ログアウト — そのトークンの系列全体を切る(ローテーション以前のトークンならそのキーだけ)。
    public void revoke(String presented) {
        String familyId = jwtUtils.getFamilyIdFromJwtToken(presented);
        if (familyId != null && !familyId.isBlank()) {
            refreshTokenRepository.revokeFamily(familyId);
        }
        refreshTokenRepository.delete(jwtUtils.getSessionIdFromJwtToken(presented));
    }

    /**
     * 모든 기기에서 로그아웃 — 이 사용자의 모든 로그인 묶음을 끊는다(docs/68 §8).
     *
     * <p>끊긴 기기는 곧바로 로그인 화면으로 간다 — 게이트웨이가 {@code cutoffLiveSessions} 의 해제 시각보다 먼저 발급된 액세스
     * 토큰을 401 로 거절하고, 갱신은 묶음이 끊겨 실패한다(docs/57 §22). Redis 장애 때만 액세스 토큰 수명(최대 15분)까지다.
     *
     * @return 끊은 묶음 수(이미 끝난 것은 세지 않는다)
     */
    // [JA] すべての端末からログアウト — このユーザーの全ファミリーを切る。切られた端末は次の更新でログイン画面へ。
    //      手元のアクセストークンもゲートウェイが解除時刻で即座に拒否する(Redis 障害時のみ寿命 15 分まで)。
    public int revokeAll(Long userId) {
        int revoked = 0;
        for (String familyId : refreshTokenRepository.userFamilies(userId)) {
            if (!refreshTokenRepository.isFamilyRevoked(familyId)) {
                refreshTokenRepository.revokeFamily(familyId);
                revoked++;
            }
        }
        refreshTokenRepository.deleteUserFamilies(userId);
        // 해제 시각을 적는다 — 게이트웨이(HTTP)와 채팅 · 알림 연결(docs/68 §9) 모두 그 전 토큰을 곧바로 거절한다.
        // [JA] 解除時刻を書く — ゲートウェイ(HTTP)とチャット · 通知接続(docs/68 §9)の両方がそれ以前のトークンを即座に拒否する。
        refreshTokenRepository.cutoffLiveSessions(userId);
        meters.counter(LOGOUT_ALL_METRIC).increment();
        log.info("[auth] 모든 기기에서 로그아웃 — userId={} 끊은 로그인={}", userId, revoked);
        return revoked;
    }

    /** 유예 키가 PENDING 이면 새 토큰이 적힐 때까지 잠깐 기다린다(회전한 요청은 보통 수십 ms 안에 끝난다). */
    // [JA] 猶予キーが PENDING なら新トークンが書かれるまで少し待つ(ローテーションしたリクエストは普通数十 ms で終わる)。
    private String awaitGrace(String sessionId) {
        String grace = refreshTokenRepository.grace(sessionId);
        long deadline = System.currentTimeMillis() + pendingWaitMs;
        while (RefreshTokenRepository.PENDING.equals(grace) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            grace = refreshTokenRepository.grace(sessionId);
        }
        return grace;
    }

    private Rotation outcome(Kind kind, String token, Long userId) {
        meters.counter(METRIC, "result", kind.name().toLowerCase(java.util.Locale.ROOT)).increment();
        if (kind == Kind.REUSED) {
            // 토큰 · 이메일은 남기지 않는다 — 사용자 id 만(docs/51).
            // [JA] トークン · メールは残さない — ユーザー id だけ(docs/51)。
            log.warn("[auth] 리프레시 토큰 재사용 감지 — 묶음을 끊었다(탈취 의심). userId={}", userId);
        } else if (kind == Kind.REVOKED || kind == Kind.REJECTED) {
            log.info("[auth] 리프레시 토큰 거절 — {} userId={}", kind, userId);
        }
        return new Rotation(kind, token);
    }
}
