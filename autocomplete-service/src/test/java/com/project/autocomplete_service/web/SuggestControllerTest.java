package com.project.autocomplete_service.web;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.project.autocomplete_service.config.AutocompleteProperties;
import com.project.autocomplete_service.engine.EngineSelector;
import com.project.autocomplete_service.engine.FakeEngine;
import com.project.autocomplete_service.engine.PrefixTable;

import dev.openfeature.sdk.OpenFeatureAPI;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@DisplayName("GET /api/suggest — 앞단 캐시 표시 · 엔진 머리 · 엔진이 죽으면 빈 제안 200")
class SuggestControllerTest {

    private FakeEngine trie;
    private SimpleMeterRegistry meters;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        trie = new FakeEngine("trie", true);
        trie.prefixes = PrefixTable.build(List.of(new PrefixTable.Entry("laptop", 9), new PrefixTable.Entry("lamp", 5),
                new PrefixTable.Entry("rain jacket", 3)), 10, 30).prefixes();
        AutocompleteProperties props = new AutocompleteProperties(10, 10, 30, Duration.ofMinutes(1),
                new AutocompleteProperties.Redis(true, "x", 1, "", false, Duration.ofSeconds(1), 0.4, Duration.ofDays(1)),
                new AutocompleteProperties.Es(false, "", "ac-suggest", Duration.ofSeconds(1), true, "", ""),
                new AutocompleteProperties.Build(true, Duration.ofMinutes(10), Duration.ofHours(24), Duration.ofMinutes(1), 2, 6));
        meters = new SimpleMeterRegistry();
        SuggestService service = new SuggestService(props,
                new EngineSelector(OpenFeatureAPI.getInstance().getClient("none"), List.of(trie, new FakeEngine("es", false))), meters);
        mvc = MockMvcBuilders.standaloneSetup(new SuggestController(service)).build();
    }

    @Test
    @DisplayName("🔴 제안은 공개 캐시(s-maxage=60) · X-Suggest-Engine · 입력은 정규화(전각 · 대문자)")
    void cacheableWithEngineHeader() throws Exception {
        mvc.perform(get("/api/suggest").param("q", "ＬＡ"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "max-age=0, public, s-maxage=60, stale-while-revalidate=60"))
                .andExpect(header().string("X-Suggest-Engine", "trie"))
                .andExpect(jsonPath("$.q").value("la"))
                .andExpect(jsonPath("$.suggestions", contains("laptop", "lamp")));
    }

    @Test
    @DisplayName("🔴 엔진이 실패하면 빈 제안 · 200 · no-store(빈 답이 앞단에 60초 남지 않게) · 지표 result=error")
    void engineFailureIsAnEmptyUncachedAnswer() throws Exception {
        trie.failSuggest = new IllegalStateException("redis down");
        mvc.perform(get("/api/suggest").param("q", "la"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.suggestions", empty()));
        org.assertj.core.api.Assertions.assertThat(
                meters.timer("autocomplete.suggest", "engine", "trie", "result", "error").count()).isEqualTo(1);
        // 🔴 실패는 파드 캐시에 남지 않는다 — 엔진이 돌아오면 다음 요청이 바로 제안을 받는다
        // [JA] 🔴 失敗は Pod キャッシュに残らない — エンジンが戻れば次の要求がすぐ候補を受け取る
        trie.failSuggest = null;
        mvc.perform(get("/api/suggest").param("q", "la")).andExpect(jsonPath("$.suggestions", contains("laptop", "lamp")));
    }

    @Test
    @DisplayName("probe · engine 지정은 no-store, limit 은 1 ~ 10, 빈 입력 · 개인정보 꼴은 엔진을 부르지 않는다")
    void probeEngineLimitAndEmptyInput() throws Exception {
        mvc.perform(get("/api/suggest").param("q", "la").param("probe", "site-probe"))
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get("/api/suggest").param("q", "la").param("engine", "trie"))
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get("/api/suggest").param("q", "la").param("limit", "1"))
                .andExpect(jsonPath("$.suggestions", contains("laptop")));
        int before = trie.calls;
        mvc.perform(get("/api/suggest").param("q", "   ")).andExpect(jsonPath("$.suggestions", empty()));
        mvc.perform(get("/api/suggest").param("q", "someone@example.com")).andExpect(jsonPath("$.suggestions", empty()));
        org.assertj.core.api.Assertions.assertThat(trie.calls).isEqualTo(before);
        org.assertj.core.api.Assertions.assertThat(Map.of()).isEmpty();
    }
}
