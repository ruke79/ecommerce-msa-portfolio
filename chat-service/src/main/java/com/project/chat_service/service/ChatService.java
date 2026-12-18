package com.project.chat_service.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.concurrent.TimeUnit;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.project.chat_service.common.util.KafkaUtil;
import com.project.chat_service.common.util.TokenHandler;
import com.project.chat_service.dto.MessageDto;
import com.project.chat_service.mapper.MessageMapper;
import com.project.chat_service.message.producer.MessageProducer;
import com.project.chat_service.model.ChatMember;
import com.project.chat_service.model.ChatMessage;
import com.project.chat_service.model.ChatRoom;
import com.project.chat_service.model.ParticipantChatRoom;
import com.project.chat_service.repository.jpa.ParticipantChatRoomRepository;
import com.project.chat_service.repository.jpa.ChatRoomJpaRepository;
import com.project.chat_service.repository.mongo.ChatMessageRepository;
import com.project.chat_service.repository.redis.ChatRoomRepository;
import com.project.common.dto.chat.ChatRoomDto;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;




// 트랜잭션은 DB(JPA)를 쓰는 메서드에만 둔다 — 클래스 전체에 두면 메시지 하나(sendMessage)마다 DB 커넥션을 쥔 채 Kafka 로 보내고
//    (max.block 5초), 입장 · 퇴장 안내 · 끊김(Redis) · Mongo 저장 · 방 만들기의 Redisson 잠금 대기(최대 10초)도 그렇다. 브로커가
//    흔들리면 풀이 바닥나 방 · 상담 조회까지 막힌다(docs/93 ③ 3단계, docs/37 #21). 시험 ChatServiceTransactionBoundaryTest.
// [JA] トランザクションは JPA を使うメソッドだけ — クラス全体だとメッセージ一つごとに DB 接続を握ったまま Kafka へ送り(入退室の案内 ·
//      切断(Redis) · Mongo 保存 · 部屋作成の Redisson ロック待ちも)、ブローカーが揺れるとプールが尽きる。
@Log4j2
@RequiredArgsConstructor
@Service
public class ChatService {

    /**
     * 방 만들기에서 잠금을 잡은 뒤의 DB 저장만 감싼다 — 잠금을 기다리는 동안 커넥션을 쥐지 않는다. 기본값은 트랜잭션 없이(단위 시험),
     * 앱에서는 JPA 트랜잭션 관리자로 바뀐다(아래 세터).
     * [JA] 部屋作成でロックを取った後の DB 保存だけを包む — ロック待ちの間に接続を握らない。既定はトランザクションなし(単体試験)。
     */
    private org.springframework.transaction.support.TransactionOperations tx =
            org.springframework.transaction.support.TransactionOperations.withoutTransaction();

