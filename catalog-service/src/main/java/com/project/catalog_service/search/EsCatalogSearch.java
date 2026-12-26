package com.project.catalog_service.search;

import java.util.ArrayList;
import java.util.List;

import java.util.concurrent.TimeUnit;
import org.apache.hc.client5.http.config.RequestConfig;
import co.elastic.clients.transport.rest5_client.low_level.RequestOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.project.common.dto.catalog.request.SearchParamsRequest;
import com.project.common.feign.UpstreamCircuitBreakers;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.transport.rest5_client.Rest5ClientOptions;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * 상품 검색 한 쪽을 ES 에서(docs/112 §5) — 결과는 상품 번호(순서대로)와 '더 있는가'. 카드는 부르는 쪽이 그 번호로 PostgreSQL 에서 읽는다
 * (기본 키 한 쪽 — 쪽 크기 + 1 개. 후보 1,000개 IN 하이드레이션 · 메뉴 계산은 하지 않는다).
 *
 * <p><b>시간 상한</b>: 연결 {@code connect-timeout-ms}(300) · 응답 {@code read-timeout-ms}(1,000) · ES 안 {@code timeout}(800ms). 넘거나
 * 실패하면 예외 — 부르는 쪽이 그 요청을 PostgreSQL 로 한다. <b>서킷 브레이커</b>(이름 {@value #BREAKER}, 지표 {@code upstream_circuit_state})가
 * 실패 50%(최근 20번 중, 10번 이상) 면 30초 동안 ES 를 부르지 않는다 — ES 가 죽었을 때 요청마다 1초를 기다리지 않게.
 *
 * <p>결과 창(from + size)이 {@value #MAX_WINDOW} 를 넘는 깊은 쪽은 ES 를 부르지 않는다({@link TooDeep} — 실패로 세지 않음) — 쪽 커서
 * (search_after, P3) 전까지 PostgreSQL 이 맡는다.
 *
 * <p>[JA] 商品検索の一ページを ES で — 結果は商品番号(順序どおり)と「まだあるか」。カードは呼び出し側が主キーで PostgreSQL から読む。
 *      時間上限(接続 300ms · 応答 1 秒 · ES 内 800ms)、サーキットブレーカー。10,000 を超える深いページは ES を呼ばない。
 */
@Component
@ConditionalOnProperty(name = "search.engine", havingValue = "es")
public class EsCatalogSearch {

    public static final String BREAKER = "catalog-es-search";
    public static final int MAX_WINDOW = 10_000;

    private final ElasticsearchClient client;
    private final MeterRegistry meters;
    private final CircuitBreaker breaker;
    private final String esTimeout;

    public EsCatalogSearch(ElasticsearchClient client, MeterRegistry meters,
            @Value("${catalog.search.es.connect-timeout-ms:300}") int connectMs,
            @Value("${catalog.search.es.read-timeout-ms:1000}") int readMs,
            @Value("${catalog.search.es.query-timeout:800ms}") String esTimeout) {
        RequestOptions options = RequestOptions.DEFAULT.toBuilder()
                // Boot 4 · ES 클라이언트 9 — 전송이 HttpClient 5(rest5_client)로. 소켓 읽기 시간은 응답 시간(responseTimeout)이 됐다.
                // [JA] Boot 4 · ES クライアント 9 — 転送が HttpClient 5 に。ソケットの読み取り時間は応答時間(responseTimeout)になった
                .setRequestConfig(RequestConfig.custom()
                        .setConnectTimeout(connectMs, TimeUnit.MILLISECONDS)
                        .setConnectionRequestTimeout(connectMs, TimeUnit.MILLISECONDS)
                        .setResponseTimeout(readMs, TimeUnit.MILLISECONDS)
                        .build())
                .build();
        this.client = client.withTransportOptions(new Rest5ClientOptions(options, false));
        this.meters = meters;
        this.esTimeout = esTimeout;
        CircuitBreakerConfig config = CircuitBreakerConfig.from(UpstreamCircuitBreakers.defaultConfig())
                .recordException(t -> !(t instanceof TooDeep))
                .build();
        this.breaker = UpstreamCircuitBreakers.breaker(BREAKER, config, meters);
    }

    /** ES 가 맡지 않는 깊은 쪽 — 실패가 아니다. */
    // [JA] ES が受け持たない深い側 — 失敗ではない。
    public static final class TooDeep extends RuntimeException {
        TooDeep() {
            super("ES result window exceeded", null, false, false);
        }
    }

    public record PageIds(List<Long> ids, boolean more) {
    }

    /** {@code offset} 부터 {@code size} 개(+ 1 로 '더 있는가'). 실패 · 서킷 열림이면 예외. */
    // [JA] {@code offset} から {@code size} 個(+ 1 で「まだあるか」)。失敗 · サーキットが開いていれば例外。
    public PageIds page(SearchParamsRequest params, int offset, int size) {
        if (offset + size + 1 > MAX_WINDOW) {
            throw new TooDeep();
        }
        Timer.Sample sample = Timer.start(meters);
        String outcome = "error";
        try {
            PageIds ids = breaker.executeCheckedSupplier(() -> query(params, offset, size));
            outcome = "success";
            return ids;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("ES 검색 실패: " + e.getClass().getSimpleName(), e);
        } finally {
            sample.stop(Timer.builder("catalog.search.es")
                    .description("ES 상품 검색 한 쪽 — 격벽 · 트랜잭션 밖")
                    .tag("outcome", outcome)
                    .register(meters));
        }
    }

    private PageIds query(SearchParamsRequest params, int offset, int size) throws java.io.IOException {
        SearchResponse<Void> response = client.search(s -> s
                .index(ProductSearchIndex.READ_ALIAS)
                .query(EsProductQuery.build(params))
                .sort(EsProductQuery.sort(params))
                .from(offset)
                .size(size + 1)
                .source(src -> src.fetch(false))
                .trackTotalHits(t -> t.enabled(false))
                .timeout(esTimeout), Void.class);
        if (Boolean.TRUE.equals(response.timedOut())) {
            throw new IllegalStateException("ES 검색 시간 초과(" + esTimeout + ")");
        }
        List<Long> ids = new ArrayList<>();
        for (Hit<Void> hit : response.hits().hits()) {
            ids.add(Long.valueOf(hit.id()));
        }
        boolean more = ids.size() > size;
        return new PageIds(more ? ids.subList(0, size) : ids, more);
    }
}
