package com.project.chat_service.message.fanout;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * {@link StompFanout#CHANNEL} 구독 — 받은 메시지를 <b>스레드 하나로 차례대로</b> 이 파드의 구독자에게 보낸다.
 *
 * <p>컨테이너의 기본 실행기({@code SimpleAsyncTaskExecutor})는 메시지마다 새 스레드를 띄워, Redis 가 순서대로 준 메시지도 화면에는
 * 뒤섞여 도착할 수 있다(대화 순서가 곧 채팅이다). 그래서 스레드 하나짜리 실행기를 준다(ChatScaleOutRedisTest 가 순서를 본다).
 * 로그인 해제 채널(SessionRevocationListenerConfig)과 컨테이너를 나눈 것은 그쪽의 느린 처리(연결 닫기)가 메시지 전달을 붙잡지 않게.
 *
 * <p>[JA] ファンアウトの購読 — 受けたメッセージを一本のスレッドで順に送る(既定の実行器はメッセージごとにスレッドを立て、順序が崩れる)。
 */
@Configuration
public class StompFanoutConfig {

    // 🔴 autowireCandidate = false — Boot 4 는 AsyncTaskExecutor 빈이 **하나뿐이면** 그것을 STOMP 의 들어오는 · 나가는 채널에 쓴다
    //    (WebSocketMessagingAutoConfiguration). 이 실행기는 스레드 하나이고 그 하나를 Redis 구독이 쥐고 있어, 그렇게 되면 CONNECT 부터
    //    아무 프레임도 처리되지 않는다 — 채팅 전체가 멈춘다(ChatStompIntegrationTest 가 잡았다). 주입 후보에서 빼 이 구독만 쓰게 한다.
    //    [JA] Boot 4 は AsyncTaskExecutor の Bean が一つだけならそれを STOMP の受信 · 送信チャネルに使う。この実行器は 1 スレッドで Redis 購読が
    //    握っているため、CONNECT から何も処理されなくなる（チャット全体が止まる）。注入候補から外し、この購読だけが使う。
    @Bean(autowireCandidate = false)
    public ThreadPoolTaskExecutor stompFanoutExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setThreadNamePrefix("stomp-fanout-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        return executor;
    }

    @Bean
    public RedisMessageListenerContainer stompFanoutListener(RedisConnectionFactory connectionFactory, StompFanout fanout) {
        return stompFanoutListener(connectionFactory, fanout, stompFanoutExecutor());
    }

    /** 실행기를 받아 만든다(테스트가 직접 부른다). [JA] 実行器を受け取って作る（テストが直接呼ぶ）。 */
    public RedisMessageListenerContainer stompFanoutListener(RedisConnectionFactory connectionFactory, StompFanout fanout,
            ThreadPoolTaskExecutor stompFanoutExecutor) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.setTaskExecutor(stompFanoutExecutor);
        // 구독은 다른 스레드로 — 운영의 연결 팩토리는 Redisson 이라 구독이 스레드를 쥘 수 있다(Boot 4 의 redisson-spring-data-42 에서
        // 전달 스레드 하나를 구독이 쥐어 메시지가 영영 전달되지 않았다 — ChatStompIntegrationTest). 전달은 그대로 스레드 하나(순서).
        // [JA] 購読は別スレッドで — 本番の接続ファクトリは Redisson で、購読がスレッドを握りうる。配送は従来どおり 1 スレッド（順序）。
        container.setSubscriptionExecutor(new org.springframework.core.task.SimpleAsyncTaskExecutor("stomp-fanout-sub-"));
        container.addMessageListener((message, pattern) -> fanout.onEnvelope(message.getBody()),
                new ChannelTopic(StompFanout.CHANNEL));
        return container;
    }
}
