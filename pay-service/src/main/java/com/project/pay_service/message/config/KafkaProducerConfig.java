package com.project.pay_service.message.config;

import com.google.common.collect.ImmutableMap;

import com.project.common.message.dto.request.UserCreatedRequest;
import com.project.common.message.dto.response.PaymentResponse;

import org.apache.kafka.clients.producer.ProducerConfig;
import com.project.common.kafka.AggregateKeyPartitioner;
import com.project.common.kafka.avro.AvroDtoSerializer;
import com.project.common.kafka.avro.PaymentResponseAvroMapping;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import com.project.common.config.KafkaSecuritySettings;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;

import java.util.Map;

@EnableKafka
@Configuration
public class KafkaProducerConfig {

    /**
     * Kafka 보안 프로퍼티(SSL/SASL)는 {@link KafkaSecuritySettings} 한 곳에서 만든다 — 비어 있는 값은 넣지 않는다.
     * [JA] Kafka のセキュリティプロパティ(SSL/SASL)は {@link KafkaSecuritySettings} 一か所で作る — 空の値は入れない。
     */
    @Autowired
    private Environment environment;

    private Map<String, Object> securityProps() {
        return KafkaSecuritySettings.from(environment);
    }
    @Value("${kafka.url}")
    private String kafkaServerUrl;

    /** 발행 기다림의 상한(릴레이의 행 잠금 보유 시간) — 메타데이터를 기다리는 send() 자체도 이만큼만 막힌다(PY6 — 기본값은 60초). */
    // [JA] 発行待ちの上限(リレーの行ロック保持時間) — メタデータを待つ send() 自体もこの時間だけ塞がる(PY6 — 既定は 60 秒)。
    @Value("${pay-service.outbox-publish-timeout-ms:5000}")
    private long publishTimeoutMs = 5000;
    
    //Kafka ProduceFactory를 생성하는 Bean 메서드
    // [JA] Kafka の ProducerFactory を生成する Bean メソッド

    @Bean
    public ProducerFactory<String, PaymentResponse> paymentResponseProducerFactory() {
        // 값은 Avro 단일 객체 인코딩(docs/38 §1.16). 인스턴스로 넘기므로 맵의 VALUE_SERIALIZER 는 무시된다.
        // [JA] 値は Avro 単一オブジェクトエンコーディング(docs/38 §1.16)。インスタンスで渡すのでマップの
        //      VALUE_SERIALIZER は無視される。
        return new DefaultKafkaProducerFactory<>(producerConfig(),
                new StringSerializer(), new AvroDtoSerializer<>(new PaymentResponseAvroMapping()));
    }
    // Kafka Producer 구성을 위한 설정값들을 포함한 맵을 반환하는 메서드
    // [JA] Kafka Producer 構成のための設定値を含むマップを返すメソッド
    @Bean
    public Map<String, Object> producerConfig() {
        return ImmutableMap.<String, Object>builder()
                .put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class)
                .put(ProducerConfig.PARTITIONER_CLASS_CONFIG, AggregateKeyPartitioner.class)
                .put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class)                
                // 트랜잭션 없음, 멱등만 — 아웃박스 릴레이는 ack 뒤에 COMPLETED 를 찍는다(docs/38 §1.17)
                // [JA] トランザクションなし、冪等のみ — アウトボックスリレーは ack の後に COMPLETED を付ける(docs/38 §1.17)
                .put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true)
                .put(ProducerConfig.ACKS_CONFIG, "all")
                // 기본 max.block.ms(60초)면 브로커 메타데이터를 기다리는 동안 send() 가 60초 막혀 "5초 = 잠금 보유 상한" 이 깨진다.
                // [JA] 既定の max.block.ms(60 秒)だとブローカーのメタデータを待つ間 send() が 60 秒塞がり「5 秒 = ロック保持上限」が崩れる。
                .put(ProducerConfig.MAX_BLOCK_MS_CONFIG, publishTimeoutMs)
                .putAll(securityProps())
                .build();
    }
   
    @Bean
    public KafkaTemplate<String, PaymentResponse> kafkaTemplate() {
        return new KafkaTemplate<>(paymentResponseProducerFactory());
    }

     
}
