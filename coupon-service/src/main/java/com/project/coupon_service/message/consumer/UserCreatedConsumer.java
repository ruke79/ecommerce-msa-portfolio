package com.project.coupon_service.message.consumer;


import java.util.List;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import com.project.common.message.dto.request.UserCreatedRequest;


import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
@RequiredArgsConstructor
public class UserCreatedConsumer {

        
    private final UserMessageListener userMessageListener;
    
      // Authorization 헤더를 받지 않는다 — user-created 의 발행자(UserCreatedProducer)는 그 헤더를 싣지 않는다.
      // 필수 헤더로 받으면 헤더가 없는 배치가 MessageHandlingException 으로 DLT 에 간다(order·chat 의 같은
      // 토픽 리스너도 헤더를 받지 않는다).
      // [JA] Authorization ヘッダを受けない — user-created の発行者(UserCreatedProducer)はそのヘッダを載せない。
      //      必須ヘッダにするとヘッダのないバッチが MessageHandlingException で DLT に行く(order・chat の同じトピックのリスナーもヘッダを受けない)。
      @KafkaListener(id = "user-2", topics = "user-created")
    public void received(List<UserCreatedRequest> messages) {

        // 실패 인덱스 보고 → 성공분 커밋 + 실패 레코드만 DLT 격리 (KafkaDltConfig, docs/11 §3)
        // [JA] 失敗インデックスを報告 → 成功分をコミット + 失敗レコードだけ DLT 隔離 (KafkaDltConfig, docs/11 §3)
        for (int i = 0; i < messages.size(); i++) {
            try {
                userMessageListener.userCreated(messages.get(i));
            } catch (Exception e) {
                throw new org.springframework.kafka.listener.BatchListenerFailedException(
                        "user-created(coupon) 처리 실패", e, i);
            }
        }
    }
}
