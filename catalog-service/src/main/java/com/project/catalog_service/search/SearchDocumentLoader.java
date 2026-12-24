package com.project.catalog_service.search;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.project.catalog_service.model.Product;
import com.project.catalog_service.service.EventPricing;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

/**
 * 상품 번호들 → 검색 문서(docs/112 §6-1). 질의 넷 — 상품 · 카테고리 · SKU · 색상 한 번, 하위 카테고리 · 사이즈 · 상세는 컬렉션마다 한 번
 * (List 둘을 한 질의에 FETCH 하면 MultipleBagFetchException, docs/16 B-26). 삭제된 상품(@SQLRestriction)은 나오지 않는다 — 부르는 쪽이
 * 문서를 지운다.
 *
 * <p>부르는 쪽이 읽기 트랜잭션을 연다. 문서의 외부 버전은 그 트랜잭션을 열고 <b>읽기 전에</b> 잰 DB 시각이다({@link #versionNow}).
 *
 * <p>[JA] 商品番号 → 検索文書。照会四つ。削除済みは返らない(呼び出し側が文書を消す)。外部バージョンは読む前の DB 時刻。
 */
@Component
public class SearchDocumentLoader {

    @PersistenceContext(unitName = "dataPersistenceUnit")
    private EntityManager em;

    private final EventPricing eventPricing;

    public SearchDocumentLoader(EventPricing eventPricing) {
        this.eventPricing = eventPricing;
    }

    /**
     * 외부 버전 — 지금 DB 시각(에포크 마이크로초). <b>읽기 전에</b> 잰다: 이 시각 뒤에 커밋된 변경은 이 문서에 없을 수 있지만, 그 변경을 넣은
     * 대기열 줄은 더 늦게 읽혀 더 큰 버전으로 덮는다.
     * [JA] 外部バージョン — 今の DB 時刻(エポックマイクロ秒)。<b>読む前に</b>測る: この時刻の後にコミットされた変更はこの文書にないかもしれないが、
     * その変更を入れたキュー行はより遅く読まれ、より大きいバージョンで上書きする。
     */
    public long versionNow() {
        Object v = em.createNativeQuery("SELECT CAST(EXTRACT(EPOCH FROM clock_timestamp()) * 1000000 AS bigint)").getSingleResult();
        return ((Number) v).longValue();
    }

    /** id → 문서(있는 상품만, 요청 순서). */
    // [JA] id → 文書(存在する商品だけ、リクエスト順)。
    public Map<Long, Map<String, Object>> load(Collection<Long> ids) {
        Map<Long, Map<String, Object>> out = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        List<Product> products = em.createQuery("SELECT DISTINCT p FROM Product p "
                + "LEFT JOIN FETCH p.category "
                + "LEFT JOIN FETCH p.skus s "
                + "LEFT JOIN FETCH s.color "
                + "WHERE p.productId IN :ids", Product.class).setParameter("ids", ids).getResultList();
        if (products.isEmpty()) {
            return out;
        }
        em.createQuery("SELECT DISTINCT p FROM Product p LEFT JOIN FETCH p.subcategories ps LEFT JOIN FETCH ps.subcategory "
                + "WHERE p.productId IN :ids").setParameter("ids", ids).getResultList();
        em.createQuery("SELECT DISTINCT s FROM ProductSku s LEFT JOIN FETCH s.sizes "
                + "WHERE s.product.productId IN :ids").setParameter("ids", ids).getResultList();
        em.createQuery("SELECT DISTINCT p FROM Product p LEFT JOIN FETCH p.details "
                + "WHERE p.productId IN :ids").setParameter("ids", ids).getResultList();
        EventPricing.Rules rules = eventPricing.rules();
        for (Product p : products) {
            out.put(p.getProductId(), SearchDocuments.toDocument(p, rules));
        }
        em.clear();
        return out;
    }

    /** 재색인의 다음 묶음 — {@code after} 보다 큰 살아 있는 상품 번호 {@code limit} 개(오름차순, 상품 번호 인덱스). */
    // [JA] 再索引の次のまとまり — {@code after} より大きい生きた商品番号 {@code limit} 個(昇順、商品番号インデックス)。
    @SuppressWarnings("unchecked")
    public List<Long> nextIds(long after, int limit) {
        List<Object> rows = em.createNativeQuery("SELECT product_id FROM product.product WHERE product_id > :after"
                + " AND status <> 'DELETED' AND synthetic = false ORDER BY product_id LIMIT :n")
                .setParameter("after", after).setParameter("n", limit).getResultList();
        return rows.stream().map(r -> ((Number) r).longValue()).toList();
    }

    public long liveCount() {
        return ((Number) em.createNativeQuery("SELECT count(*) FROM product.product WHERE status <> 'DELETED' AND synthetic = false")
                .getSingleResult()).longValue();
    }
}
