package com.project.catalog_service.search;

import java.util.Collection;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.project.catalog_service.service.EventPricing;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;

/**
 * 검색 색인 대기열에 "이 상품을 다시 색인" 을 남긴다(docs/112 §6-1, 표 product.search_index_queue — catalog V33).
 *
 * <p><b>상품을 바꾼 그 트랜잭션 안에서</b> 쓴다 — 저장이 롤백되면 줄도 없고, 커밋되면 반드시 있다(아웃박스와 같은 보장). ES 에 쓰는
 * 것은 릴레이({@link SearchIndexRelay})다. 열린 쓰기 트랜잭션이 없는 곳(기획전 갱신)에서는 짧은 트랜잭션을 연다.
 *
 * <p>같은 상품은 한 줄 — 다시 넣으면 {@code enqueued_at} 만 새로 쓰고 실패 횟수를 지운다. 릴레이가 맡고 있는 줄의 리스
 * ({@code claimed_until})는 건드리지 않는다: 맡은 릴레이는 끝난 뒤 {@code enqueued_at} 이 바뀐 것을 보고 줄을 남긴다 → 다음 회차가
 * 새 내용으로 다시 쓴다.
 *
 * <p>ES 가 있는 배포({@code search.engine=es})에만 있다 — 없는 배포에서 쓰면 아무도 비우지 않아 줄이 쌓인다.
 *
 * <p>[JA] 検索索引キューに「この商品を再索引」を残す — 商品を変えたトランザクションの中で(ロールバックなら行もない)。同じ商品は一行。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "search.engine", havingValue = "es")
public class SearchIndexQueue {

    static final String UPSERT_ON_CONFLICT = " ON CONFLICT (product_id) DO UPDATE SET enqueued_at = clock_timestamp(),"
            + " attempts = 0, next_attempt_at = clock_timestamp(), last_error = NULL";

    @PersistenceContext(unitName = "dataPersistenceUnit")
    private EntityManager em;

    private final TransactionTemplate tx;

    public SearchIndexQueue(PlatformTransactionManager transactionManager) {
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 이 상품을 다시 색인(삭제된 상품이면 릴레이가 문서를 지운다). */
    // [JA] この商品を再索引(削除された商品ならリレーが文書を消す)。
    public void enqueue(Long productId) {
        if (productId == null) {
            return;
        }
        execute("INSERT INTO product.search_index_queue (product_id, enqueued_at, next_attempt_at)"
                + " VALUES (:id, clock_timestamp(), clock_timestamp())" + UPSERT_ON_CONFLICT, "id", productId);
    }

    /** 여럿 — 기획전 할인이 바뀐 상품 · 대사가 찾은 어긋난 상품. 한 문장(unnest). */
    // [JA] 複数 — 企画展割引が変わった商品 · 照合が見つけたずれた商品。一文(unnest)。
    public int enqueueAll(Collection<Long> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return 0;
        }
        return execute("INSERT INTO product.search_index_queue (product_id, enqueued_at, next_attempt_at)"
                + " SELECT id, clock_timestamp(), clock_timestamp() FROM unnest(CAST(:ids AS bigint[])) AS t(id)"
                + UPSERT_ON_CONFLICT, "ids", productIds.toArray(new Long[0]));
    }

    /**
     * 이 카테고리들에 속한 상품 전부를 다시 색인 — <b>앱으로 끌어오지 않고</b> SQL 한 문장으로 넣는다.
     *
     * <p>카테고리 기획전 하나가 걸리거나 풀리면 그 카테고리 상품의 화면 가격이 모두 바뀐다. 운영에는 상품이 200만 건 넘게 있고
     * 한 카테고리에 5만 건이 넘는 것도 있다 — 상품 id 를 앱 힙에 모아 {@code enqueueAll} 로 보내면 그 목록과 JDBC 파라미터
     * 배열이 catalog 파드의 힙(512MB)에 그대로 올라온다. 그래서 카테고리 id 만 받아 상품 테이블에서 바로 넣는다
     * ({@code EventPricing.DiscountsChanged} 주석).
     *
     * <p>[JA] このカテゴリの商品を全部再索引 — アプリに取り込まず SQL 一文で入れる。商品 id をヒープに集めると 512MB に乗る。
     *
     * @return 대기열에 넣은(또는 다시 깨운) 행 수
     */
    public int enqueueByCategories(Collection<Long> categoryIds) {
        if (categoryIds == null || categoryIds.isEmpty()) {
            return 0;
        }
        return execute("INSERT INTO product.search_index_queue (product_id, enqueued_at, next_attempt_at)"
                + " SELECT p.product_id, clock_timestamp(), clock_timestamp() FROM product.product p"
                + " WHERE p.category_id = ANY(CAST(:ids AS bigint[]))"
                + UPSERT_ON_CONFLICT, "ids", categoryIds.toArray(new Long[0]));
    }

    /**
     * 기획전 할인이 바뀐 상품 — 화면 가격(variants.shownPrice)이 바뀌었으니 다시 색인한다.
     *
     * <p>상품 지정은 id 그대로, 카테고리 지정은 그 카테고리의 상품을 SQL 로 넣는다(위). 둘을 나눠 받는 이유는
     * {@code EventPricing.DiscountsChanged} 주석에 있다 — 카테고리를 앱에서 펼치면 힙에 올라온다.
     *
     * <p>[JA] 企画展の割引が変わった商品 — 画面の価格が変わったので再索引する。カテゴリは SQL 側で展開する。
     */
    @EventListener
    public void onDiscountsChanged(EventPricing.DiscountsChanged event) {
        int byProduct = enqueueAll(event.productIds());
        int byCategory = enqueueByCategories(event.categoryIds());
        log.info("기획전 할인 변경 — 상품 지정 {}건 · 카테고리 {}개에서 {}건을 검색 색인 대기열에 넣었다",
                byProduct, event.categoryIds().size(), byCategory);
    }

    private int execute(String sql, String name, Object value) {
        java.util.function.Supplier<Integer> work = () -> em.createNativeQuery(sql).setParameter(name, value).executeUpdate();
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            return work.get();
        }
        Integer n = tx.execute(status -> work.get());
        return n == null ? 0 : n;
    }
}
