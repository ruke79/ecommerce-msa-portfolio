package com.project.catalog_service.searchlog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import tools.jackson.databind.json.JsonMapper;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("검색 기록 컨슈머 — 모양이 틀린 레코드는 건너뛴다(정규화되지 않은 검색어 · 출처 없음 포함)")
class SearchLogListenerTest {

    private final SearchLogListener listener = new SearchLogListener(mock(SearchLogStore.class), com.project.common.json.PlainJson.MAPPER,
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

    @Test
    @org.junit.jupiter.api.DisplayName("🔴 id 를 읽는다 · 모르는 필드가 있어도 버리지 않는다(발행자가 먼저 새 판이 되는 배포) · id 없는 옛 레코드는 null")
    void readsIdAndToleratesUnknownFields() {
        assertThat(listener.parse(Arrays.asList(
                "{\"term\":\"dress\",\"origin\":\"" + ORIGIN + "\",\"zero\":false,\"at\":1,\"id\":\"abc\",\"later\":7}",
                "{\"term\":\"coat\",\"origin\":\"" + ORIGIN + "\",\"zero\":false,\"at\":1}")))
                .extracting(SearchPerformedEvent::id).containsExactly("abc", null);
    }
}
