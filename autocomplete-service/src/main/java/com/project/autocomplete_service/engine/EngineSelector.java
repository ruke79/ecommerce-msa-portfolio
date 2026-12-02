package com.project.autocomplete_service.engine;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.ImmutableContext;

/**
 * 이 접두사를 어느 엔진이 답할지 — 기능 플래그 {@value #FLAG}(docs/74 · docs/105 §14-1).
 *
 * <p>나누는 기준은 <b>정규화한 접두사</b>다(catalog 의 {@code catalog.search-engine} 과 같은 이유) — 같은 접두사는 언제나 같은 엔진이라
 * 앞단 캐시(주소마다)와 어긋나지 않는다. 고른 엔진이 이 배포에 없으면({@link SuggestEngine#deployed()} false — 운영 OCI 의 ES)
 * 평가하지 않고 기본 엔진 — 평가해서 'es' 로 기록되면 지표가 거짓말을 한다. 엔진 고장 때 다른 엔진으로 넘기는 것은 여기가 아니고
 * 없다(빈 제안 — 비교가 섞이지 않게).
 *
 * <p>{@code override}(실습 비교 · k6 의 {@code engine=} 쿼리)는 배포된 엔진일 때만 따른다.
 *
 * <p>[JA] この接頭辞をどのエンジンが答えるか — 機能フラグ。分ける基準は正規化した接頭辞(前段キャッシュとずれない)。
 * 選んだエンジンがこのデプロイになければ評価せず既定のエンジン。障害時に別エンジンへ回すことはしない。
 */
public class EngineSelector {

    public static final String FLAG = "autocomplete.engine";

    private final Client flags;
    private final Map<String, SuggestEngine> engines;
    private final SuggestEngine fallback;

    public EngineSelector(Client flags, List<SuggestEngine> engines) {
        this.flags = flags;
        this.engines = engines.stream().collect(Collectors.toMap(SuggestEngine::name, Function.identity()));
        this.fallback = this.engines.getOrDefault(TrieRedisEngine.NAME, engines.get(0));
    }

    public SuggestEngine select(String prefix, String override) {
        if (override != null) {
            SuggestEngine e = engines.get(override);
            if (e != null && e.deployed()) {
                return e;
            }
        }
        long deployed = engines.values().stream().filter(SuggestEngine::deployed).count();
        if (deployed < 2) {
            return engines.values().stream().filter(SuggestEngine::deployed).findFirst().orElse(fallback);
        }
        String variant = flags.getStringValue(FLAG, TrieRedisEngine.NAME, new ImmutableContext(prefix));
        SuggestEngine e = engines.get(variant);
        return e != null && e.deployed() ? e : fallback;
    }

    public List<SuggestEngine> deployed() {
        return engines.values().stream().filter(SuggestEngine::deployed).toList();
    }
}
