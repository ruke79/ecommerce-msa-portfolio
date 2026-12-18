package com.project.chat_service.model;



import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.AccessLevel;
import lombok.Setter;

@Entity
// 회원은 한 방에 한 번 참여한다(V9) — 유일 제약이 동시 구독의 중복 참여를 막는다.
// [JA] 会員は一つの部屋に一度だけ参加する(V9) — 一意制約が同時購読による重複参加を防ぐ。
@jakarta.persistence.Table(name = "participant_chat_room", indexes = {
        @jakarta.persistence.Index(name = "uq_participant_room_member", columnList = "room_id, member_id", unique = true) })
@Setter
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ParticipantChatRoom {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "participant_id")
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "room_id")
    private ChatRoom room;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "member_id")
    private ChatMember member;

    private ParticipantChatRoom(ChatRoom room, ChatMember member) {
        this.room = room;
        this.member = member;        
    }

    public static ParticipantChatRoom get(ChatRoom room, ChatMember member) {
        return new ParticipantChatRoom(room, member);
    }
}
