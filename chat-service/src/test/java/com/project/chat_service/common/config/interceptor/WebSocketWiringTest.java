package com.project.chat_service.common.config.interceptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import com.project.chat_service.common.util.TokenHandler;
import com.project.chat_service.message.producer.MessageProducer;
import com.project.chat_service.repository.jpa.ChatMemberRepository;
import com.project.chat_service.repository.jpa.SupportThreadRepository;
import com.project.chat_service.service.ChatService;
import com.project.chat_service.service.SequenceGeneratorService;
import com.project.chat_service.service.SupportDeskNotifier;
import com.project.chat_service.service.SupportPresence;
import com.project.chat_service.service.SupportService;

/**
 * 🔴 STOMP 브로커 조립이 순환 없이 뜬다(docs/57 §17).
 *
 * <p>🐛 2026-09-26 배포에서 chat-service 가 "APPLICATION FAILED TO START" 로 기동하지 못했다. 상담 채팅(docs/58)이 들어오며
 * {@code StompHandler} 가 {@code SupportService} 를 받게 됐는데, 그 아래의 {@code SupportDeskNotifier} 가 <b>브로커가 만드는</b>
 * {@code SimpMessageSendingOperations} 를 필요로 한다 — 그 브로커는 다시 {@code StompHandler} 를 인터셉터로 등록해야 만들어진다.
 * 단위 테스트는 이 조립을 하지 않아 초록이었다. 여기서는 실제 WebSocket 설정·상담 서비스·알림기를 띄우고 나머지만 목으로 둔다.
 *
 * <p>[JA] 🔴 STOMP ブローカーの組み立てが循環なしで立ち上がる(docs/57 §17)。
 * <p>🐛 2026-09-26 のデプロイで chat-service が "APPLICATION FAILED TO START" で起動できなかった。相談チャット(docs/58)が入り {@code StompHandler} が {@code SupportService} を受け取るようになったが、その下の {@code SupportDeskNotifier} が<b>ブローカーが作る</b> {@code SimpMessageSendingOperations} を必要とする — そのブローカーは再び {@code StompHandler} をインターセプタとして登録して初めて作られる。単体テストはこの組み立てをしないので緑だった。ここでは実際の WebSocket 設定・相談サービス・通知器を立ち上げ、残りだけをモックにする。
 */
@DisplayName("chat WebSocket 조립 — 순환 참조 없이 뜬다")
class WebSocketWiringTest {

    @Test
    @DisplayName("🔴 브로커·StompHandler·상담 서비스·알림기가 함께 뜬다")
    void contextStarts() {
        new WebApplicationContextRunner()
                .withUserConfiguration(WebSocketConfiguration.class)
                // StompFanout 이 받는 JsonMapper 와, Boot 가 그 빈으로 STOMP 변환기를 만드는 자동 설정 — 운영과 같은 값으로
                // [JA] StompFanout が受ける JsonMapper と、Boot がその Bean で STOMP 変換器を作る自動設定 — 本番と同じ値で
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(
                        org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration.class,
                        org.springframework.boot.websocket.autoconfigure.servlet.WebSocketMessagingAutoConfiguration.class))
                .withPropertyValues(com.project.common.json.ServiceJson.PROPERTIES)
                // 목은 완성된 싱글턴으로 넣는다 — withBean 으로 넣으면 목 클래스가 물려받은 @Autowired·@PersistenceContext 필드를
                // 스프링이 채우려 든다.
                // [JA] モックは完成したシングルトンとして入れる — withBean で入れるとモッククラスが継承した @Autowired・@PersistenceContext フィールドを
                //      Spring が埋めようとする。
                .withInitializer(ctx -> {
                    var bf = ctx.getBeanFactory();
                    bf.registerSingleton("tokenHandler", mock(TokenHandler.class));
                    bf.registerSingleton("chatService", mock(ChatService.class));
                    bf.registerSingleton("supportThreadRepository", mock(SupportThreadRepository.class));
                    bf.registerSingleton("chatMemberRepository", mock(ChatMemberRepository.class));
                    bf.registerSingleton("messageProducer", mock(MessageProducer.class));
                    bf.registerSingleton("sequenceGeneratorService", mock(SequenceGeneratorService.class));
                    org.springframework.data.redis.core.StringRedisTemplate redis =
                            mock(org.springframework.data.redis.core.StringRedisTemplate.class);
                    bf.registerSingleton("stringRedisTemplate", redis);
                    bf.registerSingleton("liveSessionRegistry", new LiveSessionRegistry(redis));
                })
                .withBean(com.project.chat_service.message.fanout.StompFanout.class)
                .withBean(SupportPresence.class)
                .withBean(SupportDeskNotifier.class)
                .withBean(SupportService.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(StompHandler.class);

                    // 🔴 팬아웃은 주입받은 JsonMapper 로 본문을 만든다 — STOMP 변환기가 직접 보낼 때와 글자가 같아야 한다(시각 포함).
                    // [JA] ファンアウトは注入された JsonMapper で本文を作る — STOMP 変換器が直接送るときと同じ文字であること
                    var converter = context.getBean("brokerMessageConverter",
                            org.springframework.messaging.converter.CompositeMessageConverter.class);
                    assertThat(converter.getConverters()).as("STOMP 의 JSON 변환기는 Jackson 3 하나")
                            .noneMatch(c -> c instanceof org.springframework.messaging.converter.MappingJackson2MessageConverter)
                            .anyMatch(c -> c instanceof org.springframework.messaging.converter.JacksonJsonMessageConverter);
                    Object payload = java.util.Map.of("at", java.time.Instant.parse("2026-10-14T09:30:00.123Z"), "roomId", 9_007_199_254_740_993L);
                    byte[] sent = (byte[]) converter.toMessage(payload, new org.springframework.messaging.MessageHeaders(java.util.Map.of(
                            org.springframework.messaging.MessageHeaders.CONTENT_TYPE, org.springframework.util.MimeTypeUtils.APPLICATION_JSON))).getPayload();
                    var mapper = context.getBean(tools.jackson.databind.json.JsonMapper.class);
                    assertThat(mapper.readTree(sent)).isEqualTo(mapper.readTree(mapper.writeValueAsString(payload)));
                    assertThat(new String(sent, java.nio.charset.StandardCharsets.UTF_8)).contains("\"2026-10-14T09:30:00.123Z\"");
                });
    }

    @Test
    @DisplayName("🔴 StompHandler 는 컴포넌트 스캔 대상이 아니다 — 빈은 WebSocketConfiguration 의 @Bean 하나(예전에는 둘)")
    void stompHandlerIsNotAComponent() {
        assertThat(StompHandler.class.isAnnotationPresent(org.springframework.stereotype.Component.class)).isFalse();
    }
}
