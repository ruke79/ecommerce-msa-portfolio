package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.project.catalog_service.dto.EventDtos.EventRequest;
import com.project.catalog_service.model.Event;
import com.project.catalog_service.model.EventStatus;
import com.project.catalog_service.repository.jpa.data.EventRepository;
import com.project.common.domain.exception.StateConflictException;

import java.time.LocalDateTime;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 🔴 관리자가 기획전을 고치는 사이에 다른 쪽이 상태를 바꾸면, 나중 저장이 그것을 되돌리지 않는다.
 *
 * <p>🐛 예전: 수정은 엔티티를 읽어 세터로 바꾸고 저장한다 — Hibernate 는 <b>모든 열</b>을 쓰므로 읽어 둔 옛 상태도
 * 함께 나간다. 그 사이 스케줄러가 시작시킨 기획전이 SCHEDULED 로 돌아가 할인이 꺼지고 다음 실행에 또 시작됐고,
 * 즉시 종료한 기획전은 ACTIVE 로 되살아났다.
 *
 * <p>[JA] 管理者の更新中に別の側が状態を変えたとき、後の保存がそれを元に戻さないこと(Hibernate は全列を書くため、
 * 読んだ時点の古い状態も一緒に書かれていた)。
 */
@Tag("containers")
@Testcontainers
@SpringBootTest
@DisplayName("기획전 동시 수정 — 상태가 되돌아가지 않는다 (실제 PostgreSQL)")
class EventConcurrentUpdateTest {

    @Container
    static PostgreSQLContainer<?> postgres =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16-alpine"))
                    .withDatabaseName("productdb")
                    .withUsername("product")
                    .withPassword("testpw");

