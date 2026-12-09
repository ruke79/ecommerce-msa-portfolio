package com.project.catalog_service.search;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;

/**
 * 색인 대기열을 ES 에 반영한다(docs/112 §6-1 — 로드맵 브랜치의 릴레이를 옮기고 쓰기 대상 · 버전을 바꿨다).
 *
 * <p>한 회차:
 * <ol>
 *   <li><b>선점</b>(짧은 트랜잭션) — 때가 된 줄 중 리스가 없거나 끝난 것 N 개에 리스({@code claimed_until}). {@code FOR UPDATE SKIP LOCKED}
 *       라 여러 파드가 같은 줄을 맡지 않는다. 리스는 시각이다 — ES 를 부르는 동안 행 잠금을 쥐면 상품을 고치는 쪽이 기다린다.</li>
 *   <li><b>읽기</b>(읽기 트랜잭션) — DB 시각(외부 버전)을 잰 뒤 문서를 만든다. 없는 상품(삭제)은 문서를 지울 대상.</li>
 *   <li><b>ES 쓰기</b>(트랜잭션 밖) — 쓰기 별칭 뒤의 인덱스마다 bulk(재색인 중이면 옛 · 새 둘). 늦게 읽은 쪽이 이긴다(외부 버전).</li>
 *   <li><b>정리</b>(짧은 트랜잭션) — 성공한 줄은 지운다. 그사이 다시 들어왔으면({@code enqueued_at} 이 바뀜) 남기고 리스만 푼다. 실패한 줄은
 *       물러서기(5초 × 2^시도, 최대 1시간) · 마지막 실패 종류.</li>
 * </ol>
 *
 * <p>쓰기 별칭이 아직 없으면(전체 재색인을 한 번도 돌리지 않은 배포) 아무것도 맡지 않는다 — 줄은 남고, 첫 재색인이 어차피 전부를 쓴다.
 *
 * <p>지표: 실패한 문서 수 {@value #FAILED_METRIC}(경보 CatalogSearchIndexFailing), 가장 오래 기다린 줄의 나이 {@value #OLDEST_METRIC}
 * (경보 CatalogSearchIndexStalled), 대기열 길이 {@value #PENDING_METRIC}, 색인 지연 {@value #LAG_METRIC}(대기열에 들어간 뒤 ES 에 쓰기까지).
 *
 * <p>[JA] 索引キューを ES に反映する — 短いトランザクションで先取り(リースは時刻)→ DB 時刻を測ってから読み → 書きエイリアスの
 *      インデックスごとに bulk(外部バージョン)→ 成功は消す(その間に入れ直されていれば残す)、失敗はバックオフ。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "search.engine", havingValue = "es")
public class SearchIndexRelay {

    public static final String FAILED_METRIC = "catalog.search.index.failed";
    public static final String OLDEST_METRIC = "catalog.search.index.queue.oldest.seconds";
    public static final String PENDING_METRIC = "catalog.search.index.queue.rows";
    public static final String LAG_METRIC = "catalog.search.index.lag";

    static final Duration LEASE = Duration.ofSeconds(120);
    static final Duration BASE_BACKOFF = Duration.ofSeconds(5);
    static final Duration MAX_BACKOFF = Duration.ofHours(1);

    @PersistenceContext(unitName = "dataPersistenceUnit")
    private EntityManager em;

    private final ProductSearchIndex index;
    private final SearchDocumentLoader loader;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final int batchSize;
    private final AtomicLong oldestSeconds = new AtomicLong();
    private final AtomicLong pendingRows = new AtomicLong();

    public SearchIndexRelay(ProductSearchIndex index, SearchDocumentLoader loader, PlatformTransactionManager transactionManager,
            @Value("${catalog.search.index.batch-size:500}") int batchSize) {
        this.index = index;
        this.loader = loader;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.batchSize = batchSize;
    }

    /** 기동 때 0 으로 — 첫 실패에 생기면 increase() 가 0 으로 본다(B-101). */
    // [JA] 起動時に 0 で — 最初の失敗で生まれると increase() が 0 とみなす(B-101)。
    @jakarta.annotation.PostConstruct
    void registerAlertCounters() {
        Metrics.counter(FAILED_METRIC);
        Gauge.builder(OLDEST_METRIC, oldestSeconds, AtomicLong::get)
                .description("검색 색인 대기열에서 가장 오래 기다린 줄의 나이(초)").register(Metrics.globalRegistry);
        Gauge.builder(PENDING_METRIC, pendingRows, AtomicLong::get)
                .description("검색 색인 대기열의 줄 수").register(Metrics.globalRegistry);
    }

    /** 한 줄 — 맡을 때 읽은 enqueued_at(정리할 때 "그사이 또 바뀌었는가" 판정)과 시도 횟수. */
    // [JA] 一行 — 受け持つときに読んだ enqueued_at(整理時に「その間にまた変わったか」の判定)と試行回数。
    record Claimed(long productId, Timestamp enqueuedAt, int attempts) {
    }

    @Scheduled(fixedDelayString = "${catalog.search.index.relay-delay-ms:2000}",
            initialDelayString = "${catalog.search.index.relay-initial-delay-ms:15000}")
    public void drain() {
        try {
            refreshQueueGauges();
            List<String> targets = index.writeTargets();
            if (targets.isEmpty()) {
                return;
            }
            int handled;
            do {
                handled = runOnce(targets);
            } while (handled == batchSize);
        } catch (Exception e) {
            log.warn("검색 색인 릴레이 회차 실패 — 다음 회차에 다시 ({})", e.getClass().getSimpleName());
        }
    }

    /** 한 묶음 — 맡은 줄 수. 시험이 직접 부른다. */
    // [JA] 一まとまり — 受け持った行数。試験が直接呼ぶ。
    int runOnce(List<String> targets) {
        List<Claimed> claimed = claim();
        if (claimed.isEmpty()) {
            return 0;
        }
        Map<Long, Claimed> byId = new HashMap<>();
        claimed.forEach(c -> byId.put(c.productId(), c));

        long[] version = new long[1];
        Map<Long, Map<String, Object>> docs = readTx.execute(status -> {
            version[0] = loader.versionNow();
            return loader.load(byId.keySet());
        });
        Set<Long> deleted = new HashSet<>(byId.keySet());
        deleted.removeAll(docs.keySet());

        Map<Long, String> failed;
        try {
            failed = index.bulk(targets, docs, deleted, version[0]);
        } catch (Exception e) {
            failed = new HashMap<>();
            for (Long id : byId.keySet()) {
                failed.put(id, e.getClass().getSimpleName());
            }
        }
        if (!failed.isEmpty()) {
            Metrics.counter(FAILED_METRIC).increment(failed.size());
            Map.Entry<Long, String> first = failed.entrySet().iterator().next();
            log.warn("검색 색인 실패 {}개 — 물러섰다가 다시 쓴다(예: productId={} {})", failed.size(), first.getKey(), first.getValue());
        }
        long now = System.currentTimeMillis();
        Timer lag = Timer.builder(LAG_METRIC).description("검색 색인 대기열에 들어간 뒤 ES 에 쓰기까지")
                .publishPercentileHistogram().register(Metrics.globalRegistry);
        for (Claimed c : claimed) {
            if (!failed.containsKey(c.productId())) {
                lag.record(Duration.ofMillis(Math.max(0, now - c.enqueuedAt().getTime())));
            }
        }
        settle(claimed, failed);
        return claimed.size();
    }

    private List<Claimed> claim() {
        List<?> rows = tx.execute(status -> em.createNativeQuery(
                "UPDATE product.search_index_queue SET claimed_until = clock_timestamp() + CAST(:lease AS interval)"
                        + " WHERE product_id IN (SELECT product_id FROM product.search_index_queue"
                        + "   WHERE next_attempt_at <= clock_timestamp()"
                        + "     AND (claimed_until IS NULL OR claimed_until < clock_timestamp())"
                        + "   ORDER BY enqueued_at LIMIT :n FOR UPDATE SKIP LOCKED)"
                        + " RETURNING product_id, enqueued_at, attempts")
                .setParameter("lease", LEASE.toSeconds() + " seconds")
                .setParameter("n", batchSize)
                .getResultList());
        List<Claimed> out = new ArrayList<>();
        if (rows != null) {
            for (Object row : rows) {
                Object[] r = (Object[]) row;
                out.add(new Claimed(((Number) r[0]).longValue(), toTimestamp(r[1]), ((Number) r[2]).intValue()));
            }
        }
        return out;
    }

    private void settle(List<Claimed> claimed, Map<Long, String> failed) {
        tx.executeWithoutResult(status -> {
            for (Claimed c : claimed) {
                String reason = failed.get(c.productId());
                if (reason == null) {
                    int removed = em.createNativeQuery("DELETE FROM product.search_index_queue"
                            + " WHERE product_id = :id AND enqueued_at = :at")
                            .setParameter("id", c.productId()).setParameter("at", c.enqueuedAt()).executeUpdate();
                    if (removed == 0) {
                        release(c.productId()); // 맡은 뒤에 다시 들어왔다 — 남기고 리스만 푼다(다음 회차가 새 내용으로)
                        // [JA] 受け持った後にまた入った — 残してリースだけ解く(次の回が新しい内容で)
                    }
                } else {
                    long backoff = backoffSeconds(c.attempts() + 1);
                    int updated = em.createNativeQuery("UPDATE product.search_index_queue SET attempts = attempts + 1,"
                            + " next_attempt_at = clock_timestamp() + CAST(:backoff AS interval), claimed_until = NULL,"
                            + " last_error = :err WHERE product_id = :id AND enqueued_at = :at")
                            .setParameter("backoff", backoff + " seconds").setParameter("err", reason)
                            .setParameter("id", c.productId()).setParameter("at", c.enqueuedAt()).executeUpdate();
                    if (updated == 0) {
                        release(c.productId());
                    }
                }
            }
        });
    }

    private void release(long productId) {
        em.createNativeQuery("UPDATE product.search_index_queue SET claimed_until = NULL WHERE product_id = :id")
                .setParameter("id", productId).executeUpdate();
    }

    static long backoffSeconds(int attempts) {
        long seconds = BASE_BACKOFF.toSeconds() << Math.min(Math.max(attempts - 1, 0), 20);
        return Math.min(seconds, MAX_BACKOFF.toSeconds());
    }

    private void refreshQueueGauges() {
        Object[] row = (Object[]) readTx.execute(status -> em.createNativeQuery(
                "SELECT COALESCE(EXTRACT(EPOCH FROM clock_timestamp() - MIN(enqueued_at)), 0), count(*) FROM product.search_index_queue")
                .getSingleResult());
        oldestSeconds.set(row == null || row[0] == null ? 0 : ((Number) row[0]).longValue());
        pendingRows.set(row == null || row[1] == null ? 0 : ((Number) row[1]).longValue());
    }

    private static Timestamp toTimestamp(Object value) {
        if (value instanceof Timestamp t) {
            return t;
        }
        if (value instanceof java.time.LocalDateTime l) {
            return Timestamp.valueOf(l);
        }
        if (value instanceof java.time.Instant i) {
            return Timestamp.from(i);
        }
        if (value instanceof java.time.OffsetDateTime o) {
            return Timestamp.from(o.toInstant());
        }
        throw new IllegalStateException("enqueued_at 형식: " + value.getClass());
    }
}
