package com.project.catalog_service.searchlog;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import com.project.common.outbox.OutboxTraceContext;
import org.springframework.messaging.handler.annotation.Headers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * {@code search-performed} 를 묶음으로 받아 집계 표에 더한다(그룹 {@code search-log}).
 *
 * <p>읽지 못하는 레코드 · 빈 검색어 · 출처 없는 레코드는 건너뛴다(값은 찍지 않는다) — 분석용이라 DLT 로 보낼 만한 것이 아니다.
 * DB 가 실패하면 예외 그대로 — 공통 오류 처리기가 묶음을 다시 주고, 끝내 실패하면 DLT(그 묶음은 같은 트랜잭션이라 반쯤 더해지지 않는다).
 *
 * <p>[JA] search-performed を束で受け、集計表に足す。読めないレコードは飛ばす(値は出さない)。DB の失敗はそのまま例外 —
 * 共通のエラーハンドラが束を再配送し、最後は DLT。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SearchLogListener {

    private final SearchLogStore store;
    private final ObjectMapper json;
    /** 레코드 헤더의 traceparent 로 보낸 쪽(비컨 요청)의 추적을 이어받는다(docs/51 §4h, B-60b). [JA] レコードヘッダーの traceparent で送った側(ビーコン要求)の追跡を引き継ぐ(docs/51 §4h、B-60b)。 */
    private final OutboxTraceContext outboxTraceContext;

    @KafkaListener(id = SearchLogTopics.GROUP, topics = SearchLogTopics.TOPIC,
            containerFactory = "searchLogListenerContainerFactory")
    void receive(List<String> payloads, @Headers Map<String, Object> kafkaHeaders) {
        store.record(parse(payloads, i -> outboxTraceContext.openFrom(
                OutboxTraceContext.recordHeaders(kafkaHeaders, i), "receive search-performed")));
    }

    List<SearchPerformedEvent> parse(List<String> payloads) {
        return parse(payloads, i -> null);
    }

    private List<SearchPerformedEvent> parse(List<String> payloads, IntFunction<OutboxTraceContext.TraceScope> trace) {
        List<SearchPerformedEvent> events = new ArrayList<>(payloads.size());
        int skipped = 0;
        for (int i = 0; i < payloads.size(); i++) {
            String p = payloads.get(i);
            try (OutboxTraceContext.TraceScope scope = trace.apply(i)) {
                SearchPerformedEvent e = p == null ? null : json.readValue(p, SearchPerformedEvent.class);
                String term = e == null ? null : SearchLogTerms.normalize(e.term());
                if (term == null || !term.equals(e.term()) || e.origin() == null || e.origin().length() != 32) {
                    skipped++;
                    continue;
                }
                events.add(e);
            } catch (Exception ex) {
                skipped++;
            }
        }
        if (skipped > 0) {
            log.warn("검색 기록 레코드 {}개를 건너뜀(모양이 틀림)", skipped);
        }
        return events;
    }
}
