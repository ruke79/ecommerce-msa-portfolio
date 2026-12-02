package com.project.autocomplete_service.config;

import java.time.Clock;
import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.project.autocomplete_service.dictionary.SuggestionBuilder;
import com.project.autocomplete_service.engine.EngineSelector;
import com.project.autocomplete_service.engine.EsSuggestEngine;
import com.project.autocomplete_service.engine.SuggestEngine;
import com.project.autocomplete_service.engine.TrieRedisEngine;
import com.project.autocomplete_service.source.CatalogTermsClient;
import com.project.autocomplete_service.web.SuggestService;

import dev.openfeature.sdk.Client;
import io.micrometer.core.instrument.MeterRegistry;

/** 엔진 · 고르기 · 빌드 · 제안의 빈. [JA] エンジン · 選択 · ビルド · 提案の Bean。 */
@Configuration
public class AutocompleteConfig {

    @Bean(destroyMethod = "close")
    TrieRedisEngine trieRedisEngine(AutocompleteProperties props) {
        return new TrieRedisEngine(props);
    }

    @Bean
    EsSuggestEngine esSuggestEngine(AutocompleteProperties props) {
        return new EsSuggestEngine(props);
    }

    @Bean
    EngineSelector engineSelector(Client flags, List<SuggestEngine> engines) {
        return new EngineSelector(flags, engines);
    }

    @Bean
    SuggestService suggestService(AutocompleteProperties props, EngineSelector selector, MeterRegistry meters) {
        return new SuggestService(props, selector, meters);
    }

    @Bean
    SuggestionBuilder suggestionBuilder(AutocompleteProperties props, CatalogTermsClient catalog, EngineSelector selector,
            TrieRedisEngine trie, MeterRegistry meters) {
        return new SuggestionBuilder(props, catalog::terms, selector, trie, meters, Clock.systemUTC());
    }
}
