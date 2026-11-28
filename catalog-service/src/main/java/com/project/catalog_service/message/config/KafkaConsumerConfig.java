package com.project.catalog_service.message.config;

import com.project.common.kafka.avro.AvroDtoDeserializer;
import com.project.common.kafka.avro.ProductUpdateRequestAvroMapping;
import com.google.common.collect.ImmutableMap;
import com.project.common.message.dto.request.UserCreatedRequest;
import com.project.common.message.dto.request.CartEmptyRequest;
import com.project.common.message.dto.request.CartRollbackRequest;
import com.project.common.message.dto.request.CouponRollbackRequest;
import com.project.common.message.dto.request.CouponUseRequest;
import com.project.common.message.dto.request.ProductUpdateRequest;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import com.project.common.config.KafkaSecuritySettings;
import com.project.common.kafka.LoggingRebalanceListener;
import com.project.common.kafka.RebalanceSettings;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.support.serializer.JsonDeserializer;

import java.util.HashMap;
import java.util.Map;

@EnableKafka
@Configuration
public class KafkaConsumerConfig {

    /**
     * Kafka 보안 프로퍼티(SSL/SASL)는 {@link KafkaSecuritySettings} 한 곳에서 만든다.
     * 예전에는 이 클래스마다 같은 여섯 줄을 복제했고, 값이 비어 있어도 그대로 넣어
     * SSL 을 켜는 순간 빈 경로로 죽는 조합이었다.
     *
     * <p>[JA] Kafka のセキュリティプロパティ(SSL/SASL)は KafkaSecuritySettings 一か所で作る。
     * 以前はクラスごとに同じ六行を複製し、値が空でもそのまま入れていたので、SSL を有効にした瞬間に空のパスで死ぬ組み合わせだった。
     */
    @Autowired
    private Environment environment;

    private Map<String, Object> securityProps() {
        return KafkaSecuritySettings.from(environment);
    }

    @Value("${kafka.url}")
    private String kafkaServerUrl;

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, ProductUpdateRequest> kafkaListenerContainerFactory(
            org.springframework.kafka.listener.DefaultErrorHandler kafkaErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, ProductUpdateRequest> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(productUpdateonsumerFactory());
        factory.getContainerProperties().setConsumerRebalanceListener(new LoggingRebalanceListener());
        factory.setBatchListener(true);
        // 재시도+DLT 격리 (KafkaDltConfig). 없으면 poison message 가 파티션을 무한 블로킹한다.
        // [JA] リトライ + DLT 隔離(KafkaDltConfig)。なければ poison message がパーティションを無限にブロックする。
        factory.setCommonErrorHandler(kafkaErrorHandler);
        // 분산 추적: 컨슈머 스팬 생성 + traceId 전파 (micrometer-tracing)
        // [JA] 分散トレーシング: コンシューマのスパン生成 + traceId 伝播(micrometer-tracing)
        factory.getContainerProperties().setObservationEnabled(true);
        return factory;
    }

    /**
     * 검색 기록(search-performed, docs/103 §3) — 값은 JSON 문자열, 리스너가 직접 읽는다(새 DTO 역직렬화기를 두지 않는다).
     * 묶음 하나 = 집계 트랜잭션 하나. 오프셋이 없으면 처음부터 — 집계는 다시 읽으면 두 번 세지만 그 일은 그룹이 처음 뜰 때 한 번뿐이다.
     * [JA] 検索ログ — 値は JSON 文字列、リスナーが自分で読む。一束 = 集計トランザクション一つ。
     */
    @Bean
    ConcurrentKafkaListenerContainerFactory<String, String> searchLogListenerContainerFactory(
            org.springframework.kafka.listener.DefaultErrorHandler kafkaErrorHandler) {
        Map<String, Object> props = ImmutableMap.<String, Object>builder()
                .put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ConsumerConfig.GROUP_ID_CONFIG, com.project.catalog_service.searchlog.SearchLogTopics.GROUP)
                .put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, RebalanceSettings.assignors(environment))
                .put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                .put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
                .put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 500)
                .putAll(securityProps())
                .build();
        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(),
                new org.springframework.kafka.support.serializer.ErrorHandlingDeserializer<>(new StringDeserializer())));
        factory.getContainerProperties().setConsumerRebalanceListener(new LoggingRebalanceListener());
        factory.setBatchListener(true);
        factory.setCommonErrorHandler(kafkaErrorHandler);
        factory.getContainerProperties().setObservationEnabled(true);
        return factory;
    }

    @Bean
    public ConsumerFactory<String, ProductUpdateRequest> productUpdateonsumerFactory() {
        // 헤더(__TypeId__)가 있으면 쓰고, 없으면 ProductUpdateRequest 로 읽는다 — CDC 릴레이는 헤더를 못 싣는다(docs/38 §5 A3).
        // [JA] ヘッダー(__TypeId__)があれば使い、なければ ProductUpdateRequest として読む — CDC リレーはヘッダーを載せられない(docs/38 §5 A3)。
        JsonDeserializer<ProductUpdateRequest> deserializer = new JsonDeserializer<>(ProductUpdateRequest.class, true);
        com.project.common.kafka.KafkaTrustedPackages.trustMessageDtos(deserializer);  // B-115: "*" 금지 — 메시지 DTO 패키지만 ／ [JA] B-115: "*" 禁止 — メッセージ DTO パッケージのみ

        Map<String, Object> consumerConfigurations = ImmutableMap.<String, Object>builder()
                .put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ConsumerConfig.GROUP_ID_CONFIG, "product")
                .put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, RebalanceSettings.assignors(environment))
                .put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)
                .put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, deserializer)
                // 오프셋이 없으면(그룹이 처음 뜸 · 무활동으로 만료 · 새 Kafka 클러스터) 처음부터 — 🐛 예전 latest 는 그 사이의 메시지를 건너뛰었다.
                // 다시 읽어도 안전하다 — 결제 확정 차감은 eventId 처리 원장(processed_event)이 거른다. [JA] 最初から — 処理台帳が重複を除く(docs/89 §2-1)。
                .put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
                .put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed")
                .put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
                .putAll(securityProps())
                .build();

        // ErrorHandlingDeserializer: 역직렬화 실패가 컨슈머 스레드에서 무한 재폴링을 유발하는 대신
        // DefaultErrorHandler(→DLT)로 전달되도록 감싼다.
        // [JA] ErrorHandlingDeserializer: デシリアライズ失敗がコンシューマスレッドで無限再ポーリングを起こす代わりに
        //      DefaultErrorHandler(→DLT)へ渡されるよう包む。
        return new DefaultKafkaConsumerFactory<>(consumerConfigurations, new StringDeserializer(),
                new org.springframework.kafka.support.serializer.ErrorHandlingDeserializer<>(
                        // Avro 또는 JSON 을 같은 DTO 로 — 롤링 배포·CDC·e2e 의 JSON 도 읽는다(docs/38 §1.16).
                        // [JA] Avro でも JSON でも同じ DTO に — ローリングデプロイ・CDC・e2e の JSON も読む(docs/38 §1.16)。
                        new AvroDtoDeserializer<>(new ProductUpdateRequestAvroMapping())));
    }

}