    @Container
    static GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379)
                    .withCommand("redis-server", "--requirepass", "testpw");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource-data.url", postgres::getJdbcUrl);
        registry.add("spring.datasource-data.username", postgres::getUsername);
        registry.add("spring.datasource-data.password", postgres::getPassword);
        registry.add("spring.datasource-meta.url", postgres::getJdbcUrl);
        registry.add("spring.datasource-meta.username", postgres::getUsername);
        registry.add("spring.datasource-meta.password", postgres::getPassword);

        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "testpw");
        registry.add("spring.data.redis.ssl.enabled", () -> false);

        registry.add("eureka.client.register-with-eureka", () -> false);
        registry.add("eureka.client.fetch-registry", () -> false);
        registry.add("management.tracing.enabled", () -> false);
        registry.add("server.ssl.enabled", () -> false);
        registry.add("spring.elasticsearch.uris", () -> "http://localhost:9200");
        registry.add("LOCAL_CACERT_PATH", () -> "");
        registry.add("LOCAL_CRT_PATH", () -> "");
        registry.add("LOCAL_KEY_PATH", () -> "");
        registry.add("LOCAL_KEY_STORE_PATH", () -> "");
        registry.add("LOCAL_TRUST_STORE_PATH", () -> "");
        registry.add("LOCAL_KEY_STORE_PASSWORD", () -> "");
        registry.add("LOCAL_KEY_PASSWORD", () -> "");
        registry.add("LOCAL_ELASTICSEARCH_USERNAME", () -> "");
        registry.add("LOCAL_ELASTICSEARCH_PASSWORD", () -> "");
        registry.add("AMAZON_ACCESS_KEY", () -> "dummy");
        registry.add("AMAZON_SECRET_KEY", () -> "dummy");
        registry.add("AMAZON_BUCKET_NAME", () -> "dummy");
        registry.add("AMAZON_REGION", () -> "ap-northeast-2");
    }

    /** 실제 스케줄러(@Scheduled)가 끼어들지 않도록 시작 시각을 내일로 두고, 시험이 '모레'를 넘겨 전환시킨다. */
    // [JA] 実際のスケジューラーが割り込まないよう開始を明日に置き、テストが「明後日」を渡して遷移させる。
    private static final LocalDateTime STARTS = LocalDateTime.now().plusDays(1);
    private static final LocalDateTime AFTER_START = STARTS.plusDays(1);

    @Autowired
    private EventService service;

    @Autowired
    private EventRepository repository;

    @Autowired
    private PlatformTransactionManager txManager;

    private static EventRequest request(String title) {
        return request(title, null);
    }

    private static EventRequest request(String title, Long version) {
        return new EventRequest(title, "ev-" + title, null, null, null, STARTS, null, null,
                null, null, null, null, null, null, version);
    }

    private Long scheduled() {
        String key = UUID.randomUUID().toString().substring(0, 8);
        return repository.save(Event.builder().title(key).slug("ev-" + key)
                .status(EventStatus.SCHEDULED).startsAt(STARTS).build()).getEventId();
    }

    private Event now(Long id) {
        return repository.findById(id).orElseThrow();
    }

    private TransactionTemplate newTransaction() {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx;
    }

    /** 관리자 수정이 행을 읽은 뒤 · 저장하기 전에 {@code between} 이 커밋된다. */
    // [JA] 管理者の更新が行を読んだ後 · 保存する前に {@code between} がコミットされる。
    private void updateWhile(Long id, String title, Runnable between) {
        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            repository.findById(id).orElseThrow();
            newTransaction().executeWithoutResult(inner -> between.run());
            service.update(id, request(title));
        });
    }

    @Test
    @DisplayName("🔴 수정하는 사이 스케줄러가 시작시켰다 — 시작된 채로 남고 다시 시작되지 않는다")
    void schedulerStartIsNotReverted() {
        Long id = scheduled();

        assertThatThrownBy(() -> updateWhile(id, "start-" + id,
                () -> assertThat(service.advanceDueEvents(AFTER_START).started()).extracting(Event::getEventId).contains(id)))
                .isInstanceOf(StateConflictException.class);

        assertThat(now(id).getStatus()).isEqualTo(EventStatus.ACTIVE);
        assertThat(service.advanceDueEvents(AFTER_START).started()).extracting(Event::getEventId).doesNotContain(id);
    }

    @Test
    @DisplayName("🔴 수정하는 사이 즉시 종료됐다 — 되살아나지 않는다")
    void endNowIsNotReverted() {
        Long id = scheduled();
        service.advanceDueEvents(AFTER_START);

        assertThatThrownBy(() -> updateWhile(id, "end-" + id, () -> service.endNow(id)))
                .isInstanceOf(StateConflictException.class);

        assertThat(now(id).getStatus()).isEqualTo(EventStatus.ENDED);
    }

    @Test
    @DisplayName("관리자 둘이 겹치면 먼저 저장한 쪽이 남는다 — 조용히 덮지 않는다")
    void firstAdminWins() {
        Long id = scheduled();

        assertThatThrownBy(() -> updateWhile(id, "second-" + id, () -> service.update(id, request("first-" + id))))
                .isInstanceOf(StateConflictException.class);

        assertThat(now(id).getTitle()).isEqualTo("first-" + id);
    }

    @Test
    @DisplayName("🔴 화면을 열어 둔 사이 시작됐다 — 트랜잭션이 겹치지 않아도 화면의 버전으로 거절한다")
    void staleScreenIsRejected() {
        Long id = scheduled();
        Long onScreen = service.one(id).version();
        service.advanceDueEvents(AFTER_START);

        assertThatThrownBy(() -> service.update(id, request("stale-" + id, onScreen)))
                .isInstanceOf(StateConflictException.class);
    }

    @Test
    @DisplayName("저장이 돌려준 버전으로 이어서 고칠 수 있다")
    void returnedVersionIsCurrent() {
        Long id = scheduled();
        Long first = service.update(id, request("one-" + id, service.one(id).version())).version();

        assertThat(service.update(id, request("two-" + id, first)).version()).isGreaterThan(first);
    }

    @Test
    @DisplayName("지우는 사이 시작됐다 — 진행 중인 기획전이 사라지지 않는다")
    void startedEventIsNotDeleted() {
        Long id = scheduled();

        assertThatThrownBy(() -> new TransactionTemplate(txManager).executeWithoutResult(s -> {
            repository.findById(id).orElseThrow();
            newTransaction().executeWithoutResult(inner -> service.advanceDueEvents(AFTER_START));
            service.delete(id);
        })).isInstanceOf(StateConflictException.class);

        assertThat(now(id).getStatus()).isEqualTo(EventStatus.ACTIVE);
    }
}
