package com.project.chat_service.common.config.kafka;

import com.project.common.kafka.avro.AvroDtoDeserializer;
import com.google.common.collect.ImmutableMap;
import com.project.common.message.dto.request.UserCreatedRequest;
import com.project.chat_service.dto.MessageDto;
import com.project.chat_service.model.ChatMessage;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import com.project.common.config.KafkaSecuritySettings;
import com.project.common.kafka.LoggingRebalanceListener;
import com.project.common.kafka.RebalanceSettings;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;

import java.util.HashMap;
import java.util.Map;

@EnableKafka
@Configuration
public class KafkaConsumerConfig {

    /**
     * Kafka 보안 프로퍼티(SSL/SASL)는 {@link KafkaSecuritySettings} 한 곳에서 만든다 — 빈 값은 넣지 않아
     * SSL 을 켜도 빈 경로로 죽지 않는다.
     * [JA] Kafka のセキュリティプロパティ(SSL/SASL)は {@link KafkaSecuritySettings} 一か所で作る — 空の値は入れないので SSL を有効にしても空のパスで落ちない。
     */
    @Autowired
    private Environment environment;

    private Map<String, Object> securityProps() {
        return KafkaSecuritySettings.from(environment);
    }

    // 재시도+DLT 격리 (KafkaDltConfig, docs/11 §3) — poison message 파티션 블로킹 방지
    // [JA] リトライ + DLT 隔離(KafkaDltConfig, docs/11 §3) — poison message によるパーティションのブロッキング防止
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.kafka.listener.DefaultErrorHandler kafkaErrorHandler;

