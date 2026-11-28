package com.project.catalog_service.searchlog;

import com.google.common.collect.ImmutableMap;
import com.project.common.config.KafkaSecuritySettings;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * 검색 기록 전용 프로듀서 — 검색 요청 스레드를 막지 않는 것이 먼저다.
 *
 * <p>다른 프로듀서(멱등 · acks=all · max.block 기본 60초)를 쓰면 브로커가 죽었을 때 비컨 요청 스레드가 메타데이터를 60초 기다린다.
 * 여기서는 막힘 1초 · acks=1 · 짧은 전달 상한 — 못 보내면 버리고 계수기만 올린다(분석용, docs/103 §3).
 * 아웃박스를 쓰지 않는 이유도 같다: 검색마다 DB 에 한 줄을 쓰면 읽기 경로에 쓰기 부하가 붙는다.
 *
 * <p>[JA] 検索ログ専用のプロデューサー — 検索要求のスレッドを止めないことが先。ブロック 1 秒 · acks=1 · 短い配送上限、
 * 送れなければ捨ててカウンターだけ上げる(分析用)。アウトボックスを使わないのは、検索ごとに DB へ書くと読み取り経路に負荷が乗るから。
 */
@Configuration
public class SearchLogKafkaConfig {

    @Bean
    public KafkaTemplate<String, String> searchLogKafkaTemplate(Environment environment,
            @Value("${kafka.url}") String kafkaServerUrl) {
        Map<String, Object> props = ImmutableMap.<String, Object>builder()
                .put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafkaServerUrl)
                .put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class)
                .put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class)
                .put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, false)
                .put(ProducerConfig.ACKS_CONFIG, "1")
                .put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 1000)
                .put(ProducerConfig.LINGER_MS_CONFIG, 50)
                .put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 3000)
                .put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 10000)
                .putAll(KafkaSecuritySettings.from(environment))
                .build();
        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(props));
    }
}
