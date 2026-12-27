package com.project.autocomplete_service.engine;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.project.autocomplete_service.config.AutocompleteProperties;

/**
 * ES 엔진 — completion suggester(docs/105 §13-3 · §14-3). 상품 색인과 나뉜 작은 인덱스 {@code ac-suggest-<세대>} 를 만들고
 * 별칭 {@code ac-suggest} 를 한 번의 {@code _aliases} 로 옮긴다(삭제가 즉시 반영되지 않는 completion 의 성질 때문에 통째로 다시 만든다).
 *
 * <p>분석기는 keyword + lowercase — 입력 전체의 접두사(Trie 와 같은 규칙). 정규화는 빌드 전에 이미 했다(common SearchTerms).
 * {@code fuzzy}(편집 거리 1 · 앞 2글자 고정, 4글자 이상에서만)는 Trie 에 없는 것 — 비교 항목이다(docs/105 §14-4 ⑤).
 *
 * <p>ES 에는 새 의존성 없이 HTTP(JDK HttpClient)로 — catalog 의 ES 클라이언트 설정과 엮지 않는다.
 *
 * <p>[JA] ES エンジン — completion suggester。小さなインデックスを作り別名を一回の _aliases で移す。分析器は keyword + lowercase
 * (入力全体の接頭辞 — Trie と同じ規則)。fuzzy は Trie にないもの(比較項目)。
 */
public class EsSuggestEngine implements SuggestEngine {

    public static final String NAME = "es";
    private static final int BULK = 2000;

    private static final Logger log = LoggerFactory.getLogger(EsSuggestEngine.class);

    private final AutocompleteProperties props;
    private final HttpClient http;
    private final JsonMapper json = com.project.common.json.PlainJson.MAPPER;

