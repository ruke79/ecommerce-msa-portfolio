package com.project.chat_service.model;

import lombok.*;
import org.springframework.data.mongodb.core.mapping.Document;

import com.project.common.constants.chat.MessageType;

import org.springframework.data.annotation.Id;


@Document(collection="chat")
@Getter
@Setter
@ToString
@NoArgsConstructor(access = AccessLevel.PROTECTED)
//MongoDB 채팅 모델
// [JA] MongoDB チャットモデル
public class ChatMessage {

    // 스프링 데이터의 @Id(org.springframework.data.annotation) — 몽고 매핑은 JPA(jakarta.persistence)의 @Id · @Version 을 모른다.
    //    version 필드는 두지 않는다(옛 문서에 남은 값은 무시된다).
    // [JA] Spring Data の @Id(org.springframework.data.annotation) — Mongo のマッピングは JPA(jakarta.persistence)の @Id · @Version を知らない。
    //      version フィールドは置かない(古い文書に残る値は無視される)。
    @Id 
    private String id;
    
    private MessageType type;    
    
    private String roomId;

    /** 발신자 member_id(= user-service userId). v2 부터. */
    // [JA] 送信者 member_id(= user-service の userId)。v2 から。
    private Long senderId;

    // 발신자 이메일 필드는 없다 — 신원은 senderId 다(docs/48 §6-⑥).
    // [JA] 送信者のメールフィールドはない — 身元は senderId だ(docs/48 §6-⑥)。
    @ToString.Exclude   // 사람을 가리키는 값 — 로그에 싣지 않는다 [JA] 人を指す値 — ログに載せない
    private String nickname;

    @ToString.Exclude   // 대화 본문 — 로그에 싣지 않는다(MessageDto 와 같다) [JA] 会話本文 — ログに載せない(MessageDto と同じ)
    private String content;    

    private String imageUrl;
        
    private Integer readCount;
    
    private String createdAt;

    private ChatMessage(MessageType type, String nickname, Long senderId, String roomId, String content, String imageUrl, Integer readCount,  String createdAt) {
        this.type = type;
        this.nickname = nickname;
        this.senderId = senderId;
        this.roomId = roomId;
        this.content = content;
        this.imageUrl = imageUrl;
        this.createdAt = createdAt;        
        this.readCount = readCount;
    }

    public static ChatMessage get(MessageType type, String nickname, Long senderId, String roomId, String content, String imageUrl, Integer readCount, String createdAt) {
        return new ChatMessage(type, nickname, senderId, roomId, content, imageUrl, readCount, createdAt);
    }
}
