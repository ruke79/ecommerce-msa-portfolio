package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 앞단(Cloudflare) 캐시 적중률 측정 — k6 시나리오 {@code ops/k6/edge-cache.js} · 계획 {@code edge-plan.js} · 모델
 * {@code ops/tools/edge-cache-model.py}(docs/91 §2-9-1).
 *
 * <p>노트북 한 대로 운영 주소에 보내는 도구라 안전장치가 핵심이다 — 도착률 상한(기본 50 · 최대 100), 운영 백업 시간대 거절,
 * CF-Connecting-IP · 탐침 쿼리를 싣지 않음, revalidated 는 원본에 간 것으로 센다. k6 는 없어도 된다 — k6 모듈을 흉내 낸 가짜로
 * node 에서 setup → 요청 → 요약까지 돌리고 그 요약을 모델에 넣는다(node · python3 가 없으면 건너뛴다).
 *
 * <p>[JA] 前段キャッシュのヒット率計測。上限 · バックアップ時間帯 · ヘッダー · revalidated の扱いを守る。k6 モジュールの偽物で node 上で通しで動かす。
 */
@DisplayName("ops/k6/edge-cache · edge-cache-model — 앞단 적중률 측정 (docs/91 §2-9-1)")
class EdgeCacheToolTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String read(String rel) throws IOException {
        return Files.readString(repoRoot().resolve(rel), StandardCharsets.UTF_8);
    }

    private static boolean has(String... cmd) {
        try {
            return new ProcessBuilder(cmd).start().waitFor(20, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private record Run(int code, String out) {
    }

    private Run run(Path dir, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).as(out).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** k6 모듈 가짜 + 두 시나리오 파일(.mjs) 을 tmp 에. [JA] k6 モジュールの偽物 + 二つのシナリオファイル(.mjs)を tmp に。 */
    private void stageK6() throws IOException {
        Path k6 = Files.createDirectories(tmp.resolve("node_modules/k6"));
        Files.writeString(k6.resolve("package.json"), """
                {"name":"k6","type":"module","exports":{".":"./index.js","./http":"./http.js","./metrics":"./metrics.js","./execution":"./execution.js"}}
                """);
        Files.writeString(k6.resolve("index.js"), "export function fail(m){ throw new Error('FAIL '+m); }\nexport function sleep(s){ globalThis.__K6.slept = (globalThis.__K6.slept || 0) + s; }\n");
        Files.writeString(k6.resolve("http.js"), """
                export const calls = [];
                export default { get(url, params) { calls.push({ url, params }); return globalThis.__K6.respond(url, params); } };
                """);
        Files.writeString(k6.resolve("metrics.js"),
                "export class Counter { constructor(n){ this.n=n; } add(v, tags){ globalThis.__K6.adds.push({ n:this.n, v, tags: tags||{} }); } }\n");
        Files.writeString(k6.resolve("execution.js"), "export default { get scenario(){ return globalThis.__K6.scenario; } };\n");
        Files.writeString(tmp.resolve("edge-plan.mjs"), read("ops/k6/edge-plan.js"));
        Files.writeString(tmp.resolve("edge-cache.mjs"), read("ops/k6/edge-cache.js").replace("'./edge-plan.js'", "'./edge-plan.mjs'"));
    }

    @Test
    @DisplayName("종류 · 기본 비중은 k6 와 모델이 같은 글자 — 한쪽만 바꾸면 잰 값과 모델이 다른 우주를 본다")
    void mixAndClassesAgreeBetweenK6AndModel() throws Exception {
        String js = read("ops/k6/edge-plan.js");
        String py = read("ops/tools/edge-cache-model.py");
        Matcher jm = Pattern.compile("DEFAULT_MIX = '([^']+)'").matcher(js);
        Matcher pm = Pattern.compile("DEFAULT_MIX = '([^']+)'").matcher(py);
        assertThat(jm.find() && pm.find()).isTrue();
        assertThat(pm.group(1)).isEqualTo(jm.group(1));
        List<String> jsClasses = new ArrayList<>();
        Matcher c = Pattern.compile("\\n  ([a-z_0-9]+): '(single|per_category|deep|zipf|uniform)',").matcher(js);
        while (c.find()) {
            jsClasses.add(c.group(1) + "=" + c.group(2));
        }
        assertThat(jsClasses).hasSizeGreaterThan(5);
        for (String kv : jsClasses) {
            String[] p = kv.split("=");
            assertThat(py).as("모델에 같은 종류 · 같은 모양").contains("'" + p[0] + "': '" + p[1] + "'");
        }
    }

    @Test
    @DisplayName("🔴 계획 점검 — 도착률 상한(기본 50 · EDGE_MAX_RATE 로도 100 넘지 못함) · 운영 백업 시간대(02:45 ~ 05:15 UTC)와 겹치면 거절")
    void planRefusesHighRatesAndBackupWindow() throws Exception {
        assumeTrue(has("node", "--version"), "node 가 없다");
        Files.writeString(tmp.resolve("edge-plan.mjs"), read("ops/k6/edge-plan.js"));
        Files.writeString(tmp.resolve("check.mjs"), """
                import * as s from './edge-plan.mjs';
                const at = (h, m) => new Date(Date.UTC(2026, 10, 27, h, m));
                const n = (rates, hold, max, t) => s.planProblems(rates, hold, max, t).length;
                console.log([
                  n([10, 25, 50], 600, undefined, at(12, 0)),   // 0 — 기본 상한 안 [JA] 0 — 既定の上限内
                  n([51], 600, undefined, at(12, 0)),           // 1 — 기본 상한 50 [JA] 1 — 既定の上限 50
                  n([80], 600, 80, at(12, 0)),                  // 0 — 올린 상한 [JA] 0 — 上げた上限
                  n([80], 600, 150, at(12, 0)) > 0,             // true — 100 을 넘는 상한은 거절 [JA] true — 100 を超える上限は拒否
                  n([120], 600, 150, at(12, 0)) > 0,            // true
                  n([10, 25, 50], 600, undefined, at(2, 20)) ,  // 1 — 02:20 + 30분 = 02:50 → 겹침 [JA] 1 — 02:20 + 30 分 = 02:50 → 重なる
                  n([10], 240, undefined, at(2, 40)),           // 0 — 02:40 + 4분 = 02:44 [JA] 0 — 02:40 + 4 分 = 02:44
                  n([10], 360, undefined, at(2, 40)),           // 1 — 02:46
                  n([10], 600, undefined, at(4, 0)),            // 1 — 시간대 안 [JA] 1 — 時間帯の中
                  n([10], 600, undefined, at(5, 15)),           // 0 — 끝난 뒤 [JA] 0 — 終わった後
                  n([10, 25, 50], 3600, undefined, at(23, 0)),  // 0 — 자정을 넘어 02:00 에 끝난다(시간대 전) [JA] 0 — 深夜 0 時を越えて 02:00 に終わる(時間帯の前)
                ].join(' '));
                console.log(s.cacheStatus('HIT'), s.cacheStatus(''), s.cacheStatus('weird'),
                  s.servedFromEdge('hit'), s.servedFromEdge('revalidated'), s.servedFromEdge('expired'));
                """);
        Run r = run(tmp, "node", "check.mjs");
        assertThat(r.code()).as(r.out()).isZero();
        String[] lines = r.out().trim().split("\n");
        assertThat(lines[0]).isEqualTo("0 1 0 true true 1 0 1 1 0 0");
        // revalidated 는 원본이 304 로 답한 것 — 원본에 요청이 갔다(Cloudflare 대시보드의 'Revalidated' 를 적중으로 읽지 않는다)
        // [JA] revalidated は原本が 304 で答えたもの — 原本に要求が行った(Cloudflare ダッシュボードの 'Revalidated' をヒットと読まない)
        assertThat(lines[1]).isEqualTo("hit none other true false false");
    }

    @Test
    @DisplayName("🔴 k6 시나리오를 가짜 k6 로 끝까지 — 앞 WARM 은 세지 않음 · CF-Connecting-IP · probe= 없음 · Accept JSON · 멈춤 임계값 · 요약 → 모델")
    void scriptRunsEndToEndAndFeedsTheModel() throws Exception {
        assumeTrue(has("node", "--version") && has("python3", "--version"), "node · python3 가 없다");
        stageK6();
        Files.writeString(tmp.resolve("run.mjs"), """
                import fs from 'fs';
                globalThis.__ENV = { RATES: '10,25', HOLD: '2m', WARM: '30s', PRODUCTS: '100', PRODUCT_ID_OFFSET: '1000000' };
                const seen = {};
                globalThis.__K6 = { adds: [], scenario: { name: 'r10', startTime: Date.now() - 60000 },
                  respond(url) {
                    const path = url.replace(/^https:\\/\\/[^/]+/, '');
                    // 같은 주소의 두 번째부터 HIT — 상세(긴 꼬리)는 늘 REVALIDATED(원본에 간다)
                    // [JA] 同じアドレスの二回目から HIT — 詳細(ロングテール)は常に REVALIDATED(原本に行く)
                    const st = path.startsWith('/catalog-service/api/product/100') ? 'REVALIDATED' : (seen[path] ? 'HIT' : 'MISS');
                    seen[path] = true;
                    const j = (body) => ({ status: 200, headers: { 'Content-Type': 'application/json', 'Cf-Cache-Status': st }, json: () => body });
                    if (path.startsWith('/catalog-service/api/content/home')) return j({ sections: [{ products: [{ slug: 'a' }, { slug: 'b' }] }] });
                    if (path === '/catalog-service/api/category/categories') return j([{ id: 3 }, { id: 4 }]);
                    if (path.startsWith('/catalog-service/api/search')) return j({ product: { content: [{ slug: 'c' }] } });
                    return j({});
                  } };
                // 운영 백업 시간대(02:45 ~ 05:15 UTC) 점검이 시험을 돌린 시각에 따라 갈리지 않게 '지금' 을 12:00 UTC 로(Date.now 는 그대로)
                // [JA] 本番のバックアップ時間帯(02:45 〜 05:15 UTC)の点検が試験の時刻で変わらないよう「今」を 12:00 UTC に(Date.now はそのまま)
                const RealDate = Date;
                globalThis.Date = class extends RealDate { constructor(...a) { super(...(a.length ? a : [RealDate.UTC(2026, 10, 28, 12, 0)])); } };
                globalThis.Date.now = RealDate.now; globalThis.Date.UTC = RealDate.UTC;
                const m = await import('./edge-cache.mjs');
                const http = await import('k6/http');
                const data = m.setup();
                for (let i = 0; i < 200; i++) m.edge(data);
                // 응답 없음(DNS 실패 — status 0)은 적중률에 넣지 않는다(2026-11-27 본 측정 끝)
                // [JA] 応答なし(DNS 失敗 — status 0)はヒット率に入れない(2026-11-27 本測定の終わり)
                const respond = globalThis.__K6.respond;
                globalThis.__K6.respond = () => ({ status: 0, headers: {}, json: () => null });
                for (let i = 0; i < 30; i++) m.edge(data);
                globalThis.__K6.respond = respond;
                globalThis.__K6.scenario = { name: 'r25', startTime: Date.now() };   // 막 시작 — WARM 안이라 세지 않는다 [JA] 始まったばかり — WARM の中なので数えない
                for (let i = 0; i < 50; i++) m.edge(data);
                const metrics = {};
                for (const a of globalThis.__K6.adds.filter((x) => x.n === 'edge_req')) {
                  const k = `edge_req{rate:${a.tags.rate},cls:${a.tags.cls},cache:${a.tags.cache}}`;
                  metrics[k] = metrics[k] || { values: { count: 0 } };
                  metrics[k].values.count += a.v;
                }
                const origin = globalThis.__K6.adds.filter((x) => x.n === 'edge_origin').length;
                const out = m.handleSummary({ metrics, setup_data: data });
                fs.writeFileSync('edge-cache-summary.json', out['edge-cache-summary.json']);
                const s = JSON.parse(out['edge-cache-summary.json']);
                const sum = (o) => Object.values(o).reduce((a, c) => a + Object.values(c).reduce((x, y) => x + y, 0), 0);
                const tail = s.counts['10'].product_tail || {};
                console.log(JSON.stringify({
                  scenarios: Object.keys(m.options.scenarios),
                  rates: Object.values(m.options.scenarios).map((x) => x.rate),
                  abort: ['edge_blocked', 'edge_rate_limited', 'edge_5xx'].every((k) => m.options.thresholds[k][0].abortOnFail),
                  counted10: sum(s.counts['10']), counted25: s.counts['25'] ? sum(s.counts['25']) : 0,
                  tailRevalidated: tail.revalidated || 0, tailHit: tail.hit || 0, origin,
                  cfIp: http.calls.some((c) => c.params.headers['CF-Connecting-IP'] !== undefined),
                  probe: http.calls.some((c) => c.url.includes('probe=')),
                  accept: http.calls.every((c) => c.params.headers.Accept === 'application/json'),
                  categories: s.categories, hot: s.hot, products: s.products,
                }));
                """);
        Run r = run(tmp, "node", "run.mjs");
        assertThat(r.code()).as(r.out()).isZero();
        String json = r.out().lines().filter(l -> l.startsWith("{")).reduce((a, b) -> b).orElseThrow();
        assertThat(json)
                .contains("\"scenarios\":[\"r10\",\"r25\"]", "\"rates\":[10,25]", "\"abort\":true")
                .contains("\"counted10\":200", "\"counted25\":0")
                .contains("\"tailHit\":0", "\"cfIp\":false", "\"probe\":false", "\"accept\":true")
                .contains("\"categories\":2", "\"hot\":3", "\"products\":100");
        Matcher reval = Pattern.compile("\"tailRevalidated\":(\\d+).*\"origin\":(\\d+)").matcher(json);
        assertThat(reval.find()).isTrue();
        // 긴 꼬리의 revalidated 는 모두 원본에 간 것으로 센다
        // [JA] ロングテールの revalidated はすべて原本に行ったものとして数える
        assertThat(Integer.parseInt(reval.group(2))).isGreaterThanOrEqualTo(Integer.parseInt(reval.group(1))).isPositive();

        Run model = run(tmp, "python3", repoRoot().resolve("ops/tools/edge-cache-model.py").toString(),
                "--measured", "edge-cache-summary.json", "--pops", "1", "--zipf", "1.0");
        assertThat(model.out()).contains("実測値(データセンター 1 か所) vs モデル(P=1)", "product_tail", "判定:");
        assertThat(model.out()).as("요약의 우주(카테고리 2 · 인기 3 · 꼬리 100)로 5,000 을 계산한다")
                .contains("カテゴリ 2 · 人気商品 3 · ロングテール 100 ");
    }

    @Test
    @DisplayName("🔴 BROWSE_MIX origin 비중 = 모델이 계산한 '원본에 남는 catalog 요청' 의 몫(5,000 요청/초 · 데이터센터 3곳) — 종류마다 2%p 안")
    void originPresetMatchesModel() throws Exception {
        // 🐛 2026-11-27 첫 판은 54 : 44 : 2 — 깊은 쪽을 ≈ 370 으로 손으로 잘못 셌다(모델 ≈ 79 · 14%). 손 계산을 모델에 묶는다.
        // [JA] 2026-11-27 の初版は 54 : 44 : 2 — 深い側を ≈ 370 と手で数え間違えた(モデル ≈ 79 · 14%)。手計算をモデルに結び付ける。
        assumeTrue(has("python3", "--version"), "python3 가 없다");
        Files.writeString(tmp.resolve("shares.py"), """
                import importlib.util, sys
                spec = importlib.util.spec_from_file_location('m', sys.argv[1]); m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
                mix = m.parse_mix(m.DEFAULT_MIX); cach = 5000 * 0.9
                miss = {c: cach * w * (1 - m.class_hit(m.CLASSES[c], cach * w, 30, 3, 20, 200, 1.0, 2000000, 50)) for c, w in mix.items()}
                tot = sum(miss.values())
                print(' '.join(f'{c}={100 * v / tot:.1f}' for c, v in miss.items()))
                """);
        Run r = run(tmp, "python3", "-I", "shares.py", repoRoot().resolve("ops/tools/edge-cache-model.py").toString());
        assertThat(r.code()).as(r.out()).isZero();
        java.util.Map<String, Double> model = new java.util.HashMap<>();
        for (String kv : r.out().trim().split(" ")) {
            String[] p = kv.split("=");
            model.put(p[0], Double.parseDouble(p[1]));
        }
        Matcher preset = Pattern.compile("origin: '([^']+)'").matcher(read("ops/k6/browse-mix.js"));
        assertThat(preset.find()).isTrue();
        java.util.Map<String, Double> origin = new java.util.HashMap<>();
        double total = 0;
        for (String kv : preset.group(1).split(",")) {
            String[] p = kv.split(":");
            origin.put(p[0], Double.parseDouble(p[1]));
            total += Double.parseDouble(p[1]);
        }
        // 모델 종류 → browse 의 요청 종류(긴 꼬리 = 범위 전체의 상세, 인기 = 홈 상품)
        // [JA] モデルの種類 → browse の要求の種類(ロングテール = 範囲全体の詳細、人気 = ホームの商品)
        java.util.Map<String, String> as = java.util.Map.of("product_tail", "product_cold", "product_hot", "product",
                "search_deep", "search_deep", "search", "search", "search2", "search2");
        for (java.util.Map.Entry<String, String> e : as.entrySet()) {
            double want = model.getOrDefault(e.getKey(), 0.0);
            double got = 100 * origin.getOrDefault(e.getValue(), 0.0) / total;
            assertThat(got).as(e.getValue() + " — 모델 " + want + "%").isCloseTo(want, org.assertj.core.data.Offset.offset(2.0));
        }
    }

    @Test
    @DisplayName("🔴 모델 — 주소 하나의 적중률 λT/(1+λT) · 데이터센터가 늘면 낮아짐 · 원본이 천장을 넘으면 종료 코드 3")
    void modelMathAndVerdict() throws Exception {
        assumeTrue(has("python3", "--version"), "python3 가 없다");
        Path model = repoRoot().resolve("ops/tools/edge-cache-model.py");
        Files.writeString(tmp.resolve("m.py"), """
                import importlib.util, sys
                spec = importlib.util.spec_from_file_location('m', sys.argv[1]); m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
                print(round(m.hit(1.0, 30), 4))                                    # 30/31
                mix = m.parse_mix('home:1')
                print(round(m.predict(10, mix, 30, 1, 20, 200, 1.0, 1000, 0.0)[0], 4))   # 300/301
                print(round(m.predict(10, mix, 30, 10, 20, 200, 1.0, 1000, 0.0)[0], 4))  # 30/31 — 데이터센터 10곳
                tail = m.parse_mix('product_tail:1')
                print(round(m.predict(5000, tail, 30, 1, 20, 200, 1.0, 2000000, 0.0)[1]))  # 원본 ≈ 5000 / (1 + 0.075)
                print(round(m.predict(100, mix, 30, 1, 20, 200, 1.0, 1000, 0.25)[1], 2))   # 캐시 밖 25 + 75/(1+2250)
                """);
        Run r = run(tmp, "python3", "-I", "m.py", model.toString());
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out().trim().split("\n")).containsExactly("0.9677", "0.9967", "0.9677", "4651", "25.03");

        assertThat(run(tmp, "python3", model.toString()).code()).as("운영 원본 천장 174.6 으로는 5,000 을 받지 못한다").isEqualTo(3);
        assertThat(run(tmp, "python3", model.toString(), "--ceiling", "100000").code()).isZero();
    }
}
