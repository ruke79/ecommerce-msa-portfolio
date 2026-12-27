package com.project.order_service.ports.output.message.publisher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.project.common.json.PlainJson;
import com.project.common.outbox.OutboxStatus;
import com.project.order_service.outbox.model.PaymentOutboxEvent;

/**
 * 🔒 결제 요청에 사용자 토큰이 실리지 않는다 — 요청 스레드에서 보내도(커밋 직후 발행) 헤더는 토픽과 키뿐이다(보안 감사 B2, docs/54 §1.7).
 *
 * <p>[JA] 利用者のトークンは載らない — リクエストのスレッドから送っても、ヘッダーはトピックとキーだけ。
 */
@DisplayName("order-service — 보내는 메시지에 사용자 토큰 없음")
class PaymentRequestKafkaPublisherTokenTest {

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    @DisplayName("🔴 헤더는 토픽 · 키뿐이다 — 지금 요청의 Authorization 을 옮겨 싣지 않는다")
    @SuppressWarnings("unchecked")
    void onlyTopicAndKey() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer user-access-token");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        KafkaTemplate<String, com.project.common.message.dto.request.PaymentRequest> kafka = mock(KafkaTemplate.class);
        // 결과가 실패여도 된다 — 보낸 메시지만 본다. [JA] 送ったメッセージだけを見る
        when(kafka.send(any(Message.class))).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("no broker")));
        PaymentRequestKafkaPublisher publisher = new PaymentRequestKafkaPublisher(PlainJson.MAPPER, kafka);
        ReflectionTestUtils.setField(publisher, "publishTimeoutMs", 1000L);

        publisher.publish(new PaymentOutboxEvent("1", "Order", "payment-request", "{\"orderId\":1}", OutboxStatus.STARTED), (row, status) -> { });

        ArgumentCaptor<Message<?>> sent = ArgumentCaptor.forClass(Message.class);
        verify(kafka).send(sent.capture());
        assertThat(sent.getValue().getHeaders().keySet())
                .containsExactlyInAnyOrder(KafkaHeaders.TOPIC, KafkaHeaders.KEY, MessageHeaders.ID, MessageHeaders.TIMESTAMP);
        assertThat(sent.getValue().toString()).doesNotContain("user-access-token");
    }
}