    @org.springframework.beans.factory.annotation.Autowired
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    }

    @PersistenceContext
    private EntityManager em;

    private final ChatMessageRepository chatMessageRepository;
    private final MessageProducer messageProducer;
    private final ChatRoomRepository chatRoomRepository;
    /** 방의 DB 쪽. 위의 {@code chatRoomRepository} 는 Redis 쪽이다(ChatRoomJpaRepository 주석). */
    // [JA] ルームの DB 側。上の {@code chatRoomRepository} は Redis 側である(ChatRoomJpaRepository のコメント)。
    private final ChatRoomJpaRepository chatRoomJpaRepository;
    private final ChatMemberService chatMemberService;
    private final ParticipantChatRoomRepository participantChatRoomRepository;
    private final SequenceGeneratorService sequenceGenerator;
    private final RedissonClient redissonClient;

    private final MessageMapper messageMapper;

    /**
     * 구독(입장) 시의 참여자 등록.
     *
     * <p>{@code userId} 는 CONNECT 때 검증된 토큰의 {@code uid} 이고, 그것이 곧 신원이다(member_id, docs/48 §6-⑥).
     * [JA] 購読(入室)時の参加者登録。{@code userId} は CONNECT 時に検証したトークンの {@code uid} で、それがそのまま身元だ(member_id, docs/48 §6-⑥)。
     */
    @Transactional
    public void connect(String roomId, String userSessionId, Long userId) {

        // 세션↔방 매핑이 먼저다. 참여자 등록이 실패해도 DISCONNECT 가 정리할 것은 남는다.
        // [JA] セッション↔ルームのマッピングが先である。参加者登録が失敗しても DISCONNECT が片付けるものは残る。
        chatRoomRepository.setUserEnterInfo(userSessionId, roomId);
        saveParticipantRoom(roomId, userId);

        // send 입장 메시지
        // [JA] 入室メッセージを送る
    }

    /** 친구 채팅방이 있는가 — 없는 방 id 로 보낸 메시지 · 안내는 저장하지 않는다(StompController). */
    // [JA] 友達チャットルームがあるか — 存在しないルーム id に送られたメッセージ・案内は保存しない(StompController)。
    @Transactional(readOnly = true)
    public boolean roomExists(String roomId) {
        return roomId != null && chatRoomJpaRepository.existsByRoomUid(roomId);
    }

    public void disconnect(String userSessionId) {

        String roomId = chatRoomRepository.getUserEnterRoomId(userSessionId);

        chatRoomRepository.removeUserEnterInfo(userSessionId);
    }

    // Mongo 만 읽는다 — JPA 트랜잭션을 열지 않는다. [JA] Mongo だけを読む — JPA のトランザクションを開かない。
    public List<MessageDto> getRoomMessagesByCurser(String roomId, String cursorId) {

         PageRequest pageable = PageRequest.of(0, 20 + 1);
        Slice<ChatMessage> chatList;

        if ( cursorId.equals("-1") ) {
            chatList = chatMessageRepository.findLatestInRoom(roomId, pageable);
        }
        else  {
            // id 를 숫자로 비교한다 — 사전순이면 "9" 가 "10" 보다 커서 건너뛰거나 겹쳤다(ChatMessageRepository).
            // [JA] id を数値で比較する — 辞書順だと "9" が "10" より大きく、飛ばしたり重複したりした(ChatMessageRepository)。
            chatList = chatMessageRepository.findOlderInRoom(roomId, cursorId, pageable);
        }

        return chatList.stream()
            .map(MessageMapper::fromChatMessage)
            .collect(Collectors.toList());
    }

    /** 저장 — 소비자(MessageConsumer)가 부른다. 발신자는 id 로만 저장한다(docs/48 §6-⑥). */
    // [JA] 保存 — コンシューマ(MessageConsumer)が呼ぶ。送信者は id だけで保存する(docs/48 §6-⑥)。
    public String saveMessage(MessageDto message) {
        ChatMessage msg = chatMessageRepository.save(MessageMapper.toChatMessage(message));
        return msg.getContent();
    }

    /**
     * 메시지를 보낸다.
     *
     * <h3>회원 복제 행이 없어도 id 와 시각을 붙인다</h3>
     *
     * <p>회원 복제 행({@code ChatMember})은 {@code user-created} 이벤트로 채워지므로 없을 수 있다(docs/48).
     * id 나 {@code createdAt} 이 없는 메시지는 화면이 그리다 죽는다.
     *
     * <p>id 와 시각은 <b>발신자가 누구든</b> 붙인다 — 그 둘은 메시지의 속성이지 회원의
     * 속성이 아니다. 닉네임만 회원 행에서 오고, 없으면 대체값을 쓴다.
     * 발신자({@code senderId})는 STOMP 세션에서 검증된 uid 라({@code StompController}) 신뢰할 수 있다.
     * 본문에 실려 온 닉네임은 쓰지 않는다 — 클라이언트가 임의로 정한 값이다.
     *
     * <p>[JA] メッセージを送る。
     * <p><b>🐛 会員の複製行がないと id も時刻もないメッセージが出ていた</b>: 以前は {@code if (member != null)} の中でだけ id と {@code createdAt} を付けていた。会員の複製行({@code ChatMember})は {@code user-created} イベントで埋まるが、そのイベントが発行されない経路があった(docs/48 — メール認証を切った加入)。そのようなアカウントが送ったメッセージは<b>id なし、時刻なし</b>で Kafka に出て、画面は {@code createdAt} のないメッセージを描こうとして死んだ。
     * <p>id と時刻は<b>送信者が誰であれ</b>付ける — その二つはメッセージの属性であって会員の属性ではない。ニックネームだけが会員行から来て、なければ代替値を使う。送信者({@code senderId})は STOMP セッションで検証された uid なので({@code StompController})信頼できる。本文に載ってきたニックネームは使わない — クライアントが任意に決めた値である。
     */
    public void sendMessage(MessageDto message) {

        Long senderId = message.getSenderId();

        message.setId(sequenceGenerator.generateSequence(MessageDto.SEQUENCE_NAME));

        ChatMember member = chatMemberService.findById(senderId);
        String nickname;
        if (member != null) {
            nickname = member.getNickname();
        } else {
            nickname = fallbackNickname();
            log.warn("채팅 회원 행이 없는 발신자 — 대체 닉네임을 쓴다(docs/48). messageId={}", message.getId());
        }
        message.setSendTimeAndSender(java.time.Instant.now(), nickname, senderId, 0);

        messageProducer.send(KafkaUtil.KAFKA_TOPIC, message);
    }

    /** 검증된 발신자의 표시 이름 — 회원 행의 닉네임, 없으면 대체값. */
    // [JA] 検証済み送信者の表示名 — 会員行のニックネーム、なければ代替値。
    private String displayNameOf(Long senderId) {
        ChatMember member = chatMemberService.findById(senderId);
        return member != null && member.getNickname() != null ? member.getNickname() : fallbackNickname();
    }

    /**
     * 회원 행이 없을 때의 닉네임. <b>식별자에서 만들지 않는다</b> — 닉네임은 상대방 화면에 보인다. 이메일 로컬 파트는
     * 곧 계정 아이디인 경우가 흔하다(docs/48 §6-⑤).
     * [JA] 会員行がないときのニックネーム。<b>識別子から作らない</b> — ニックネームは相手の画面に見える。メールのローカル部はそのままアカウント ID であることが多い(docs/48 §6-⑤)。
     */
    static String fallbackNickname() {
        return UNKNOWN_NICKNAME;
    }

    static final String UNKNOWN_NICKNAME = ChatNotices.UNKNOWN_NICKNAME;

    /**
     * 채팅방 목록 — <b>DB 기준</b>.
     *
     * <p>진실은 한 곳이어야 하고, 그것은 트랜잭션이 있는 DB 다 — Redis 에 둔 사본에서 읽으면 두 저장소가 어긋나는 순간
     * (Redis 가 비워지거나 한쪽 쓰기만 성공하거나) DB 에 멀쩡히 있는 방이 목록에서 <b>사라진다.</b>
     * [JA] チャットルーム一覧 — <b>DB 基準</b>。真実は一か所でなければならず、それはトランザクションのある DB だ — Redis の写しから読むと
     *      二つのストアがずれた瞬間(Redis が空になる、片方の書き込みだけ成功する等)DB に無事にある部屋が一覧から<b>消える。</b>
     */
    @Transactional(readOnly = true)
    public List<ChatRoom> fildAllRooms() {
        return chatRoomJpaRepository.findAllByOrderByIdAsc();
    }

    /** 방 이름 최대 길이 — 화면(CreateRoomModal 의 MAX_LEN)과 같다. */
    // [JA] ルーム名の最大長 — 画面(CreateRoomModal の MAX_LEN)と同じ。
    public static final int ROOM_NAME_MAX_LENGTH = 20;

    /**
     * 방 이름은 1 ~ {@value #ROOM_NAME_MAX_LENGTH}자(앞뒤 공백 제외) — 아니면 400. 화면도 20자로 막는다.
     * [JA] ルーム名は 1 〜 20 字(前後の空白除く) — それ以外は 400。
     */
    public ChatRoomDto createChatRoom(String roomName, Long userId) throws Exception {
        if (roomName == null || roomName.isBlank() || roomName.strip().length() > ROOM_NAME_MAX_LENGTH) {
            throw new com.project.common.domain.exception.DomainException(
                    "채팅방 이름은 1 ~ " + ROOM_NAME_MAX_LENGTH + "자로 정해 주세요.");
        }
        roomName = roomName.strip();
        String lockKey = "chatroom:create:lock:" + roomName;
        RLock lock = redissonClient.getLock(lockKey);
        ChatRoomDto chatRoomDto = null;

        try {
            boolean isLocked = lock.tryLock(10, 5, TimeUnit.SECONDS);
            if (isLocked) {
                try {
                    // 잠금을 잡은 뒤의 저장만 한 트랜잭션 — 잠금을 기다리는 동안은 커넥션을 쥐지 않는다.
                    // [JA] ロックを取った後の保存だけを一つのトランザクションで — ロック待ちの間は接続を握らない。
                    // 방은 DB 에만 둔다 — Redis 에 사본을 두지 않는다(목록은 DB 기준).
                    // [JA] 部屋は DB にだけ置く — Redis に写しを置かない(一覧は DB 基準)。
                    final String name = roomName;
                    chatRoomDto = tx.execute(status -> {
                        ChatRoom chatRoom = ChatRoom.create(name);
                        em.persist(chatRoom);
                        saveParticipantRoom(chatRoom.getRoomUid(), userId);
                        return ChatRoomDto.builder().name(chatRoom.getRoomName()).roomId(chatRoom.getRoomUid()).build();
                    });
                } finally {
                    lock.unlock();
                }
            } else {
                throw new IllegalStateException("Failed to acquire lock for chatroom creation.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while acquiring lock", e);
        }

        return chatRoomDto;
    }

    /**
     * 입장 안내. 🔒 문구는 방의 상대방 화면에 그대로 찍힌다 — 식별자를 넣지 않는다. 닉네임은 본문(클라이언트
     * 임의값)이 아니라 회원 행에서 온다(sendMessage 와 같다, docs/48 §6-⑥).
     *
     * <p>세션에는 방 번호만 적는다. 신원은 CONNECT 가 적은 {@code userId} 하나다.
     */
    // Kafka 로 보낸다 — 트랜잭션 밖(커넥션을 쥔 채 브로커를 기다리지 않는다). [JA] Kafka へ送る — トランザクションの外。
    public void  sendEnterMessage(MessageDto msg, SimpMessageHeaderAccessor headerAccessor) {
        Objects.requireNonNull(headerAccessor.getSessionAttributes()).put("roomId", msg.getRoomId());
        String nickname = displayNameOf(msg.getSenderId());
        msg.setContent(ChatNotices.entered(nickname));
        msg.setSendTimeAndSender(java.time.Instant.now(), nickname, msg.getSenderId(), 0);

        messageProducer.send(KafkaUtil.KAFKA_TOPIC, msg);
    }

    // Kafka 로 보낸다 — 트랜잭션 밖. [JA] Kafka へ送る — トランザクションの外。
    public void  sendLeaveMessage(MessageDto msg, SimpMessageHeaderAccessor headerAccessor) {
        Objects.requireNonNull(headerAccessor.getSessionAttributes()).put("roomId", msg.getRoomId());
        String nickname = displayNameOf(msg.getSenderId());
        msg.setContent(ChatNotices.left(nickname));
        msg.setSendTimeAndSender(java.time.Instant.now(), nickname, msg.getSenderId(), 0);

        messageProducer.send(KafkaUtil.KAFKA_TOPIC, msg);
    }

    @Transactional
    public void saveChatRoom(ChatRoom chatRoom) {
        em.persist(chatRoom);
    }

    /**
     * 사용자를 채팅방 참여자로 등록한다.
     *
     * <p>회원 조회는 회원 행이 없으면 {@code null} 을 돌려준다(orElse(null)) — 그대로 쓰면 NPE 로 500 이다.
     *
     * <p>회원 행이 없는 것은 예외 상황이 아니라 <b>흔한 정상 상태</b>다. {@code chat_member}
     * 행은 오직 {@code user-created} 카프카 이벤트로만 만들어지므로(UserMessageListener),
     * 다음 경우 전부 행이 없다:
     *
     * <ul>
     *   <li>chat-service 가 배포되기 전에 가입한 사용자</li>
     *   <li>그 사용자의 {@code user-created} 이벤트가 DLT 로 간 경우</li>
     *   <li>DB 에 직접 만든 계정(관리자·테스트 계정)</li>
     * </ul>
     *
     * <p>없으면 만든다. 채팅 회원은 파생 데이터이고, 필요한 것은 member_id(= uid) 하나다. 가입 이벤트가 나중에
     * 도착하면 같은 id 의 행을 원본 프로필로 채운다(UserMessageListener).
     *
     * <p>[JA] ユーザーをチャットルーム参加者として登録する。
     * <p>🐛 <b>チャットルームを作ると 500 になっていた箇所である。</b>会員照会は会員行がなければ {@code null} を返す(orElse(null))。ところが下ですぐ {@code member.getRoomList()} を呼んで NPE になった。
     * <p>会員行がないのは例外的状況ではなく<b>よくある正常状態</b>である。{@code chat_member} 行は {@code user-created} Kafka イベントでのみ作られるので(UserMessageListener)、次の場合はすべて行がない: chat-service がデプロイされる前に加入したユーザー、そのユーザーの {@code user-created} イベントが DLT に行った場合、DB に直接作ったアカウント(管理者・テストアカウント)。つまり「以前の加入者はチャットルームを作れない」状態で、画面には 500 しか見えなかった。
     * <p>なければ作る。チャット会員は派生データで、必要なのは member_id(= uid)一つである。加入イベントが後から届けば同じ id の行を原本のプロフィールで埋める(UserMessageListener)。
     */
    private ChatMember saveParticipantRoom(String roomId, Long userId) {
        ChatMember member = chatMemberService.findById(userId);
        if (member == null) {
            member = createMissingMember(userId);
        }

        // 🔴 방은 **DB 에서** 읽는다. Redis 에서 읽은 것은 역직렬화된 분리 객체라 JPA 가 관리하지 않는다 — 그 객체로
        //    참여자 행을 만들면 flush 단계에서 터지고, 그 예외가 SUBSCRIBE 프레임을 죽인다(ChatRoomJpaRepository 주석).
        // [JA] 🔴 部屋は<b>DB から</b>読む。Redis から読んだものは逆シリアル化された切り離しオブジェクトで JPA が管理しない — そのオブジェクトで
        //      参加者行を作ると flush で落ち、その例外が SUBSCRIBE フレームを殺す(ChatRoomJpaRepository のコメント)。
        ChatRoom chatRoom = chatRoomJpaRepository.findByRoomUid(roomId).orElse(null);
        if (chatRoom == null) {
            // 무엇이 없는지 말한다. Redis 에만 있고 DB 에 없다면 그것도 여기서 드러난다.
            // [JA] 何がないのかを言う。Redis にだけあって DB にない場合もここで明らかになる。
            throw new com.project.common.domain.exception.DomainException("채팅방을 찾을 수 없습니다: " + roomId);
        }

        // 재구독/재접속마다 호출되므로, 이미 참여중인 사용자는 다시 저장하지 않는다.
        // (방, 회원)은 유니크(V9)이고, 넣기는 없을 때만이라 두 탭이 동시에 구독해도 행은 하나 · 늦은 쪽도 실패하지 않는다.
        // [JA] (ルーム, 会員)ユニーク + 無ければ挿入 — 同時の購読でも参加行は一つで、遅い方も失敗しない。
        if (!participantChatRoomRepository.existsByRoom_RoomUidAndMember_Id(roomId, member.getId())) {
            participantChatRoomRepository.insertIfAbsent(chatRoom.getId(), member.getId());
        }
        return member;
    }

    /**
     * 회원 행을 보장한다 — 있으면 그것, 없으면 즉석에서 만든다(아래 {@link #createMissingMember}).
     * 상담 스레드(docs/58)가 고객·상담원 id 로 외래 키를 걸기 전에 부른다.
     *
     * <p>[JA] 会員行を保証する — あればそれ、なければ即席で作る(下の {@link #createMissingMember})。
     * 相談スレッド(docs/58)が顧客・相談員 id で外部キーを張る前に呼ぶ。
     */
    @Transactional
    public ChatMember ensureMember(Long userId) {
        ChatMember member = chatMemberService.findById(userId);
        return member != null ? member : createMissingMember(userId);
    }

    /**
     * 채팅 회원 행을 즉석에서 만든다.
     *
     * <p>{@code member_id} 는 user-service 의 userId 를 그대로 쓴다 — user-created 이벤트가
     * 나중에 도착해도 같은 id 라 새 행이 생기지 않는다(ChatMember 는 Persistable 로
     * persist 를 강제하므로 충돌이 드러난다).
     *
     * <p>userId 를 모르면 만들 수 없다. 임의의 id 를 배정하면 나중에 도착한 이벤트가
     * <b>같은 사람의 두 번째 회원 행</b>을 만들고, 참여 이력이 둘로 갈린다.
     *
     * <p>[JA] チャット会員行を即席で作る。
     * <p>{@code member_id} は user-service の userId をそのまま使う — user-created イベントが後から届いても同じ id なので新しい行はできない(ChatMember は Persistable で persist を強制するので衝突が表に出る)。
     * <p>userId を知らなければ作れない。任意の id を割り当てると後から届いたイベントが<b>同じ人の 2 つ目の会員行</b>を作り、参加履歴が二つに分かれる。
     */
    private ChatMember createMissingMember(Long userId) {
        if (userId == null) {
            throw new com.project.common.domain.exception.DomainException(
                    "채팅 회원 정보가 없습니다. 다시 로그인한 뒤 시도해 주세요.");
        }

        log.info("채팅 회원 행이 없어 즉석에서 만든다. memberId={}", userId);

        ChatMember member = ChatMember.builder()
                .id(userId)
                // 이메일은 두지 않는다 — 신원은 id 다(docs/48 §6-⑥).
                // 닉네임은 user-created 이벤트가 주는 값이다(도착하면 UserMessageListener 가 채운다). 그 전까지의
                // 임시값에 이메일 앞부분을 쓰지 않는다 — 닉네임은 **상대방 화면에 보인다**(docs/48 §6-⑤).
                // [JA] メールは置かない — 身元は id だ(docs/48 §6-⑥)。ニックネームは user-created イベントがくれる値(届けば UserMessageListener が埋める)。
                //      それまでの仮の値にメールの前半を使わない — ニックネームは<b>相手の画面に見える</b>(docs/48 §6-⑤)。
                .nickname(ChatNotices.tempNickname(userId))
                .build();

        em.persist(member);
        em.flush();
        return member;
    }
}