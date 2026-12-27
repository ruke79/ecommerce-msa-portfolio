package com.project.order_service.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import org.testcontainers.utility.DockerImageName;

import tools.jackson.databind.json.JsonMapper;
import com.project.common.message.dto.request.CartEmptyRequest;
import com.project.common.message.dto.request.CouponRollbackRequest;
import com.project.common.message.dto.request.ProductUpdateRequest;
import com.project.common.outbox.OutboxStatus;
import com.project.order_service.outbox.model.PaymentOutboxEvent;
import com.project.order_service.ports.output.message.publisher.CartEmptyKafkaPublisher;
import com.project.order_service.ports.output.message.publisher.ProductUpdateKafkaPublisher;

/**
 * 트랜잭션 프로듀서 × DB 트랜잭션 × 실제 Kafka — "DB 가 롤백되면 메시지도 나가지 않는다" 를 고정한다(docs/37 §2.2 · §7).
 *
 * <p>운영과 같은 {@link KafkaProducerConfig}(쿠폰 보상 템플릿의 {@code transactional.id}) · 같은 발행기를 쓴다.
 * 2026-12-27 에 사가의 보상(쿠폰 · 장바구니)이 아웃박스로 옮겨가 {@code TransactionalSends.run}(DB 트랜잭션에 붙는 발송)을
 * 쓰는 운영 코드는 남아 있지 않다 — 그 보장 자체는 여기서 템플릿으로 직접 고정한다(다시 쓰는 곳이 생기면 이 성질에 기댄다).
 * 아웃박스로 옮긴 지금은 <b>롤백되면 행이 없어 애초에 보내지 않는다</b>(브로커에 쓰였다 버려지지도 않는다).
 * DB 는 실제 PostgreSQL + {@code DataSourceTransactionManager} — Kafka 트랜잭션이 붙는 곳은 트랜잭션 관리자의 종류가 아니라
 * {@code TransactionSynchronizationManager} 다(JPA 도 같은 길).
 *
 * <ul>
 *   <li>보는 쪽은 둘 — {@code read_committed}(운영 컨슈머)와 {@code read_uncommitted}(대조: 레코드가 브로커에 실제로
 *       쓰였다가 버려진 것인지, 아예 보내지 않은 것인지 가른다).</li>
 *   <li>아웃박스 릴레이의 발행은 반대다 — DB 트랜잭션 안에서 불려도 <b>자기 Kafka 트랜잭션을 먼저 커밋</b>해야 한다.
 *       DB 트랜잭션에 붙으면 'COMPLETED 를 적고 DB 커밋 → 그 뒤 Kafka 커밋' 이라, Kafka 커밋이 실패하면 메시지는
 *       버려지는데 아웃박스는 끝난 것으로 남는다(재고 차감 · 복원이 사라진다).</li>
 * </ul>
 *
 * <p>[JA] トランザクショナルプロデューサー × DB トランザクション × 実 Kafka —「DB がロールバックすればメッセージも出ない」を固定する。
 * アウトボックスのリレーは逆で、DB トランザクションの中でも自分の Kafka トランザクションを先にコミットしなければならない
 * (DB に乗ると COMPLETED の後で Kafka のコミットが失敗したときメッセージだけが消える)。
 */
@Tag("containers")
@DisplayName("트랜잭션 프로듀서 × DB 트랜잭션 × 실제 Kafka — 롤백이면 메시지도 없다 · 릴레이는 먼저 커밋한다")
class KafkaTransactionRollbackTest {

    static final ConfluentKafkaContainer KAFKA = new ConfluentKafkaContainer(
            DockerImageName.parse("mirror.gcr.io/confluentinc/cp-kafka:7.6.1").asCompatibleSubstituteFor("confluentinc/cp-kafka"));

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"));

    static final String COUPON_ROLLBACK = "coupon-rollback";

    static AnnotationConfigApplicationContext context;
    static TransactionTemplate tx;
    static JdbcTemplate jdbc;
    static KafkaTemplate<String, CouponRollbackRequest> couponTemplate;
    static ProductUpdateKafkaPublisher productUpdate;
    static CartEmptyKafkaPublisher cartEmpty;

    @Configuration
    @EnableTransactionManagement
    static class Wiring {

        @Bean
        DataSource dataSource() {
            return new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        CartEmptyKafkaPublisher cartEmptyKafkaPublisher(KafkaTemplate<String, CartEmptyRequest> template) {
            return new CartEmptyKafkaPublisher(template, com.project.common.json.PlainJson.MAPPER);
        }

        @Bean
        ProductUpdateKafkaPublisher productUpdateKafkaPublisher(KafkaTemplate<String, ProductUpdateRequest> template) {
            return new ProductUpdateKafkaPublisher(template, com.project.common.json.PlainJson.MAPPER);
        }
    }

