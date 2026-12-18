package com.project.cart_service.config;

import com.project.common.kafka.avro.AvroDtoDeserializer;
import com.project.common.kafka.avro.CartEmptyRequestAvroMapping;
import com.project.common.kafka.avro.CartRollbackRequestAvroMapping;
import com.project.common.kafka.avro.CouponUseRequestAvroMapping;
import com.google.common.collect.ImmutableMap;
import com.project.common.message.dto.request.UserCreatedRequest;
import com.project.common.message.dto.request.CartEmptyRequest;
import com.project.common.message.dto.request.CartRollbackRequest;
import com.project.common.message.dto.request.CouponRollbackRequest;
import com.project.common.message.dto.request.CouponUseRequest;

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
     * Kafka 보안 프로퍼티(SSL/SASL)는 {@link KafkaSecuritySettings} 한 곳에서 만든다 — 비어 있는 값은 넣지 않는다.
     * [JA] Kafka のセキュリティプロパティ(SSL/SASL)は {@link KafkaSecuritySettings} の一か所で作る — 空の値は入れない。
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

    // 결제 실패 보상은 cart-rollback 리스너가 한다(payment-failed 는 듣지 않는다).
    // [JA] 決済失敗の補償は cart-rollback リスナーが行う(payment-failed は購読しない)。

    /**
     * 오프셋이 없을 때(그룹이 처음 뜸 · 무활동 7일로 오프셋 만료) — 처음부터 읽는다(earliest). 그 사이의 cart-empty 를 건너뛰지 않는다.
     * 다시 읽어도 안전하다 — cart-empty 는 처리 원장(V6)이 거르고, coupon-use · cart-rollback 은 총액을 다시 계산할 뿐이다.
     * [JA] オフセットがないとき — 最初から読む(earliest)。間の cart-empty を飛ばさない。読み直しても安全(処理台帳が重複を除く)。
     */
    static final String AUTO_OFFSET_RESET = "earliest";

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, CouponUseRequest> kafkaListenerContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, CouponUseRequest> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(couponUseConsumerFactory());
        factory.getContainerProperties().setConsumerRebalanceListener(new LoggingRebalanceListener());
        factory.setBatchListener(true);
        factory.setCommonErrorHandler(kafkaErrorHandler);
        factory.getContainerProperties().setObservationEnabled(true);
        return factory;
    }

    @Bean
    public ConsumerFactory<String, CouponUseRequest> couponUseConsumerFactory() {
        // 헤더(__TypeId__)가 있으면 쓰고, 없으면 CouponUseRequest 로 읽는다 — CDC 릴레이는 헤더를 못 싣는다(docs/38 §5 A3).
        // [JA] ヘッダ(__TypeId__)があれば使い、なければ CouponUseRequest として読む — CDC リレーはヘッダを載せられない(docs/38 §5 A3)。

        Map<String, Object> consumerConfigurations = ImmutableMap.<String, Object>builder()
                .put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ConsumerConfig.GROUP_ID_CONFIG, "coupon")
                .put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, RebalanceSettings.assignors(environment))
                .put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)
                // 값 역직렬화기는 아래 생성자의 인스턴스(AvroDtoDeserializer — JSON 도 신뢰 패키지 제한, B-115)만 쓰인다 — 여기에는
                // 값 역직렬화기 설정을 넣지 않는다. [JA] 値のデシリアライザはコンストラクタのインスタンスだけが使われる。
                .put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed")
                .put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, AUTO_OFFSET_RESET)
                .put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
                .putAll(securityProps())
                .build();

        return new DefaultKafkaConsumerFactory<>(consumerConfigurations, new StringDeserializer(),
                new org.springframework.kafka.support.serializer.ErrorHandlingDeserializer<>(
                        // Avro 또는 JSON 을 같은 DTO 로 — 롤링 배포·CDC·e2e 의 JSON 도 읽는다(docs/38 §1.16).
                        // [JA] Avro または JSON を同じ DTO に — ローリングデプロイ・CDC・e2e の JSON も読む(docs/38 §1.16)。
                        new AvroDtoDeserializer<>(new CouponUseRequestAvroMapping())));

    }

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, CartEmptyRequest> cartEmptyContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, CartEmptyRequest> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(cartEmptyConsumerFactory());
        factory.getContainerProperties().setConsumerRebalanceListener(new LoggingRebalanceListener());
        factory.setBatchListener(true);
        factory.setCommonErrorHandler(kafkaErrorHandler);
        factory.getContainerProperties().setObservationEnabled(true);
        return factory;
    }

    @Bean
    public ConsumerFactory<String, CartEmptyRequest> cartEmptyConsumerFactory() {
        // 헤더(__TypeId__)가 있으면 쓰고, 없으면 CartEmptyRequest 로 읽는다 — CDC 릴레이는 헤더를 못 싣는다(docs/38 §5 A3).
        // [JA] ヘッダ(__TypeId__)があれば使い、なければ CartEmptyRequest として読む — CDC リレーはヘッダを載せられない(docs/38 §5 A3)。

        Map<String, Object> consumerConfigurations = ImmutableMap.<String, Object>builder()
                .put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ConsumerConfig.GROUP_ID_CONFIG, "cart")
                .put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, RebalanceSettings.assignors(environment))
                .put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)
                // 값 역직렬화기는 아래 생성자의 인스턴스(AvroDtoDeserializer — JSON 도 신뢰 패키지 제한, B-115)만 쓰인다 — 여기에는
                // 값 역직렬화기 설정을 넣지 않는다. [JA] 値のデシリアライザはコンストラクタのインスタンスだけが使われる。
                 .put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed")
                .put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, AUTO_OFFSET_RESET)
                .put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
                .putAll(securityProps())
                .build();


        return new DefaultKafkaConsumerFactory<>(consumerConfigurations, new StringDeserializer(),
                new org.springframework.kafka.support.serializer.ErrorHandlingDeserializer<>(
                        // Avro 또는 JSON 을 같은 DTO 로 — 롤링 배포·CDC·e2e 의 JSON 도 읽는다(docs/38 §1.16).
                        // [JA] Avro または JSON を同じ DTO に — ローリングデプロイ・CDC・e2e の JSON も読む(docs/38 §1.16)。
                        new AvroDtoDeserializer<>(new CartEmptyRequestAvroMapping())));
    }

    @Bean
    ConcurrentKafkaListenerContainerFactory<String, CartRollbackRequest> cartRollbackContainerFactory() {
        ConcurrentKafkaListenerContainerFactory<String, CartRollbackRequest> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(cartRollbackConsumerFactory());
        factory.getContainerProperties().setConsumerRebalanceListener(new LoggingRebalanceListener());
        factory.setBatchListener(true);
        factory.setCommonErrorHandler(kafkaErrorHandler);
        factory.getContainerProperties().setObservationEnabled(true);
        return factory;
    }

    @Bean
    public ConsumerFactory<String, CartRollbackRequest> cartRollbackConsumerFactory() {
        // 헤더(__TypeId__)가 있으면 쓰고, 없으면 CartRollbackRequest 로 읽는다 — CDC 릴레이는 헤더를 못 싣는다(docs/38 §5 A3).
        // [JA] ヘッダ(__TypeId__)があれば使い、なければ CartRollbackRequest として読む — CDC リレーはヘッダを載せられない(docs/38 §5 A3)。

        Map<String, Object> consumerConfigurations = ImmutableMap.<String, Object>builder()
                .put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ConsumerConfig.GROUP_ID_CONFIG, "cart-rollback")
                .put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, RebalanceSettings.assignors(environment))
                .put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class)
                // 값 역직렬화기는 아래 생성자의 인스턴스(AvroDtoDeserializer — JSON 도 신뢰 패키지 제한, B-115)만 쓰인다 — 여기에는
                // 값 역직렬화기 설정을 넣지 않는다. [JA] 値のデシリアライザはコンストラクタのインスタンスだけが使われる。
                 .put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed")
                .put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, AUTO_OFFSET_RESET)
                .put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
                .putAll(securityProps())
                .build();


        return new DefaultKafkaConsumerFactory<>(consumerConfigurations, new StringDeserializer(),
                new org.springframework.kafka.support.serializer.ErrorHandlingDeserializer<>(
                        // Avro 또는 JSON 을 같은 DTO 로 — 롤링 배포·CDC·e2e 의 JSON 도 읽는다(docs/38 §1.16).
                        // [JA] Avro または JSON を同じ DTO に — ローリングデプロイ・CDC・e2e の JSON も読む(docs/38 §1.16)。
                        new AvroDtoDeserializer<>(new CartRollbackRequestAvroMapping())));
    }
}