    @Value("${kafka.url}")
    private String kafkaServerUrl;

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, MessageDto> kafkaListenerContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, MessageDto> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory());
        factory.getContainerProperties().setConsumerRebalanceListener(new LoggingRebalanceListener());
        factory.setCommonErrorHandler(kafkaErrorHandler);
        factory.getContainerProperties().setObservationEnabled(true);
        return factory;
    }

    @Bean
    public ConsumerFactory<String, MessageDto> consumerFactory() {
        // 리스너(MessageConsumer)가 받는 타입은 MessageDto 다. 값 역직렬화기는 아래 생성자에 인스턴스로 넘긴다 — 맵의
        // VALUE_DESERIALIZER 는 그 인스턴스에 밀려 쓰이지 않으므로 두지 않는다.
        // [JA] 値のデシリアライザはコンストラクタに渡す — マップの値は使われないので置かない。
        Map<String, Object> consumerConfigurations = ImmutableMap.<String, Object>builder()
                .put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ConsumerConfig.GROUP_ID_CONFIG, "chat")
                .put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, RebalanceSettings.assignors(environment))
                .put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)
                // 오프셋이 없으면 처음부터 — latest 면 그룹이 처음 뜨거나 오프셋이 만료된 사이의 메시지를 저장하지 않고 건너뛴다.
                // 다시 읽은 옛 메시지는 저장만 하고 뿌리지 않는다(MessageConsumer.liveWindow, docs/89 §2-1).
                // [JA] オフセットがなければ最初から。読み直した古いメッセージは保存だけで配信しない。
                .put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                .putAll(securityProps())
                .build();

        return new DefaultKafkaConsumerFactory<>(consumerConfigurations, new StringDeserializer(),
                new org.springframework.kafka.support.serializer.ErrorHandlingDeserializer<>(
                        // Avro 또는 JSON 을 MessageDto 로 — 리스너(MessageConsumer)가 받는 타입이다(docs/38 §1.16).
                        // [JA] Avro または JSON を MessageDto に — リスナー(MessageConsumer)が受け取る型である(docs/38 §1.16)。
                        new AvroDtoDeserializer<>(new ChatMessageAvroMapping())));
    }
    // 다른 서비스의 그룹 id(예: "notification")를 쓰는 팩토리를 두지 않는다 — 리스너를 붙이면 두 서비스가 파티션을 나눠 가져
    //    서로의 메시지를 조용히 잃는다(B-92).
    // [JA] 他サービスのグループ id を使うファクトリは置かない — パーティションを分け合い互いのメッセージを失う(B-92)。

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, UserCreatedRequest> userCreatedContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, UserCreatedRequest> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(userCreatedConsumerFactory());
        factory.getContainerProperties().setConsumerRebalanceListener(new LoggingRebalanceListener());
        factory.setBatchListener(true);
        factory.setCommonErrorHandler(kafkaErrorHandler);
        factory.getContainerProperties().setObservationEnabled(true);
        return factory;
    }

    @Bean
    public ConsumerFactory<String, UserCreatedRequest> userCreatedConsumerFactory() {
        // 값은 아래 생성자의 AvroDtoDeserializer 가 읽는다(Avro 또는 JSON) — 맵에는 두지 않는다(위 consumerFactory 와 같다).
        // [JA] 値は下のコンストラクタの AvroDtoDeserializer が読む(Avro または JSON) — マップには置かない(上の consumerFactory と同じ)。
        Map<String, Object> consumerConfigurations = ImmutableMap.<String, Object>builder()
                .put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ConsumerConfig.GROUP_ID_CONFIG, "user-3")
                .put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, RebalanceSettings.assignors(environment))
                .put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)
                // earliest — latest 면 그룹 오프셋이 만료되거나(7일 무활동) 새 클러스터에서 처음 뜰 때 그 사이의 가입 이벤트를
                //    건너뛰어, 그 회원은 임시 닉네임으로만 남는다(user-updated 는 이후 변경만 준다). 다시 읽어도 안전하다 — 있는 행은
                //    applyProfile(시각 0)이 거른다.
                // [JA] earliest — latest だとオフセット失効や新クラスタでの初回起動時にその間の加入イベントを飛ばし、仮ニックネームのまま
                //    残る。再読込は安全 — 既存行は applyProfile(時刻 0)が弾く。
                .put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                .putAll(securityProps())
                .build();

        return new DefaultKafkaConsumerFactory<>(consumerConfigurations, new StringDeserializer(),
                new org.springframework.kafka.support.serializer.ErrorHandlingDeserializer<>(
                        // user-service 는 user-created 를 Avro 로 쓴다 — JsonDeserializer 로는 모든 가입 이벤트가 역직렬화에서
                        //    실패해 DLT 로 간다. Avro 또는 JSON 을 같은 DTO 로 읽는다 — coupon 과 같다(docs/38 §1.16, docs/48 §6-⑤).
                        // [JA] user-service は user-created を Avro で書く — JsonDeserializer ではすべての加入イベントが逆シリアル化で失敗して DLT に行く。
                        //      Avro でも JSON でも同じ DTO で読む — coupon と同じ(docs/38 §1.16, docs/48 §6-⑤)。
                        new AvroDtoDeserializer<>(new com.project.common.kafka.avro.UserCreatedRequestAvroMapping())));
    }

    /**
     * {@code user-updated}·{@code user-deleted} — 원본의 프로필 변경·탈퇴(docs/48 §6-⑤). 값은 JSON 문자열이고
     * 리스너가 필드 이름으로 읽는다. 컨슈머 그룹은 리스너의 {@code id} 가 된다(chat-user-updated·chat-user-deleted —
     * {@code @KafkaListener} 의 id 가 그룹을 덮어쓴다). user-created 와 그룹이 나뉘어 있어 한쪽의 DLT 격리·재처리가
     * 다른 쪽의 오프셋을 건드리지 않는다. 아래 GROUP_ID 는 id 없이 이 팩토리를 쓰는 리스너의 기본값일 뿐이다.
     *
     * <p>[JA] {@code user-updated}・{@code user-deleted} — 原本のプロフィール変更・退会(docs/48 §6-⑤)。値は JSON 文字列でリスナーがフィールド名で読む。コンシューマグループはリスナーの {@code id} になる(chat-user-updated・chat-user-deleted — {@code @KafkaListener} の id がグループを上書きする)。user-created とグループが分かれているので、一方の DLT 隔離・再処理がもう一方のオフセットに触れない。下の GROUP_ID は id なしでこのファクトリを使うリスナーのデフォルト値にすぎない。
     */
    @Bean
    ConcurrentKafkaListenerContainerFactory<String, String> userLifecycleContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(userLifecycleConsumerFactory());
        factory.getContainerProperties().setConsumerRebalanceListener(new LoggingRebalanceListener());
        factory.setBatchListener(true);
        factory.setCommonErrorHandler(kafkaErrorHandler);
        factory.getContainerProperties().setObservationEnabled(true);
        return factory;
    }

    @Bean
    public ConsumerFactory<String, String> userLifecycleConsumerFactory() {
        Map<String, Object> consumerConfigurations = ImmutableMap.<String, Object>builder()
                .put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ConsumerConfig.GROUP_ID_CONFIG, "chat-user-lifecycle")
                .put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, RebalanceSettings.assignors(environment))
                .put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)
                .put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)
                // 탈퇴는 놓치면 안 된다 — 이 그룹이 처음 뜨기 전에 쌓인 것부터 읽는다. 처리는 멱등하다.
                // [JA] 退会は取りこぼしてはならない — このグループが初めて立ち上がる前に溜まったものから読む。処理は冪等である。
                .put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                .putAll(securityProps())
                .build();

        return new DefaultKafkaConsumerFactory<>(consumerConfigurations, new StringDeserializer(),
                new StringDeserializer());
    }

}