    @BeforeAll
    static void start() throws Exception {
        KAFKA.start();
        POSTGRES.start();
        try (AdminClient admin = AdminClient.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(COUPON_ROLLBACK, 1, (short) 1),
                    new NewTopic(ProductUpdateKafkaPublisher.TOPIC, 1, (short) 1),
                    new NewTopic(CartEmptyKafkaPublisher.TOPIC, 1, (short) 1))).all().get();
        }
        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("test", Map.of("kafka.url", KAFKA.getBootstrapServers())));
        context.register(KafkaProducerConfig.class, Wiring.class);
        context.refresh();
        tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));
        jdbc.execute("create table saga_note (id varchar(64) primary key)");
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, CouponRollbackRequest> template =
                (KafkaTemplate<String, CouponRollbackRequest>) context.getBean("couponRollbackKafkaTemplate");
        couponTemplate = template;
        productUpdate = context.getBean(ProductUpdateKafkaPublisher.class);
        cartEmpty = context.getBean(CartEmptyKafkaPublisher.class);
    }

    @AfterAll
    static void stop() {
        if (context != null) {
            context.close();
        }
        POSTGRES.stop();
        KAFKA.stop();
    }

    @Test
    @DisplayName("🔴 DB 트랜잭션이 롤백되면 보상 메시지는 read_committed 컨슈머에게 보이지 않는다 — 브로커에는 쓰였다가 버려졌다")
    void rollbackHidesTheMessage() {
        long user = uniqueUser();
        tx.executeWithoutResult(status -> {
            jdbc.update("insert into saga_note (id) values (?)", "rollback-" + user);
            com.project.common.kafka.TransactionalSends.run(couponTemplate,
                    ops -> ops.send(COUPON_ROLLBACK, String.valueOf(user), new CouponRollbackRequest(user, "WELCOME", 1L)));
            // 대조 — 롤백 전에 레코드가 브로커에 실제로 쓰였다(보내지 않아서 안 보이는 것이 아니다). 롤백 뒤에 보면 늦다:
            // 아직 나가지 않은 묶음은 abort 가 버려 read_uncommitted 로도 없다.
            // [JA] 対照 — ロールバック前にレコードがブローカーへ実際に書かれた。ロールバック後に見ると遅い(未送信のバッチは abort が捨てる)。
            assertThat(await(COUPON_ROLLBACK, String.valueOf(user), "read_uncommitted", 1))
                    .as("read_uncommitted 로는 커밋 전 레코드가 보인다 — 발송은 실제로 일어났다").isEqualTo(1);
            status.setRollbackOnly();
        });

        assertThat(await(COUPON_ROLLBACK, String.valueOf(user), "read_committed", 1))
                .as("롤백된 DB 트랜잭션의 메시지가 운영 컨슈머(read_committed)에게 보였다").isZero();
        assertThat(jdbc.queryForObject("select count(*) from saga_note where id = ?", Integer.class, "rollback-" + user)).isZero();
    }

    @Test
    @DisplayName("DB 트랜잭션이 커밋되면 메시지도 보인다 — 커밋 전에는 보이지 않는다")
    void commitShowsTheMessageOnlyAfterDbCommit() {
        long user = uniqueUser();
        AtomicReference<Integer> seenBeforeCommit = new AtomicReference<>();
        tx.executeWithoutResult(status -> {
            jdbc.update("insert into saga_note (id) values (?)", "commit-" + user);
            com.project.common.kafka.TransactionalSends.run(couponTemplate,
                    ops -> ops.send(COUPON_ROLLBACK, String.valueOf(user), new CouponRollbackRequest(user, "WELCOME", 2L)));
            assertThat(await(COUPON_ROLLBACK, String.valueOf(user), "read_uncommitted", 1)).isEqualTo(1);
            seenBeforeCommit.set(await(COUPON_ROLLBACK, String.valueOf(user), "read_committed", 1));
        });

        assertThat(seenBeforeCommit.get()).as("DB 커밋 전에 메시지가 먼저 보였다 — DB 가 롤백돼도 되돌릴 수 없다").isZero();
        assertThat(await(COUPON_ROLLBACK, String.valueOf(user), "read_committed", 1)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from saga_note where id = ?", Integer.class, "commit-" + user)).isEqualTo(1);
    }

    @Test
    @DisplayName("트랜잭션 밖에서 불러도(환불 · 취소 경로) 보내고 커밋한다")
    void outsideAnyTransactionItStillSends() {
        long user = uniqueUser();
        com.project.common.kafka.TransactionalSends.run(couponTemplate,
                    ops -> ops.send(COUPON_ROLLBACK, String.valueOf(user), new CouponRollbackRequest(user, "WELCOME", 3L)));

        assertThat(await(COUPON_ROLLBACK, String.valueOf(user), "read_committed", 1)).isEqualTo(1);
    }

    @Test
    @DisplayName("🔴 아웃박스 릴레이의 발행은 DB 트랜잭션 안에서도 먼저 커밋된다 — COMPLETED 를 적을 때 메시지는 이미 보인다")
    void relayPublishCommitsBeforeTheOutboxIsMarked() throws Exception {
        String eventId = "order-" + UUID.randomUUID();
        ProductUpdateRequest request = new ProductUpdateRequest();
        request.setEventId(eventId);
        PaymentOutboxEvent outbox = new PaymentOutboxEvent(eventId, "ORDER", "product-update",
                com.project.common.json.PlainJson.MAPPER.writeValueAsString(request), OutboxStatus.STARTED);
        List<OutboxStatus> marked = new ArrayList<>();
        AtomicReference<Integer> seenWhenMarked = new AtomicReference<>();

        tx.executeWithoutResult(status -> {
            jdbc.update("insert into saga_note (id) values (?)", eventId);
            productUpdate.publish(outbox, (event, outboxStatus) -> {
                marked.add(outboxStatus);
                seenWhenMarked.set(await(ProductUpdateKafkaPublisher.TOPIC, eventId, "read_committed", 1));
            });
            // 릴레이의 DB 트랜잭션이 그 뒤에 깨져도(다른 행의 실패 · 커밋 실패) 메시지는 이미 나갔다 — 다음 폴링이 다시 보내고
            // catalog 가 eventId 로 거른다(적어도 한 번). 반대(메시지는 버려지고 COMPLETED 만 남음)는 되돌릴 길이 없다.
            // [JA] リレーの DB トランザクションが後で壊れてもメッセージは既に出ている — 次のポーリングが再送し catalog が eventId で弾く。
            status.setRollbackOnly();
        });

        assertThat(marked).containsExactly(OutboxStatus.COMPLETED);
        assertThat(seenWhenMarked.get())
                .as("COMPLETED 를 적는 순간 메시지가 아직 커밋되지 않았다 — DB 커밋 뒤 Kafka 커밋이 실패하면 메시지만 사라진다")
                .isEqualTo(1);
        assertThat(await(ProductUpdateKafkaPublisher.TOPIC, eventId, "read_committed", 1))
                .as("릴레이의 DB 트랜잭션이 롤백돼도 이미 커밋된 메시지는 남는다(다음 폴링이 다시 보낸다 — 적어도 한 번)").isEqualTo(1);
    }

    @Test
    @DisplayName("🔴 cart-empty 릴레이 발행도 같다 — COMPLETED 를 적을 때 이미 커밋돼 있다")
    void cartEmptyRelayPublishCommitsBeforeTheOutboxIsMarked() throws Exception {
        long user = uniqueUser();
        CartEmptyRequest request = new CartEmptyRequest(user, false);
        PaymentOutboxEvent outbox = new PaymentOutboxEvent("order-" + user, "ORDER", "cart-empty",
                com.project.common.json.PlainJson.MAPPER.writeValueAsString(request), OutboxStatus.STARTED);
        AtomicReference<Integer> seenWhenMarked = new AtomicReference<>();

        tx.executeWithoutResult(status -> cartEmpty.publish(outbox, (event, outboxStatus) ->
                seenWhenMarked.set(await(CartEmptyKafkaPublisher.TOPIC, String.valueOf(user), "read_committed", 1))));

        assertThat(seenWhenMarked.get()).as("COMPLETED 를 적는 순간 cart-empty 가 아직 커밋되지 않았다").isEqualTo(1);
    }

    private static long uniqueUser() {
        return Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 1_000_000_000L) + 1;
    }

    /** {@code key} 의 레코드 수 — {@code expected} 에 닿거나 5초가 지날 때까지 처음부터 읽는다. */
    // [JA] {@code key} のレコード数 — {@code expected} に届くか 5 秒経つまで先頭から読む。
    private static int await(String topic, String key, String isolation, int expected) {
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.ISOLATION_LEVEL_CONFIG, isolation,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class))) {
            TopicPartition partition = new TopicPartition(topic, 0);
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            int seen = 0;
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (seen < expected && System.nanoTime() < deadline) {
                for (ConsumerRecord<String, byte[]> record : consumer.poll(Duration.ofMillis(200))) {
                    if (key.equals(record.key())) {
                        seen++;
                    }
                }
            }
            return seen;
        }
    }
}
