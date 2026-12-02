package com.project.autocomplete_service;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 검색어 자동완성 — 타이핑 한 글자마다 불리므로 catalog 와 파드를 나눈다(docs/105 §2 · §14-1).
 *
 * <p>읽기 경로는 엔진(전용 Redis 의 Trie 또는 ES 의 suggest 인덱스)만 본다 — DB 도 catalog 도 부르지 않는다. 엔진이 닿지 않으면
 * <b>빈 제안 · 200</b>(검색창은 그대로 쓴다, docs/105 §7). 사전은 {@code SuggestionBuilder} 가 catalog 의 내부 경로에서 읽어 만든다.
 *
 * <p>[JA] 検索語の自動補完 — 一文字ごとに呼ばれるので catalog と Pod を分ける。読み取り経路はエンジンだけを見て、届かなければ
 * 空の提案 · 200。辞書は SuggestionBuilder が catalog の内部経路から読んで作る。
 */
@SpringBootApplication
@EnableDiscoveryClient
@EnableFeignClients
@EnableScheduling
@ConfigurationPropertiesScan
public class AutocompleteApplication {

    public static void main(String[] args) {
        SpringApplication.run(AutocompleteApplication.class, args);
    }
}
