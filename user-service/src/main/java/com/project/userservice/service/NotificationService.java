package com.project.userservice.service;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.userservice.model.Notification;
import com.project.userservice.model.User;
import com.project.userservice.repository.jpa.NotificationRepository;
import com.project.userservice.security.jwt.JwtUtils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * SSE 구독과 알림 발송.
 *
 * <p><b>⚠️ 클래스 레벨 {@code @Transactional} 을 달지 말 것.</b> 달면 {@link #createEmitter}까지 트랜잭션 안에서 돈다.
 * SSE 요청은 <b>끝나지 않는 요청</b>이라, 그 트랜잭션이 잡은 커넥션이 연결이 살아 있는 내내 반납되지 않는다 —
 * 풀이 작으면 SSE 연결 몇 개로 <b>모든</b> DB 요청(로그인 포함)이 커넥션을 얻지 못한다.
 *
 * <p>그래서 트랜잭션은 <b>DB 를 실제로 만지는 메서드에만</b> 단다. 여기서는
 * {@link #sendNotification} 하나뿐이고, 그것도 짧게 끝난다.
 *
 * <p>[JA] SSE 購読と通知送信。
 * <p><b>⚠️ クラスレベルの @Transactional を付けないこと。</b> 以前は付いていて、そのため createEmitter までトランザクション内で動いた。SSE リクエストは<b>終わらないリクエスト</b>なので、
 * そのトランザクションが掴んだコネクションが接続が生きている間ずっと返却されなかった。プールが小さいと即障害になる。実測: SSE 接続 3 つ = HikariPool total=3, active=3, idle=0 →
 * その後<b>すべての</b> DB リクエストが "Could not open JPA EntityManager for transaction" で失敗した。ログインすらできなかった。症状(「ログインできない」)が原因(「SSE がコネクションを握っている」)からかなり遠い。
 * <p>しかもこのリークは長く潜伏していた — ゲートウェイの SSE ルートが誤って書かれており(/user-service/sse vs 実際の /api/sse)このメソッドに<b>到達すらしなかった</b>からだ。そのルートを直したデプロイで即座に爆発した。
 * <p>だからトランザクションは<b>DB を実際に触るメソッドだけ</b>に付ける。ここでは sendNotification 一つだけで、それも短く終わる。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationService {
    private final RedisTemplate<String, Object> redisTemplate;
    private final ObjectMapper objectMapper;
    
    private final Map<String, SseEmitter> userEmitters = new ConcurrentHashMap<>();
    // 보내기는 한도 있는 공용 실행기로(AsyncSseConfig 참조) — 여기서 스레드를 직접 만들지 않는다.
    // [JA] 送信は上限付きの共用実行器で(AsyncSseConfig 参照) — ここでスレッドを直接作らない。
    private final SseDispatcher sseDispatcher;

    private final NotificationRepository notificationRepository;

    private final JwtUtils jwtUtils;

    /** 로그인 해제 표시(common SessionRevocation)를 읽는다 — 문자열로 적히므로 문자열 템플릿으로. */
    // [JA] ログイン解除の印(common SessionRevocation)を読む — 文字列で書かれるので文字列テンプレートで。
    private final org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;

    /** 세션 → 사용자. 로그인 해제 알림은 사용자 단위로 온다(docs/68 §9). */
    // [JA] セッション → ユーザー。ログイン解除通知はユーザー単位で来る(docs/68 §9)。
    private final Map<String, Long> sessionUsers = new ConcurrentHashMap<>();

    /**
     * SSE 구독의 수명. 톰캣 기본(30초)은 너무 짧다 — 그 주기로 끊겼다 붙기를 반복한다.
     *
     * <p>무한(0)으로 두지 않는 이유: 어떤 이유로든 정리되지 않은 구독이 영원히 남는 것보다,
     * 넉넉한 상한을 두고 클라이언트가 조용히 재연결하게 두는 편이 안전하다. EventSource 는
     * 스트림이 닫히면 알아서 다시 붙는다.
     *
     * <p>[JA] SSE 購読の寿命。Tomcat 既定(30 秒)は短すぎる — その周期で切れては繋がるを繰り返す。
     * <p>無限(0)にしない理由: 何らかの理由で片付けられない購読が永遠に残るより、余裕のある上限を置いてクライアントに静かに再接続させる方が安全。EventSource はストリームが閉じれば自分で繋ぎ直す。
     */
    @Value("${app.sse.timeout-ms:1800000}")
    private long sseTimeoutMs;

    /**
     * SSE 구독을 연다.
     *
     * <p><b>⚠️ 세션 id 는 반드시 지역 변수여야 한다.</b> Spring 빈은 싱글턴이라 인스턴스 필드는
     * <b>모든 요청이 공유</b>한다 — 그러면 다른 사람의 이전 세션을 끊는 알림이 엉뚱한 사람에게 가고,
     * 아래 세 람다가 실행 시점에 남의 키를 지워 emitter 맵이 오염된다(살아 있는 구독이 사라지고 죽은 구독은 남는다).
     * 지역 변수로 두면 람다가 그 값을 캡처한다.
     *
     * <p>[JA] SSE 購読を開く。
     * <b>⚠️ セッション id は必ずローカル変数であること。</b>Spring ビーンはシングルトンなのでインスタンスフィールドは
     * <b>全リクエストが共有</b>する — すると他人の前のセッションを切る通知が見当違いの人に届き、下の三つのラムダが実行時に
     * 他人のキーを消して emitter マップが汚れる(生きた購読が消え死んだ購読が残る)。ローカル変数にすればラムダがその値をキャプチャする。
     */
    public SseEmitter createEmitter(String token) {

        final String sessionId = jwtUtils.getSessionIdFromJwtToken(token);
        final JwtUtils.LiveClaims live = jwtUtils.liveClaimsOf(token);

        // 🔒 로그인이 해제된 뒤의 옛 토큰으로는 다시 붙지 못한다(docs/68 §9). 닫기만 하면 옛 토큰으로 곧장 다시 붙는다.
        //    거절 대신 "Reauth" 를 한 번 보내고 닫는다 — 프론트는 토큰을 갱신하고, 로그인이 끊겼다면 갱신이 실패해 로그인 화면으로 간다.
        // [JA] 🔒 ログイン解除後の古いトークンでは再接続できない(docs/68 §9)。閉じるだけだと古いトークンですぐ繋ぎ直す。
        //      拒否の代わりに "Reauth" を一度送って閉じる — フロントはトークンを更新し、ログインが切れていれば更新が失敗してログイン画面へ行く。
        if (live.userId() != null && !com.project.common.security.SessionRevocation.allowed(
                stringRedisTemplate.opsForValue().get(com.project.common.security.SessionRevocation.cutoffKey(live.userId())),
                live.issuedAtEpochSec())) {
            SseEmitter refused = new SseEmitter(1_000L);
            try {
                refused.send(SseEmitter.event().name("notification").data(com.project.common.security.SessionRevocation.SSE_REAUTH));
            } catch (IOException ignored) {
                // 끊긴 브라우저 — 보낼 곳이 없다
                // [JA] 切れたブラウザ — 送り先がない
            }
            refused.complete();
            return refused;
        }

        // ⚠️ 인자 없는 `new SseEmitter()` 는 **컨테이너 기본 비동기 타임아웃**을 쓴다.
        //    톰캣 기본값이 30초라, 30초마다 AsyncRequestTimeoutException 으로 스트림이 닫히고
        //    브라우저에는 원인 없는 오류로 나타난다.
        //
        // 🔴 스트림은 <b>토큰 만료</b>를 넘기지 않는다(docs/68 §9) — 로그인이 끊긴 뒤에는 알림을 받지 않는다.
        //    프론트는 만료 10초 전에 갱신한 토큰으로 이미 새로 붙어 있으므로(Notification.js) 사용자에게는 보이지 않는다.
        //    [JA] ⚠️ 引数なしの `new SseEmitter()` は**コンテナ既定の非同期タイムアウト**を使う。
        //    Tomcat の既定値が 30 秒なので、30 秒ごとに AsyncRequestTimeoutException でストリームが閉じ、
        //    ブラウザには原因のないエラーとして現れた。実測で確認した症状である。
        //    🔴 ストリームは<b>トークンの有効期限</b>を超えない(docs/68 §9)— 以前は 30 分で、ログインが切れた後も最大 30 分通知を受けていた。
        //    フロントは期限 10 秒前に更新したトークンで既に張り直しているので(Notification.js)、ユーザーには見えない。
        //    [JA] ストリームはトークンの有効期限を超えない。フロントは期限 10 秒前に更新したトークンで既に張り直している。
        long untilExpiry = Math.max(1_000L, live.expiresAtEpochMs() - System.currentTimeMillis());
        SseEmitter emitter = new SseEmitter(Math.min(sseTimeoutMs, untilExpiry));
        userEmitters.put(sessionId, emitter);
        if (live.userId() != null) {
            sessionUsers.put(sessionId, live.userId());
        }

        // 람다가 **이 호출의** sessionId 를 캡처한다(위 주석 참조).
        // [JA] ラムダが**この呼び出しの** sessionId をキャプチャする(上のコメント参照)。
        emitter.onCompletion(() -> forget(sessionId, emitter));
        emitter.onTimeout(() -> forget(sessionId, emitter));
        emitter.onError((e) -> forget(sessionId, emitter));

           // SSE 연결이 성공적으로 이루어졌음을 알리는 초기 이벤트 전송
           // [JA] SSE 接続の成功を知らせる初期イベントの送信
        try {
            emitter.send(SseEmitter.event().name("init").data("connection established"));
            log.debug("SSE 구독 시작");
        } catch (IOException e) {
            log.error("Failed to send initial SSE event: {}", e.getMessage());
            emitter.completeWithError(e); // 예외 발생 시 Emitter 종료 [JA] 例外時に Emitter を終了
        }
        
        return emitter;
    }
    
    
    /**
     * 특정 <b>세션</b>에 알림을 보낸다.
     *
     * <p>대상 세션을 인자로 받는 이유: 배달은 {@code userEmitters.get(sessionId)} 로 이뤄진다.
     * 공유 필드에서 읽으면 같은 계정의 여러 세션 중 <b>어느 것에 갈지가 마지막 SSE 구독자에 따라 정해진다</b>
     * (다른 사용자의 세션일 수도 있다).
     *
     * <p>다중 로그인 차단이 대표적인 호출자다. "이전 세션을 끊는다"는 <b>그 이전 세션 id 를
     * 알고 있을 때만</b> 성립한다 — 계정만으로는 어느 것을 끊어야 할지 정할 수 없다.
     *
     * <p>[JA] 特定の<b>セッション</b>に通知を送る。
     * <p>対象セッションを引数で受ける理由: 配達は userEmitters.get(sessionId) で行われる。以前はこの値を共有フィールドから読んでいたので、同じアカウントの複数セッションのうち
     * <b>どれに行くかが最後の SSE 購読者で決まった</b>(他のユーザーのセッションのこともあった)。
     * <p>多重ログイン遮断が代表的な呼び出し元だ。「前のセッションを切る」は<b>その前のセッション id を知っているときだけ</b>成り立つ — アカウントだけではどれを切るか決められない。
     *
     *
     * @param userId    알림 소유자(감사·조회용)
     *     [JA] 通知の所有者(監査・検索用)
     * @param sessionId <b>배달 대상</b> 세션. null 이면 보내지 않는다
     *     [JA] <b>配達対象</b>のセッション。null なら送らない
     */
    @Transactional
    public void sendNotification(String userId, String sessionId, String message) {
        if (sessionId == null || sessionId.isBlank()) {
            // 대상이 없으면 조용히 아무에게나 보내는 것보다 안 보내는 편이 낫다.
            // [JA] 対象がなければ誰かに黙って送るより送らない方がよい。
            log.warn("알림 대상 세션이 없어 보내지 않는다: userId={}, message={}", userId, message);
            return;
        }
        Notification notification = new Notification(message, userId, sessionId);
        Notification savedNotification = notificationRepository.save(notification);
        publishNotification(savedNotification);
    }
    
    private void publishNotification(Notification notification) {
        Long num = redisTemplate.convertAndSend("sse", notification);
        // 구독자 수만 남긴다 — 세션 id 는 INFO 로 남기지 않는다.
        // [JA] 購読者数だけ残す — セッション id は INFO で残さない。
        log.debug("SSE 발행: 수신 구독자={}", num);
    }
    
    /**
     * 열려 있는 모든 구독에 하트비트를 보낸다.
     *
     * <p>SSE 는 보낼 것이 없으면 아무것도 흐르지 않고, 중간의 프록시는 그걸 유휴 연결로 보고
     * 끊는다(Cloudflare 약 100초). 타임아웃만 늘리면 이번엔 거기서 끊긴다 — 둘 다 필요하다.
     *
     * <p>전송은 {@code sseExecutor} 로 넘긴다. 느린 클라이언트 하나가 스케줄러 스레드를
     * 붙잡으면 나머지 하트비트가 전부 밀린다.
     *
     * <p>[JA] 開いているすべての購読にハートビートを送る。
     * <p>SSE は送るものがなければ何も流れず、途中のプロキシはそれを遊休接続とみなして切る(Cloudflare 約 100 秒)。タイムアウトだけ延ばすと今度はそこで切れる — 両方必要だ。
     * <p>送信は sseExecutor に渡す。遅いクライアント一つがスケジューラスレッドを掴むと残りのハートビートが全部遅れる。
     */
    @Scheduled(fixedDelayString = "${app.sse.heartbeat-ms:20000}")
    public void heartbeat() {
        if (userEmitters.isEmpty()) {
            return;
        }
        // 맵의 순서는 (세션, emitter) 인데 heartbeat 의 인자는 (emitter, 세션)이라
        // 메서드 참조로는 맞지 않는다.
        // [JA] マップの順序は (セッション, emitter) だが heartbeat の引数は (emitter, セッション) なのでメソッド参照では合わない。
        userEmitters.forEach((sessionId, emitter) -> sseDispatcher.heartbeat(emitter, sessionId));
    }

    private void sendRealTimeNotification(Notification notification) {
        SseEmitter emitter = userEmitters.get(notification.getSessionId());
        if (emitter != null) {
            sseDispatcher.send(emitter, notification.getSessionId(), notification.getMessage());
        }
    }
    
    /** 이 emitter 가 아직 그 세션의 것일 때만 지운다 — 같은 세션이 새로 붙은 뒤 옛 emitter 의 콜백이 새 것을 지우지 않게. */
    // [JA] この emitter がまだそのセッションのものであるときだけ消す — 同じセッションが新しく繋いだ後、古い emitter のコールバックが新しいものを消さないように。
    private void forget(String sessionId, SseEmitter emitter) {
        if (userEmitters.remove(sessionId, emitter)) {
            sessionUsers.remove(sessionId);
        }
    }

    /**
     * 로그인 해제 — 이 사용자의 알림 스트림을 지금 닫는다(docs/68 §9). "Reauth" 를 보내면 프론트가 토큰을 갱신한다:
     * 로그인이 살아 있는 기기는 조용히 다시 붙고, 끊긴 기기는 로그인 화면으로 간다.
     */
    // [JA] ログイン解除 — このユーザーの通知ストリームを今すぐ閉じる。"Reauth" を受けたフロントはトークンを更新する。
    void closeUserStreams(Long userId) {
        int closed = 0;
        for (Map.Entry<String, Long> e : sessionUsers.entrySet()) {
            if (!userId.equals(e.getValue())) {
                continue;
            }
            SseEmitter emitter = userEmitters.get(e.getKey());
            if (emitter == null) {
                continue;
            }
            try {
                emitter.send(SseEmitter.event().name("notification").data(com.project.common.security.SessionRevocation.SSE_REAUTH));
            } catch (IOException | IllegalStateException ignored) {
                // 이미 끊긴 브라우저
                // [JA] 既に切れたブラウザ
            }
            emitter.complete();
            forget(e.getKey(), emitter);
            closed++;
        }
        if (closed > 0) {
            log.info("[auth] 로그인 해제 — 알림 스트림 {}개를 닫았다. userId={}", closed, userId);
        }
    }

    @Bean
    RedisMessageListenerContainer redisContainer(RedisConnectionFactory redisConnectionFactory) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(redisConnectionFactory);
        container.addMessageListener((message, pattern) -> {
            String body = redisTemplate.getStringSerializer().deserialize(message.getBody());
            Notification notification = null;
            try {
                notification = objectMapper.readValue(body, Notification.class);
            } catch (JsonProcessingException e) {
                throw new RuntimeException(e);
            }
            
            assert notification != null;
            
            sendRealTimeNotification(notification);
        }, new PatternTopic("sse"));

        // 로그인 해제(docs/68 §9) — 본문은 사용자 id 하나. 모르는 값이면 무시한다(컨테이너를 죽이지 않는다).
        // [JA] ログイン解除(docs/68 §9) — 本文はユーザー id 一つ。知らない値なら無視する(コンテナを殺さない)。
        container.addMessageListener((message, pattern) -> {
            try {
                closeUserStreams(Long.parseLong(new String(message.getBody(),
                        java.nio.charset.StandardCharsets.UTF_8).replace("\"", "").trim()));
            } catch (RuntimeException e) {
                log.warn("로그인 해제 알림을 처리하지 못했다: {}", e.getClass().getSimpleName());
            }
        }, new org.springframework.data.redis.listener.ChannelTopic(com.project.common.security.SessionRevocation.CHANNEL));

        return container;
    }
}