    public EsSuggestEngine(AutocompleteProperties props) {
        this.props = props;
        this.http = HttpClient.newBuilder().connectTimeout(props.es().timeout()).build();
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean deployed() {
        return props.es().enabled();
    }

    private String url(String path) {
        return props.es().url().replaceAll("/+$", "") + path;
    }

    private JsonNode call(String method, String path, String body, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url(path))).timeout(timeout)
                .header("Content-Type", path.endsWith("_bulk") ? "application/x-ndjson" : "application/json");
        String auth = props.es().basicAuth();
        if (auth != null) {
            b.header("Authorization", auth);
        }
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() == 404) {
                return null;
            }
            if (r.statusCode() >= 300) {
                throw new IllegalStateException("ES " + method + " " + path + " → " + r.statusCode());
            }
            return r.body().isEmpty() ? json.createObjectNode() : json.readTree(r.body());
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("ES 에 닿지 못함: " + e.getClass().getSimpleName(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("ES 호출 중단", e);
        }
    }

    @Override
    public List<String> suggest(String prefix, int limit) {
        // 정확한 접두사가 먼저, fuzzy 는 남은 자리만 — fuzzy 하나로 물으면 무게 순서라 'wireless e' 에
        // 'wireless mouse' · 'wireless projector'(한 글자 바꾼 접두사)가 정확히 맞는 'wireless e-reader' 를 밀어낸다. 한 요청에 둘을 묻는다.
        // [JA] 正確な接頭辞が先、fuzzy は残りの枠だけ — fuzzy 一つだと重み順で正確な一致が押し出される。
        boolean fuzzy = props.es().fuzzy() && prefix.codePointCount(0, prefix.length()) >= 4;
        ObjectNode q = json.createObjectNode();
        q.put("size", 0);
        q.putArray("_source").add("term");
        ObjectNode sg = q.putObject("suggest");
        sg.putObject("exact").put("prefix", prefix).set("completion", completion(limit));
        if (fuzzy) {
            ObjectNode c = completion(limit);
            c.putObject("fuzzy").put("fuzziness", 1).put("prefix_length", 2);
            sg.putObject("fuzzy").put("prefix", prefix).set("completion", c);
        }
        JsonNode r = call("POST", "/" + props.es().alias() + "/_search", q.toString(), props.es().timeout());
        if (r == null) {
            return List.of();   // 별칭이 아직 없다 — 빈 엔진
            // [JA] エイリアスがまだない — 空のエンジン
        }
        List<String> out = new ArrayList<>(limit);
        for (String name : fuzzy ? List.of("exact", "fuzzy") : List.of("exact")) {
            for (JsonNode opt : r.path("suggest").path(name).path(0).path("options")) {
                String t = opt.path("_source").path("term").asString(null);
                if (t != null && !out.contains(t) && out.size() < limit) {
                    out.add(t);
                }
            }
        }
        return out;
    }

    private ObjectNode completion(int limit) {
        return json.createObjectNode().put("field", "suggest").put("size", limit).put("skip_duplicates", true);
    }

    @Override
    public Generation current() {
        JsonNode aliases = call("GET", "/_alias/" + props.es().alias(), null, props.es().timeout());
        if (aliases == null || !aliases.propertyNames().iterator().hasNext()) {
            return null;
        }
        String index = aliases.propertyNames().iterator().next();
        JsonNode meta = call("GET", "/" + index + "/_mapping", null, props.es().timeout());
        JsonNode m = meta == null ? null : meta.path(index).path("mappings").path("_meta");
        if (m == null || m.isMissingNode()) {
            return new Generation(index, null, null, 0);
        }
        return new Generation(index, m.path("version").asString(null),
                m.hasNonNull("builtAt") ? Instant.parse(m.path("builtAt").asString("")) : null, m.path("terms").asInt(0));
    }

    @Override
    public Generation build(PrefixTable table, String version) {
        String alias = props.es().alias();
        String index = alias + "-" + Long.toString(System.currentTimeMillis(), 36);
        Instant builtAt = Instant.now();
        Duration slow = Duration.ofSeconds(60);
        Map<String, Object> mapping = new LinkedHashMap<>();
        mapping.put("settings", Map.of("number_of_shards", 1, "number_of_replicas", 0,
                "analysis", Map.of("analyzer", Map.of("ac_keyword", Map.of(
                        "type", "custom", "tokenizer", "keyword", "filter", List.of("lowercase"))))));
        mapping.put("mappings", Map.of(
                "_meta", Map.of("version", version, "builtAt", builtAt.toString(), "terms", table.terms().size()),
                "properties", Map.of(
                        "term", Map.of("type", "keyword", "index", false),
                        "suggest", Map.of("type", "completion", "analyzer", "ac_keyword",
                                "preserve_separators", true, "max_input_length", 100))));
        try {
            call("PUT", "/" + index, json.writeValueAsString(mapping), slow);
            StringBuilder bulk = new StringBuilder();
            int n = 0;
            for (PrefixTable.Entry e : table.terms()) {
                bulk.append("{\"index\":{}}\n");
                ObjectNode doc = json.createObjectNode().put("term", e.term());
                // 입력은 검색어 · 읽기 · 히라가나 꼴(Trie 와 같은 키 — PrefixTable.keysOf), 돌려주는 것은 _source 의 term
                // [JA] input は検索語 · 読み · ひらがなの形(Trie と同じキー — PrefixTable.keysOf)、返すのは _source の term
                tools.jackson.databind.node.ArrayNode input = doc.putObject("suggest").put("weight", e.weight()).putArray("input");
                for (String k : PrefixTable.keysOf(e)) {
                    input.add(k);
                }
                bulk.append(doc).append('\n');
                if (++n % BULK == 0) {
                    bulk(index, bulk);
                }
            }
            bulk(index, bulk);
            call("POST", "/" + index + "/_refresh", null, slow);
            // 별칭을 한 번에 옮긴다 — 옛 인덱스에서 빼고 새 인덱스에 붙이기가 하나의 요청
            // [JA] エイリアスを一度に移す — 旧インデックスから外して新インデックスに付けるのが一つの要求
            ObjectNode actions = json.createObjectNode();
            ArrayNode list = actions.putArray("actions");
            JsonNode old = call("GET", "/_alias/" + alias, null, props.es().timeout());
            List<String> previous = new ArrayList<>();
            if (old != null) {
                for (Iterator<String> it = old.propertyNames().iterator(); it.hasNext();) {
                    String i = it.next();
                    previous.add(i);
                    list.addObject().putObject("remove").put("index", i).put("alias", alias);
                }
            }
            list.addObject().putObject("add").put("index", index).put("alias", alias);
            call("POST", "/_aliases", actions.toString(), slow);
            dropOlder(alias, index, previous);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("ES 세대 만들기 실패: " + e.getClass().getSimpleName(), e);
        } catch (RuntimeException e) {
            try {
                call("DELETE", "/" + index, null, slow);   // 반쪽 인덱스 — 별칭은 옛 것 그대로
                // [JA] 半端なインデックス — エイリアスは旧いまま
            } catch (RuntimeException ignored) {
                // 지우기 실패는 다음 빌드의 정리가 맡는다
                // [JA] 削除の失敗は次のビルドの整理が受け持つ
            }
            throw e;
        }
        log.info("자동완성 ES 세대 {} — 검색어 {} (원본 {})", index, table.terms().size(), version);
        return new Generation(index, version, builtAt, table.terms().size());
    }

    private void bulk(String index, StringBuilder body) {
        if (body.isEmpty()) {
            return;
        }
        JsonNode r = call("POST", "/" + index + "/_bulk", body.toString(), Duration.ofSeconds(60));
        body.setLength(0);
        if (r != null && r.path("errors").asBoolean(false)) {
            throw new IllegalStateException("ES bulk 에 실패한 문서가 있다");
        }
    }

    /** 지금 · 바로 앞 밖의 세대 인덱스를 지운다. [JA] 今 · 直前以外の世代インデックスを削除する。 */
    private void dropOlder(String alias, String keep, List<String> previous) {
        JsonNode all = call("GET", "/" + alias + "-*/_settings/index.creation_date", null, props.es().timeout());
        if (all == null) {
            return;
        }
        for (Iterator<String> it = all.propertyNames().iterator(); it.hasNext();) {
            String i = it.next();
            if (!i.equals(keep) && !previous.contains(i)) {
                call("DELETE", "/" + i, null, Duration.ofSeconds(30));
            }
        }
        // 바로 앞이 둘 이상이면(손으로 붙인 별칭) 가장 최근 하나만 남긴다
        // [JA] 直前が二つ以上なら(手で付けたエイリアス)最新の一つだけ残す
        if (previous.size() > 1) {
            previous.sort(null);
            for (String i : previous.subList(0, previous.size() - 1)) {
                call("DELETE", "/" + i, null, Duration.ofSeconds(30));
            }
        }
    }
}
