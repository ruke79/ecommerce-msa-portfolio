package com.project.catalog_service.search;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.extern.slf4j.Slf4j;

/**
 * 전체 재색인 — 새 세대 + 별칭 한 번에 바꾸기(docs/112 §6-3).
 *
 * <ol>
 *   <li>새 세대 인덱스를 만들고 쓰기 별칭에 더한다 — 그때부터 릴레이가 옛 · 새 둘 다에 쓴다(재색인 중 바뀐 상품이 새 세대에서 빠지지 않게).</li>
 *   <li>살아 있는 상품을 상품 번호 순(keyset)으로 {@code batch} 개씩 읽어 새 세대에 bulk. 묶음마다 외부 버전 = 읽기 직전 DB 시각 — 릴레이가
 *       그 뒤에 쓴 문서는 지우지 않는다(409 는 성공으로 센다).</li>
 *   <li>끝: 개수 점검(새 세대 문서 수가 원본 수의 {@code min-ratio} 아래면 내놓지 않는다) → 새로 고침 켜기 → 별칭 바꾸기 한 번 → 옛 세대 하나만
 *       남기고 지우기. 그동안 검색은 옛 세대(또는 아직 없으면 PostgreSQL 폴백)로 정상.</li>
 * </ol>
 * 중간에 실패하면 그 세대를 지운다 — 읽기 별칭은 옛 세대 그대로.
 *
 * <p>한 번에 하나만 — 부르는 쪽({@code SearchController} 의 재색인)이 클러스터 잠금({@code ReindexLock})을 쥔다.
 *
 * <p>[JA] 全量再索引 — 新世代 + エイリアスを一度に切り替え。書きエイリアスに新世代を足してからキーセットで読み、外部バージョンで bulk。
 *      件数を確かめてから公開し、旧世代は一つだけ残す。途中で失敗したらその世代を消す。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "search.engine", havingValue = "es")
public class SearchIndexRebuilder {

    private final ProductSearchIndex index;
    private final SearchDocumentLoader loader;
    private final TransactionTemplate readTx;
    private final int batch;
    private final double minRatio;

    public SearchIndexRebuilder(ProductSearchIndex index, SearchDocumentLoader loader, PlatformTransactionManager transactionManager,
            @Value("${catalog.search.reindex.batch-size:500}") int batch,
            @Value("${catalog.search.reindex.min-ratio:0.99}") double minRatio) {
        this.index = index;
        this.loader = loader;
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.batch = batch;
        this.minRatio = minRatio;
    }

    public record Result(String generation, long written, long failed, long sourceCount, long seconds) {
    }

    public Result rebuild() throws Exception {
        long t0 = System.nanoTime();
        Long source = readTx.execute(status -> loader.liveCount());
        long sourceCount = source == null ? 0 : source;
        String generation = index.createGeneration(sourceCount);
        long written = 0;
        long failed = 0;
        try {
            long after = 0;
            long lastLog = System.nanoTime();
            while (true) {
                final long from = after;
                long[] version = new long[1];
                @SuppressWarnings("unchecked")
                Object[] read = readTx.execute(status -> {
                    List<Long> ids = loader.nextIds(from, batch);
                    if (ids.isEmpty()) {
                        return new Object[] { ids, Map.of() };
                    }
                    version[0] = loader.versionNow();
                    return new Object[] { ids, loader.load(ids) };
                });
                @SuppressWarnings("unchecked")
                List<Long> ids = (List<Long>) read[0];
                if (ids.isEmpty()) {
                    break;
                }
                @SuppressWarnings("unchecked")
                Map<Long, Map<String, Object>> docs = (Map<Long, Map<String, Object>>) read[1];
                Map<Long, String> bad = index.bulk(List.of(generation), docs, Set.of(), version[0]);
                if (!bad.isEmpty()) {
                    // 한 번 더 — 일시 오류(거절 · 시간 초과)는 대개 지나간다. 남는 것은 세어 두고 계속한다(대기열 · 다음 재색인이 채운다).
                    // [JA] もう一度 — 一時的なエラー(拒否 · タイムアウト)はたいてい過ぎる。残るものは数えておき続ける(キュー · 次の再索引が埋める)。
                    Map<Long, Map<String, Object>> retry = new java.util.LinkedHashMap<>();
                    bad.keySet().forEach(id -> retry.put(id, docs.get(id)));
                    retry.values().removeIf(java.util.Objects::isNull);
                    bad = index.bulk(List.of(generation), retry, Set.of(), version[0]);
                    if (!bad.isEmpty()) {
                        log.warn("재색인 묶음의 실패 {}개(예: productId={} {})", bad.size(), bad.keySet().iterator().next(),
                                bad.values().iterator().next());
                    }
                }
                written += docs.size() - bad.size();
                failed += bad.size();
                after = ids.get(ids.size() - 1);
                if (System.nanoTime() - lastLog > 30_000_000_000L) {
                    log.info("재색인 {} — {}/{} (실패 {})", generation, written, sourceCount, failed);
                    lastLog = System.nanoTime();
                }
            }
            index.client().indices().refresh(r -> r.index(generation));
            long indexed = index.count(generation);
            if (sourceCount > 0 && indexed < Math.floor(sourceCount * minRatio)) {
                throw new IllegalStateException("재색인 문서 수 " + indexed + " < 원본 " + sourceCount + " × " + minRatio
                        + " — 내놓지 않는다");
            }
            index.publish(generation);
        } catch (Exception e) {
            index.abandon(generation);
            throw e;
        }
        long seconds = (System.nanoTime() - t0) / 1_000_000_000L;
        log.info("재색인 끝 — 세대 {} · 문서 {} · 실패 {} · 원본 {} · {}초", generation, written, failed, sourceCount, seconds);
        return new Result(generation, written, failed, sourceCount, seconds);
    }
}
