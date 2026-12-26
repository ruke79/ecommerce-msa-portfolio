package com.project.catalog_service.search;

import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpRequestInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.elasticsearch.autoconfigure.Rest5ClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder;

/**
 * Elasticsearch <b>서버 8.x</b> 에 <b>9.x 클라이언트</b>로 붙는 다리 — Boot 4 는 9.x 클라이언트(Rest5Client)만 지원하는데 운영 · 시험의
 * 서버는 8.15 다.
 *
 * <p>9.x 클라이언트는 요청마다 {@code Accept · Content-Type: application/vnd.elasticsearch+json; compatible-with=9} 를 보내고,
 * 8.x 서버는 이것을 400({@code media_type_header_exception})으로 거절한다 — <b>모든 검색 · 재색인이 실패한다</b>
 * (EsCatalogSearchIntegrationTest 가 잡았다). 그래서 나가는 요청의 그 숫자를 서버의 주 버전으로 바꾼다.
 *
 * <p>{@code catalog.search.es-server-major} — 서버의 주 버전(<b>기본 9</b> — 2026-12-27 저장소의 서버 판을 9.5.8 로 올렸다, 그러면 바꾸지 않는다).
 * 아직 8.x 서버가 남은 환경만 {@code CATALOG_SEARCH_ES_SERVER_MAJOR=8} 을 준다(8.15 의 데이터는 9 로 바로 못 올린다 — 8.19 를 거치거나 새로 재색인, docs/104 §2-2).
 * 공식으로 보장되는 조합은 아니다(클라이언트는 같은 주 버전 · 다음 주 버전의 서버만 보장) — 서버를 9 로 올릴 때까지의 다리이고,
 * 쓰는 API(검색 · 별칭 · 색인 만들기 · 벌크)는 통합 시험이 8.15 서버로 지킨다.
 *
 * <p>[JA] Elasticsearch サーバー 8.x に 9.x クライアントでつなぐ橋。9.x クライアントは compatible-with=9 を送り、8.x サーバーは 400 で拒否する
 * （検索 · 再インデックスがすべて失敗する）。出ていくリクエストのその数字をサーバーのメジャーバージョンに書き換える。公式に保証された組み合わせでは
 * なく、サーバーを 9 に上げるまでの橋。既定は 9(2026-12-27 にサーバーの版を 9.5.8 へ — 書き換えない)。8.x のサーバーが残る環境だけ 8 を渡す。
 */
@Configuration
public class EsServerCompatibility {

    private static final String CLIENT_MARK = "compatible-with=9";

    @Bean
    Rest5ClientBuilderCustomizer esServerCompatibilityCustomizer(
            @Value("${catalog.search.es-server-major:9}") String serverMajor) {
        HttpRequestInterceptor rewrite = interceptor(serverMajor);
        return new Rest5ClientBuilderCustomizer() {
            @Override
            public void customize(Rest5ClientBuilder builder) {
                // 저수준 클라이언트 설정은 그대로 ／ [JA] 低レベルクライアントの設定はそのまま
            }

            @Override
            public void customize(HttpAsyncClientBuilder builder) {
                if (rewrite != null) {
                    builder.addRequestInterceptorLast(rewrite);
                }
            }
        };
    }

    /** 서버 주 버전이 9 이거나 비어 있으면 null(바꾸지 않는다). [JA] サーバーが 9 または空なら null（書き換えない）。 */
    static HttpRequestInterceptor interceptor(String serverMajor) {
        if (serverMajor == null || serverMajor.isBlank() || "9".equals(serverMajor.trim())) {
            return null;
        }
        String serverMark = "compatible-with=" + serverMajor.trim();
        return (request, entity, context) -> {
            for (String name : new String[] { "Accept", "Content-Type" }) {
                Header h = request.getFirstHeader(name);
                if (h != null && h.getValue() != null && h.getValue().contains(CLIENT_MARK)) {
                    request.setHeader(name, h.getValue().replace(CLIENT_MARK, serverMark));
                }
            }
        };
    }
}
