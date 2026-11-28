package com.project.catalog_service.searchlog;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@DisplayName("검색 비컨 받는 곳 — text/plain 으로도 · 모양 검사 · 크기 상한")
class SearchLogControllerTest {

    private final SearchLogIngest ingest = mock(SearchLogIngest.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SearchLogController(ingest, new ObjectMapper())).build();

    @Test
    @DisplayName("sendBeacon 의 text/plain 본문을 JSON 으로 읽고 CF-Connecting-IP 를 넘긴다 — 204")
    void acceptsTextPlain() throws Exception {
        mvc.perform(post(SearchLogController.PATH).contentType(MediaType.TEXT_PLAIN).header("CF-Connecting-IP", "203.0.113.7")
                .content("{\"sessionId\":\"0f8fad5b-d9cb-469f-a165-70867728950e\",\"events\":[{\"q\":\"dress\",\"results\":3},{\"q\":7}]}"))
                .andExpect(status().isNoContent());
        verify(ingest).accept(eq("0f8fad5b-d9cb-469f-a165-70867728950e"),
                eq(List.of(new SearchLogIngest.Entry("dress", 3), new SearchLogIngest.Entry(null, null))), eq("203.0.113.7"));
    }

    @Test
    @DisplayName("세션 id · 이벤트 수 · JSON 모양이 틀리면 400, 8KB 를 넘으면 413 — 어느 쪽도 세지 않는다")
    void rejectsBadShapes() throws Exception {
        String twentyOne = "{\"q\":\"a\"},".repeat(21);
        for (String body : List.of("not json", "{\"sessionId\":\"short\",\"events\":[{\"q\":\"a\"}]}",
                "{\"sessionId\":\"0f8fad5b-d9cb\",\"events\":[]}",
                "{\"sessionId\":\"0f8fad5b-d9cb\",\"events\":[" + twentyOne.substring(0, twentyOne.length() - 1) + "]}",
                "{\"sessionId\":\"bad id with spaces\",\"events\":[{\"q\":\"a\"}]}")) {
            mvc.perform(post(SearchLogController.PATH).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(SearchLogController.PATH).contentType(MediaType.TEXT_PLAIN)
                .content("{\"sessionId\":\"0f8fad5b-d9cb\",\"events\":[{\"q\":\"" + "a".repeat(9000) + "\"}]}"))
                .andExpect(status().isPayloadTooLarge());
        verify(ingest, never()).accept(any(), anyList(), any());
    }
}
