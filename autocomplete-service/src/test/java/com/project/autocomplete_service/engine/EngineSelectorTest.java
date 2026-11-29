package com.project.autocomplete_service.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.providers.memory.Flag;
import dev.openfeature.sdk.providers.memory.InMemoryProvider;

@DisplayName("EngineSelector — 플래그 autocomplete.engine · 없는 엔진은 고르지 않는다")
class EngineSelectorTest {

    private static Client flags(String variant) {
        OpenFeatureAPI api = OpenFeatureAPI.getInstance();
        api.setProviderAndWait("ac-" + variant, new InMemoryProvider(java.util.Map.of(EngineSelector.FLAG,
                Flag.<String>builder().variant("trie", "trie").variant("es", "es").defaultVariant(variant).build())));
        return api.getClient("ac-" + variant);
    }

    @Test
    @DisplayName("둘 다 배포됐으면 플래그를 따른다")
    void followsFlagWhenBothDeployed() {
        FakeEngine trie = new FakeEngine("trie", true);
        FakeEngine es = new FakeEngine("es", true);
        assertThat(new EngineSelector(flags("es"), List.of(trie, es)).select("lap", null)).isSameAs(es);
        assertThat(new EngineSelector(flags("trie"), List.of(trie, es)).select("lap", null)).isSameAs(trie);
    }

    @Test
    @DisplayName("🔴 ES 가 없는 배포(운영 OCI)는 플래그가 es 여도 Trie — 평가하지 않는다")
    void neverPicksAnEngineThatIsNotDeployed() {
        FakeEngine trie = new FakeEngine("trie", true);
        FakeEngine es = new FakeEngine("es", false);
        Client client = flags("es");
        java.util.concurrent.atomic.AtomicInteger evaluations = new java.util.concurrent.atomic.AtomicInteger();
        client.addHooks(new dev.openfeature.sdk.Hook<Object>() {
            @Override
            public java.util.Optional<dev.openfeature.sdk.EvaluationContext> before(dev.openfeature.sdk.HookContext<Object> ctx,
                    java.util.Map<String, Object> hints) {
                evaluations.incrementAndGet();
                return java.util.Optional.empty();
            }
        });
        EngineSelector s = new EngineSelector(client, List.of(trie, es));
        assertThat(s.select("lap", null)).isSameAs(trie);
        assertThat(evaluations).as("평가해서 'es' 로 기록되면 지표가 거짓말을 한다").hasValue(0);
        assertThat(s.select("lap", "es")).as("지정도 배포된 엔진만").isSameAs(trie);
        assertThat(s.deployed()).containsExactly(trie);
    }

    @Test
    @DisplayName("engine 지정(실습 비교)은 배포된 엔진이면 플래그보다 앞선다")
    void overrideWins() {
        FakeEngine trie = new FakeEngine("trie", true);
        FakeEngine es = new FakeEngine("es", true);
        assertThat(new EngineSelector(flags("trie"), List.of(trie, es)).select("lap", "es")).isSameAs(es);
        assertThat(new EngineSelector(flags("trie"), List.of(trie, es)).select("lap", "nope")).isSameAs(trie);
    }
}
