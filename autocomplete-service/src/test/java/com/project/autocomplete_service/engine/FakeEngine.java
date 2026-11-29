package com.project.autocomplete_service.engine;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 시험용 엔진 — 표를 메모리에 두고, 실패 · 배포 여부를 고른다. [JA] 試験用エンジン。 */
public class FakeEngine implements SuggestEngine {

    private final String name;
    private final boolean deployed;
    public volatile RuntimeException failSuggest;
    public volatile RuntimeException failBuild;
    public volatile Generation generation;
    public Map<String, List<String>> prefixes = Map.of();
    public final List<String> builds = new ArrayList<>();
    public int calls;

    public FakeEngine(String name, boolean deployed) {
        this.name = name;
        this.deployed = deployed;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public boolean deployed() {
        return deployed;
    }

    @Override
    public List<String> suggest(String prefix, int limit) {
        calls++;
        if (failSuggest != null) {
            throw failSuggest;
        }
        return PrefixTable.lookup(prefixes, prefix, limit, 30);
    }

    @Override
    public Generation current() {
        return generation;
    }

    @Override
    public Generation build(PrefixTable table, String version) {
        if (failBuild != null) {
            throw failBuild;
        }
        prefixes = table.prefixes();
        builds.add(version);
        generation = new Generation(name + builds.size(), version, Instant.now(), table.terms().size());
        return generation;
    }
}
