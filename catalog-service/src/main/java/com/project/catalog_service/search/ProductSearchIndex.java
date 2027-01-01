package com.project.catalog_service.search;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.VersionType;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.indices.update_aliases.Action;
import lombok.extern.slf4j.Slf4j;

/**
 * 상품 검색 인덱스(docs/112 §4 · §6-3) — 세대 인덱스 {@code products-<UTC 시각>} 와 별칭 둘.
 *
 * <ul>
 *   <li>{@value #READ_ALIAS} — 검색이 읽는다. 늘 한 세대.</li>
 *   <li>{@value #WRITE_ALIAS} — 릴레이가 쓴다. 전체 재색인 중에는 <b>옛 세대 · 새 세대 둘 다</b> — 재색인 동안 바뀐 상품이 새 세대에서
 *       빠지지 않게. ES 는 인덱스가 둘인 별칭에 쓰기를 받지 않으므로 별칭을 풀어 인덱스마다 bulk 한다({@link #writeTargets}).</li>
 * </ul>
 *
 * <p><b>쓰기 순서는 외부 버전으로 정한다.</b> 문서의 버전 = 그 문서를 PostgreSQL 에서 읽기 <b>직전</b>의 DB 시각(마이크로초). 늦게 읽은 것은 더
 * 새로운 상태이므로, 재색인 배치와 릴레이가 같은 상품을 겹쳐 써도 늦게 읽은 쪽이 남는다({@code version_type=external} — 낮은 버전 쓰기는
 * 409 로 거절되고, 그것은 '이미 더 새 문서가 있다' 라서 성공으로 센다). 상품의 {@code updated_at} 에 기대지 않는다 — SKU · 사이즈 · 상세만
 * 바뀌면 그 값이 바뀌지 않는다.
 *
 * <p>매핑은 {@code es/products-mapping.json}({@code dynamic: strict} — 모르는 필드는 색인 실패로 드러난다), 분석기는
 * {@code catalog.search.es.settings-path}(운영 nori · kuromoji, 시험은 같은 이름의 standard) + 노멀라이저 {@code lc}(소문자 — 앱이 NFKC 를 먼저 한다).
 *
 * <p>[JA] 商品検索インデックス — 世代インデックスとエイリアス二つ(読み · 書き)。再索引中の書きエイリアスは旧 · 新の二世代で、別名を解いて
 *      インデックスごとに bulk する。書きの順序は外部バージョン(PostgreSQL から読む直前の DB 時刻)— 後で読んだ方が新しい状態なので残る。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "search.engine", havingValue = "es")
public class ProductSearchIndex {

    public static final String READ_ALIAS = "products-read";
    public static final String WRITE_ALIAS = "products-write";
    /** 세대 인덱스 이름의 앞부분 — 옛 배치의 {@code products-<시각>-products} · {@code product-alias} 와 겹치지 않게 {@code -g}. */
    // [JA] 世代インデックス名の前半 — 旧バッチの {@code products-<時刻>-products} · {@code product-alias} と重ならないよう {@code -g}。
    public static final String PREFIX = "products-g";
    /**
     * 매핑 판 — 매핑이나 분석기를 바꾸면 올린다(_meta · 재색인 안내). 2 = 한국어 · 일본어 분석기가 소문자 · 폭을 접는다(2027-01-01).
     * 분석기는 인덱스를 만들 때 정해지므로 전체 재색인({@code ops/03}) 뒤의 새 세대부터 듣는다.
     *
     * <p>[JA] マッピングの版 — マッピングか分析器を変えたら上げる。分析器は索引の作成時に決まるので、全体の再索引の後の世代から効く。
     */
    public static final int MAPPING_VERSION = 2;

    private static final DateTimeFormatter GENERATION = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final ElasticsearchClient client;
    private final String settingsPath;
    private final JsonMapper json = com.project.common.json.PlainJson.MAPPER;

    public ProductSearchIndex(ElasticsearchClient client,
            @Value("${catalog.search.es.settings-path:/es/es-settings.json}") String settingsPath) {
        this.client = client;
        this.settingsPath = settingsPath;
    }

    public ElasticsearchClient client() {
        return client;
    }

    /** 검색이 읽을 수 있는가 — 읽기 별칭이 있다(전체 재색인을 한 번 마쳤다). */
    // [JA] 検索が読めるか — 読みエイリアスがある(全体再索引を一度終えた)。
    public boolean readable() throws IOException {
        return client.indices().existsAlias(a -> a.name(READ_ALIAS)).value();
    }

    /** 쓰기 별칭 뒤의 인덱스들(재색인 중이면 둘). 별칭이 없으면 빈 목록 — 릴레이는 아무것도 맡지 않는다. */
    // [JA] 書きエイリアスの後ろのインデックス(再索引中なら二つ)。エイリアスがなければ空リスト — リレーは何も受け持たない。
    public List<String> writeTargets() throws IOException {
        return aliasIndices(WRITE_ALIAS);
    }

    public List<String> readTargets() throws IOException {
        return aliasIndices(READ_ALIAS);
    }

    private List<String> aliasIndices(String alias) throws IOException {
        if (!client.indices().existsAlias(a -> a.name(alias)).value()) {
            return List.of();
        }
        return new ArrayList<>(new TreeSet<>(client.indices().getAlias(g -> g.name(alias)).aliases().keySet()));
    }

    /**
     * 새 세대를 만들고 쓰기 별칭에 더한다 — 이때부터 릴레이가 옛 · 새 둘 다에 쓴다. 새로 고침은 끈다(재색인 끝에 켠다).
     * [JA] 新しい世代を作り書きエイリアスに加える — この時からリレーが旧 · 新の両方に書く。リフレッシュは切る(再索引の終わりに入れる)。
     * sourceCount: PostgreSQL の生きた商品数(_meta — エイリアス切り替え前の点検)。
     *
     *
     *
     *
     *
     *
     * @param sourceCount PostgreSQL 의 살아 있는 상품 수(_meta — 별칭 바꾸기 전 점검)
     */
    public String createGeneration(long sourceCount) throws IOException {
        String name = PREFIX + ZonedDateTime.now(ZoneOffset.UTC).format(GENERATION);
        String body = createBody(sourceCount);
        client.indices().create(c -> c.index(name).withJson(new StringReader(body)));
        client.indices().updateAliases(u -> u.actions(Action.of(a -> a.add(ad -> ad.index(name).alias(WRITE_ALIAS)))));
        log.info("검색 인덱스 세대 {} 를 만들고 쓰기 별칭에 더했다(원본 상품 {}개)", name, sourceCount);
        return name;
    }

    String createBody(long sourceCount) throws IOException {
        ObjectNode settings = (ObjectNode) json.readTree(read(settingsPath));
        ObjectNode index = settings.has("index") ? (ObjectNode) settings.get("index") : settings.putObject("index");
        index.put("refresh_interval", "-1");
        // 깊은 쪽은 search_after(P3) 전까지 from + size — 결과 창 상한 기본 10,000 그대로(넘으면 PostgreSQL 로 간다).
        // [JA] 深い側は search_after(P3)まで from + size — 結果ウィンドウ上限は既定の 10,000 のまま(超えると PostgreSQL へ行く)。
        ObjectNode analysis = settings.has("analysis") ? (ObjectNode) settings.get("analysis") : settings.putObject("analysis");
        ObjectNode normalizers = analysis.has("normalizer") ? (ObjectNode) analysis.get("normalizer") : analysis.putObject("normalizer");
        ObjectNode lc = normalizers.putObject("lc");
        lc.put("type", "custom");
        lc.putArray("filter").add("lowercase");

        ObjectNode mappings = (ObjectNode) json.readTree(read("/es/products-mapping.json"));
        ObjectNode meta = mappings.putObject("_meta");
        meta.put("mappingVersion", MAPPING_VERSION);
        meta.put("createdAt", ZonedDateTime.now(ZoneOffset.UTC).toString());
        meta.put("sourceCount", sourceCount);

        ObjectNode body = json.createObjectNode();
        body.set("settings", settings);
        body.set("mappings", mappings);
        return json.writeValueAsString(body);
    }

    /**
     * 재색인을 마친 세대를 검색에 내놓는다 — 새로 고침을 켜고 · 한 번 새로 고친 뒤, 별칭 바꾸기 한 번(읽기는 새 세대만, 쓰기에서 옛 세대
     * 빼기). 옛 세대는 하나만 남기고(되돌리기 — 다음 재색인 때 지운다) 더 오래된 것은 지운다.
     * [JA] 再索引を終えた世代を検索に出す — リフレッシュを入れ · 一度リフレッシュした後、エイリアス切り替え一回(読みは新世代だけ、書きから旧世代を
     * 外す)。旧世代は一つだけ残し(ロールバック用 — 次の再索引で消す)、それより古いものは消す。
     */
    public void publish(String generation) throws IOException {
        client.indices().putSettings(p -> p.index(generation).settings(s -> s.refreshInterval(t -> t.time("1s"))));
        client.indices().refresh(r -> r.index(generation));
        List<String> oldRead = readTargets();
        List<String> oldWrite = writeTargets();
        List<Action> actions = new ArrayList<>();
        for (String i : oldRead) {
            if (!i.equals(generation)) {
                actions.add(Action.of(a -> a.remove(r -> r.index(i).alias(READ_ALIAS))));
            }
        }
        for (String i : oldWrite) {
            if (!i.equals(generation)) {
                actions.add(Action.of(a -> a.remove(r -> r.index(i).alias(WRITE_ALIAS))));
            }
        }
        actions.add(Action.of(a -> a.add(ad -> ad.index(generation).alias(READ_ALIAS))));
        if (!oldWrite.contains(generation)) {
            actions.add(Action.of(a -> a.add(ad -> ad.index(generation).alias(WRITE_ALIAS))));
        }
        client.indices().updateAliases(u -> u.actions(actions));
        log.info("검색 인덱스 세대 {} 를 내놓았다(옛 읽기 {})", generation, oldRead);
        dropOldGenerations(generation, oldRead);
    }

    /** 재색인이 중간에 실패했다 — 그 세대를 쓰기 별칭에서 빼고 지운다(읽기는 옛 세대 그대로). */
    // [JA] 再索引が途中で失敗した — その世代を書きエイリアスから外して消す(読みは旧世代のまま)。
    public void abandon(String generation) {
        try {
            client.indices().delete(d -> d.index(generation));
            log.warn("재색인을 마치지 못한 세대 {} 를 지웠다 — 검색은 옛 세대 그대로", generation);
        } catch (IOException | ElasticsearchException e) {
            log.warn("마치지 못한 세대 {} 를 지우지 못했다 — 손으로 지운다 ({})", generation, e.getClass().getSimpleName());
        }
    }

    private void dropOldGenerations(String current, List<String> keep) throws IOException {
        Set<String> all = new TreeSet<>(client.indices().get(g -> g.index(PREFIX + "*")).indices().keySet());
        for (String i : all) {
            if (!i.equals(current) && !keep.contains(i)) {
                client.indices().delete(d -> d.index(i));
                log.info("옛 검색 인덱스 세대 {} 를 지웠다", i);
            }
        }
    }

    public long count(String index) throws IOException {
        return client.count(c -> c.index(index)).count();
    }

    /**
     * 문서 쓰기 · 지우기를 인덱스마다 한 번의 bulk 로 — 버전은 외부 버전(읽기 직전 DB 시각, 마이크로초).
     * [JA] 文書の書き込み · 削除をインデックスごとに一回の bulk で — バージョンは外部バージョン(読む直前の DB 時刻、マイクロ秒)。
     * 戻り値: 失敗した商品番号 → 理由(バージョン衝突 409 は「既により新しい文書」なので失敗ではない)。
     *
     *
     *
     *
     *
     *
     * @return 실패한 상품 번호 → 사유(버전 충돌 409 는 '이미 더 새 문서' 라 실패가 아니다)
     */
    public Map<Long, String> bulk(List<String> targets, Map<Long, Map<String, Object>> docs, Set<Long> deletes, long version)
            throws IOException {
        Map<Long, String> failed = new HashMap<>();
        if (targets.isEmpty() || (docs.isEmpty() && deletes.isEmpty())) {
            return failed;
        }
        for (String target : targets) {
            List<BulkOperation> ops = new ArrayList<>(docs.size() + deletes.size());
            docs.forEach((id, doc) -> ops.add(BulkOperation.of(o -> o.index(i -> i.index(target).id(String.valueOf(id))
                    .versionType(VersionType.External).version(version).document(doc)))));
            for (Long id : deletes) {
                ops.add(BulkOperation.of(o -> o.delete(d -> d.index(target).id(String.valueOf(id))
                        .versionType(VersionType.External).version(version))));
            }
            BulkResponse response = client.bulk(b -> b.operations(ops));
            if (response.errors()) {
                for (BulkResponseItem item : response.items()) {
                    if (item.error() == null || item.status() == 409 || (item.status() == 404 && deletes.contains(Long.valueOf(item.id())))) {
                        continue;
                    }
                    failed.put(Long.valueOf(item.id()), shorten(item.error().type() + ": " + item.error().reason()));
                }
            }
        }
        return failed;
    }

    private static String shorten(String reason) {
        return reason.length() > 300 ? reason.substring(0, 300) : reason;
    }

    private static String read(String path) throws IOException {
        String p = path.startsWith("/") ? path.substring(1) : path;
        try (InputStream in = new ClassPathResource(p).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
