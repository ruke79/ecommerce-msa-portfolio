package com.project.catalog_service.searchlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("검색 기록 컨슈머 — 모양이 틀린 레코드는 건너뛴다(정규화되지 않은 검색어 · 출처 없음 포함)")
class SearchLogListenerTest {

    private final SearchLogListener listener = new SearchLogListener(mock(SearchLogStore.class), new ObjectMapper(),
            mock(com.project.common.outbox.OutboxTraceContext.class));
    private static final String ORIGIN = "0123456789abcdef0123456789abcdef";

    @Test
    void skipsMalformed() {
        assertThat(listener.parse(Arrays.asList(
                "{\"term\":\"dress\",\"origin\":\"" + ORIGIN + "\",\"zero\":false,\"at\":1}",
                "{\"term\":\"Dress\",\"origin\":\"" + ORIGIN + "\",\"zero\":false,\"at\":1}",
                "{\"term\":\"dress\",\"origin\":null,\"zero\":false,\"at\":1}",
                "{\"term\":\"dress\",\"origin\":\"short\",\"zero\":false,\"at\":1}",
                "garbage", null)))
                .extracting(SearchPerformedEvent::term).containsExactly("dress");
    }
}
