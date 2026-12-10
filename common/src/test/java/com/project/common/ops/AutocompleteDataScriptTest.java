package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/69 — 자동완성 사전 · 상품 설명 · Trie 전용 Redis(docs/105 §15). 가짜 kubectl 로 무엇을 보내는지 본다.
 * [JA] ops/69 — 偽の kubectl で何を送るかを見る。
 */
@DisplayName("ops/69 — 실습 밖 거절 · 사전 트랜잭션(manual 보존) · Redis 비밀번호는 길이만 · 매니페스트가 서로 맞다")
class AutocompleteDataScriptTest {

    @TempDir
    Path tmp;

    private Path calls;
    private Path stdin;

    private record Run(int code, String out) {
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @BeforeEach
    void fakeKubectl() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix") && Files.isExecutable(Path.of("/bin/bash")));
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        calls = tmp.resolve("calls.log");
        stdin = tmp.resolve("stdin.log");
        Files.writeString(calls, "");
        Files.writeString(stdin, "");
        Files.writeString(bin.resolve("kubectl"), String.join("\n",
                "#!/bin/sh",
                "echo \"kubectl $*\" >> '" + calls + "'",
                "case \"$*\" in",
                "    *'get nodes -o name'*) printf '%s\\n' $NODES ;;",
                "    *'get nodes -l'*) echo node/data-node ;;",
                "    *to_regclass*) echo t ;;",
                "    *'exec -i'*psql*) cat >> '" + stdin + "' ;;",
                "    *'apply -f -'*) cat >> '" + stdin + "' ;;",
                "    *'get secret'*) exit 1 ;;",
                "    *'create secret generic'*) f=$(echo \"$*\" | sed -n 's/.*--from-file=password=\\([^ ]*\\).*/\\1/p'); "
                        + "printf 'data:\\n  password: %s\\n' \"$(base64 -w0 < \"$f\")\" ;;",
                "    *'get ns'*) exit 0 ;;",
                // catalog V27 열 점검 — COLS=0 이면 열이 없는 옛 DB
                // [JA] catalog V27 の列点検 — COLS=0 なら列のない古い DB
                "    *\"column_name = 'reading'\"*) echo ${COLS:-1} ;;",
                "    *\"column_name = 'name_ngrams'\"*) echo ${COLS:-1} ;;",
                "    *\"column_name = 'filter_keys'\"*) echo ${COLS:-1} ;;",
                "    *\"IN ('name_ko', 'name_ja')\"*) [ \"${COLS:-1}\" = 0 ] && echo 0 || echo 2 ;;",
                "    *\"IN ('min_price', 'max_price')\"*) [ \"${COLS:-1}\" = 0 ] && echo 0 || echo 2 ;;",
                // names — 내보내기 · 카테고리 · id 범위
                // [JA] names — エクスポート · カテゴリ · id 範囲
                "    *'copy (SELECT product_id, category_id, name'*) printf '10\\t1\\tArbel Co. Lightweight Running Shoes A123\\tArbel Co.\\n"
                        + "11\\t1\\tReal Seed Product #11\\tAcme\\n' ;;",
                "    *\"category_id || '|'\"*) echo '1|fashion' ;;",
                "    *'min(product_id)'*) echo 10 ;;",
                // MAXID 로 묶음 수를 늘린다(NAMES_BATCH_IDS=1 이면 id 10 ~ MAXID 가 묶음 하나씩)
                // [JA] MAXID でバッチ数を増やす(NAMES_BATCH_IDS=1 なら id 10 ~ MAXID が一つずつバッチ)
                "    *'max(product_id)'*) echo ${MAXID:-10} ;;",
                // DB 볼륨 여유 'GB %' — FREE 가 둘이면 첫 번째는 시작 점검, 두 번째부터 묶음 점검(값은 'GB:%')
                // [JA] DB ボリュームの空き『GB %』— FREE が二つなら一つ目は開始時の点検、二つ目からはバッチごとの点検（値は 'GB:%'）
                "    *'df -Pk'*) n=$(cat '" + "%FREECALLS%" + "' 2>/dev/null || echo 0); echo $((n+1)) > '" + "%FREECALLS%" + "'; "
                        + "set -- ${FREE:-50:40}; v=$1; [ \"$n\" -ge 1 ] && [ -n \"$2\" ] && v=$2; echo \"$v\" | tr ':' ' ' ;;",
                "    *'SHOW archive_mode'*) echo ${ARCHIVE:-off} ;;",
                "    *pg_replication_slots*) echo ${SLOTLAG:-0} ;;",
                // 스탠바이 재생 뒤처짐(MB) — 슬롯(받은 위치)과 따로
                // [JA] スタンバイの再生遅れ(MB) — スロット(受信位置)とは別
                "    *pg_stat_replication*) echo ${REPLAYLAG:-0} ;;",
                "    *'IS DISTINCT FROM product.product_filter_keys'*) echo ${MISMATCH:-0} ;;",
                "    *'cardinality(p.filter_keys) = 0'*) echo ${EMPTYSKU:-0} ;;",
                "    *'WITH u AS (UPDATE'*) echo 1 ;;",
                // pricerange — 묶음(WITH r AS …)이 먼저: PRICERANGE_ALL 의 묶음도 'IS DISTINCT FROM (r.lo, r.hi)' 를 가진다
                // [JA] pricerange — 束(WITH r AS …)が先: PRICERANGE_ALL の束も 'IS DISTINCT FROM (r.lo, r.hi)' を持つ
                "    *'WITH r AS'*) echo 1 ;;",
                "    *'IS DISTINCT FROM (r.lo, r.hi)'*) echo ${MISMATCH:-0} ;;",
                "    *'p.min_price IS NULL AND EXISTS'*) echo ${EMPTYSKU:-0} ;;",
                "    *'min_price > max_price'*) echo ${INVERTED:-0} ;;",
                "    *'WITH ids AS'*) echo 3 ;;",
                "    *'WITH off AS'*) echo 3 ;;",
                "    *count*) echo 0 ;;",
                "esac",
                "exit 0") + "\n", StandardCharsets.UTF_8);
        Files.writeString(bin.resolve("kubectl"), Files.readString(bin.resolve("kubectl")).replace("%FREECALLS%", tmp.resolve("free.calls").toString()));
        Files.setPosixFilePermissions(bin.resolve("kubectl"), PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private Run run(String action, Map<String, String> env) throws Exception {
        // env 의 BACKUP_WINDOW_NOW 가 아래 기본값(창 밖)을 덮는다
        // [JA] env の BACKUP_WINDOW_NOW が下のデフォルト値(ウィンドウ外)を上書きする
        ProcessBuilder pb = new ProcessBuilder("bash", repoRoot().resolve("ops/69-autocomplete-data.sh").toString(), action)
                .redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        pb.environment().put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        pb.environment().put("WORK", tmp.resolve("work").toString());
        // 백업 창(02:45 ~ 05:15 UTC) 밖의 시각으로 고정 — 실행 시각에 따라 결과가 갈리지 않게
        // [JA] バックアップウィンドウ(02:45 ~ 05:15 UTC)外の時刻に固定 — 実行時刻で結果が変わらないように
        pb.environment().put("BACKUP_WINDOW_NOW", "1200");
        pb.environment().putAll(env);
        Process p = pb.start();
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("🔴 실습(server-node)이 아니면 ALLOW_PROD=1 없이 DB 에 아무것도 보내지 않는다")
    void refusesOutsideTheLab() throws Exception {
        Run r = run("seed", Map.of("NODES", "node/instance-20260731-2216"));
        assertThat(r.code()).as(r.out()).isNotZero();
        assertThat(r.out()).contains("ALLOW_PROD=1");
        assertThat(Files.readString(stdin)).isEmpty();
    }

    @Test
    @DisplayName("🔴 사전은 한 트랜잭션 — catalog · esci 출처만 지우고 바꾼다(manual 은 그대로), 받은 줄을 COPY 로")
    void seedIsOneTransactionThatKeepsManualRows() throws Exception {
        Path work = Files.createDirectories(tmp.resolve("work"));
        Files.writeString(work.resolve("seed.tsv"), "laptop\ten\t2940\tesci\ntent\ten\t12\tcatalog\n");
        Run r = run("seed", Map.of("NODES", "node/server-node node/data-node"));
        assertThat(r.code()).as(r.out()).isZero();
        String sent = Files.readString(stdin);
        assertThat(sent).startsWith("BEGIN;").contains("COPY s (term, locale, weight, source) FROM STDIN;\nlaptop\ten\t2940\tesci\ntent\ten\t12\tcatalog\n\\.\n")
                // 한국어 · 일본어(이름 별칭과 같은 낱말 — 일본어는 읽기, 가타카나만이면 \N: 서비스가 바꾼다), docs/105 §16
                // [JA] 韓国語 · 日本語(名前の別名と同じ語 — 日本語は読み、カタカナだけなら \N: サービスが変換する)、docs/105 §16
                .contains("COPY s (term, locale, weight, source, reading) FROM STDIN;\n")
                .contains("\n러닝화\tko\t1\tcatalog\t\\N\n")
                .contains("\n軽量ランニングシューズ\tja\t1\tcatalog\tけいりょうらんにんぐしゅーず\n")
                .contains("\nランニングシューズ\tja\t1\tcatalog\t\\N\n")
                .contains("reading = EXCLUDED.reading")
                .contains("WHERE t.source IN ('catalog', 'esci')")
                .contains("WHERE product.autocomplete_term.source <> 'manual'")
                .endsWith("COMMIT;\n");
    }

    @Test
    @DisplayName("🔴 catalog V27 전(reading · name_ko 열 없음)이면 seed · names 는 DB 에 아무것도 보내지 않는다")
    void refusesBeforeV27() throws Exception {
        Path work = Files.createDirectories(tmp.resolve("work"));
        Files.writeString(work.resolve("seed.tsv"), "tent\ten\t12\tcatalog\n");
        Run seed = run("seed", Map.of("NODES", "node/server-node", "COLS", "0"));
        assertThat(seed.code()).as(seed.out()).isNotZero();
        assertThat(seed.out()).contains("V27");
        Run names = run("names", Map.of("NODES", "node/server-node", "COLS", "0", "FORCE", "1"));
        assertThat(names.code()).as(names.out()).isNotZero();
        assertThat(names.out()).contains("V27");
        assertThat(Files.readString(stdin)).isEmpty();
    }

    @Test
    @DisplayName("🔴 names — 모든 살아 있는 상품을 낱말 표로 옮겨 대기 표에 COPY → id 폭마다 바뀐 것만 UPDATE · 읽지 못한 이름은 빼고 · 임시 파일은 지운다")
    void namesTranslatesEveryProductInBatches() throws Exception {
        Run r = run("names", Map.of("NODES", "node/server-node", "FORCE", "1"));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readString(stdin)).isEqualTo("COPY product.name_i18n_stage FROM STDIN;\n"
                + "10\tArbel Co. 경량 러닝화 A123\tArbel Co. 軽量ランニングシューズ A123\n\\.\n");
        String log = Files.readString(calls);
        assertThat(log).as("묶음마다 VACUUM — 죽은 줄 자리를 다음 묶음이 다시 쓴다(2026-12-02 실습 디스크 92%)").contains("VACUUM (PARALLEL 0) product.product");
        // 내보내기(\\copy)는 가짜 kubectl 의 echo 가 \\c 를 끊어 기록에 온전히 남지 않는다 — 위 COPY 내용이 그 결과다
        // [JA] エクスポート(\\copy)は偽の kubectl の echo が \\c で切るため記録に完全には残らない — 上の COPY 内容がその結果だ
        assertThat(log).contains("SET name_ko = s.name_ko, name_ja = s.name_ja")
                .contains("IS DISTINCT FROM s.name_ko OR p.name_ja IS DISTINCT FROM s.name_ja")
                .contains("DROP TABLE product.name_i18n_stage");
        assertThat(tmp.resolve("work/products-all.tsv")).doesNotExist();
        assertThat(tmp.resolve("work/names.tsv")).doesNotExist();
    }

    @Test
    @DisplayName("🔴 names — VACUUM 은 바뀐 묶음 NAMES_VACUUM_EVERY 개마다(기본 5) + 남은 것이 있으면 마지막에 한 번 — 2026-12-03 실습: 묶음마다 47분 → 5개마다 31분")
    void namesVacuumsEveryNChangedBatches() throws Exception {
        // 묶음 일곱(id 10 ~ 16) — 모두 바뀜(가짜 UPDATE 는 1 줄)
        // [JA] バッチ七つ(id 10 ~ 16) — すべて変更あり(偽の UPDATE は 1 行)
        Run byDefault = run("names", Map.of("NODES", "node/server-node", "FORCE", "1", "MAXID", "16", "NAMES_BATCH_IDS", "1"));
        assertThat(byDefault.code()).as(byDefault.out()).isZero();
        assertThat(vacuums()).as("기본 5 — 다섯째 묶음 뒤 · 끝에 남은 둘").isEqualTo(2);

        Files.writeString(calls, "");
        Run every = run("names", Map.of("NODES", "node/server-node", "FORCE", "1", "MAXID", "16", "NAMES_BATCH_IDS", "1", "NAMES_VACUUM_EVERY", "1"));
        assertThat(every.code()).as(every.out()).isZero();
        assertThat(vacuums()).as("1 — 묶음마다, 끝에 덧붙이지 않는다").isEqualTo(7);

        Files.writeString(calls, "");
        Run exact = run("names", Map.of("NODES", "node/server-node", "FORCE", "1", "MAXID", "19", "NAMES_BATCH_IDS", "1"));
        assertThat(exact.code()).as(exact.out()).isZero();
        assertThat(vacuums()).as("열 묶음 · 5 — 둘, 끝에 덧붙이지 않는다").isEqualTo(2);

        Run bad = run("names", Map.of("NODES", "node/server-node", "FORCE", "1", "NAMES_VACUUM_EVERY", "0"));
        assertThat(bad.code()).as(bad.out()).isNotZero();
        assertThat(bad.out()).contains("NAMES_VACUUM_EVERY は 1 以上の整数");
    }

    @Test
    @DisplayName("🔴 ngrams — 빈 칸(name_ngrams IS NULL)만 묶음으로 채우고 VACUUM · 빈 칸 0 이면 검색 스위치 안내, V29 전이면 DB 에 아무것도 바꾸지 않는다")
    void ngramsFillsOnlyEmptyRowsInBatches() throws Exception {
        Run r = run("ngrams", Map.of("NODES", "node/server-node", "MAXID", "12", "NAMES_BATCH_IDS", "1"));
        assertThat(r.code()).as(r.out()).isZero();
        String log = Files.readString(calls);
        assertThat(log).contains("SET name_ngrams = product.product_name_ngrams(name, name_ko, name_ja)")
                .contains("AND name_ngrams IS NULL RETURNING 1");
        assertThat(log).as("묶음 셋(10 · 11 · 12)").contains("BETWEEN 10 AND 10").contains("BETWEEN 12 AND 12").doesNotContain(":lo").doesNotContain(":hi");
        assertThat(vacuums()).as("셋 < 5 — 끝에 한 번").isEqualTo(1);
        assertThat(r.out()).contains("CATALOG_SEARCH_NAME_NGRAMS");

        Files.writeString(calls, "");
        Run before = run("ngrams", Map.of("NODES", "node/server-node", "COLS", "0"));
        assertThat(before.code()).as(before.out()).isNotZero();
        assertThat(before.out()).contains("V29");
        assertThat(Files.readString(calls)).doesNotContain("UPDATE");
    }

    @Test
    @DisplayName("🔴 filterkeys — 빈 칸(filter_keys IS NULL)만 묶음마다 한 문장으로(SKU · 사이즈를 모아 색상 · 사이즈 · 짝 키) · 빈 칸 0 이면 검색 스위치 안내, V31 전이면 DB 에 아무것도 바꾸지 않는다, FILTERKEYS_ALL=1 이면 채운 칸도, 복제 슬롯이 뒤처지면 멈춘다")
    void filterKeysFillsEmptyRowsInBatches() throws Exception {
        Run r = run("filterkeys", Map.of("NODES", "node/server-node", "MAXID", "12", "NAMES_BATCH_IDS", "1"));
        assertThat(r.code()).as(r.out()).isZero();
        String log = Files.readString(calls);
        assertThat(log).contains("'cs:' || lower(c.color) || '|' || lower(z.size)").contains("SET filter_keys = coalesce(k.keys, '{}')")
                .contains("AND p.filter_keys IS NULL RETURNING 1");
        assertThat(log).as("묶음 셋(10 · 11 · 12)").contains("BETWEEN 10 AND 10").contains("BETWEEN 12 AND 12").doesNotContain(":lo").doesNotContain(":hi");
        assertThat(r.out()).contains("CATALOG_SEARCH_FILTER_KEYS");

        Files.writeString(calls, "");
        Run all = run("filterkeys", Map.of("NODES", "node/server-node", "FILTERKEYS_ALL", "1"));
        assertThat(all.code()).as(all.out()).isZero();
        assertThat(Files.readString(calls)).as("모두 다시 — 빈 칸 조건 없음").doesNotContain("filter_keys IS NULL RETURNING");

        // 스탠바이 슬롯이 뒤처지면(운영 max_slot_wal_keep_size 10GB — 넘으면 슬롯이 무효) 묶음을 보내지 않고 멈춘다
        // [JA] スタンバイのスロットが遅れると(本番 max_slot_wal_keep_size 10GB — 超えるとスロットが無効)バッチを送らずに止まる
        Files.writeString(calls, "");
        Run lagging = run("filterkeys", Map.of("NODES", "node/server-node", "SLOTLAG", "5000", "NAMES_SLOT_LAG_WAIT_S", "0"));
        assertThat(lagging.code()).as(lagging.out()).isNotZero();
        assertThat(lagging.out()).contains("レプリケーションスロットが 5000MB 遅れ");
        assertThat(Files.readString(calls)).as("뒤처지면 UPDATE 없음").doesNotContain("UPDATE product.product");

        // 슬롯은 따라오는데(받기) 스탠바이 재생이 밀리면 — 2026-12-09 운영 ngrams: 슬롯 112MB · 재생 36GB — 그것도 멈춘다
        // [JA] スロットは追いついている(受信)のにスタンバイの再生が遅れると — 2026-12-09 本番 ngrams: スロット 112MB · 再生 36GB — それも止まる
        Files.writeString(calls, "");
        Run replaying = run("filterkeys", Map.of("NODES", "node/server-node", "SLOTLAG", "100", "REPLAYLAG", "36000", "NAMES_SLOT_LAG_WAIT_S", "0"));
        assertThat(replaying.code()).as(replaying.out()).isNotZero();
        assertThat(replaying.out()).contains("スタンバイの再生が 36000MB 遅れ").doesNotContain("レプリケーションスロットが 100MB 遅れ");
        assertThat(Files.readString(calls)).as("재생이 밀리면 UPDATE 없음").doesNotContain("UPDATE product.product");

        Files.writeString(calls, "");
        Run before = run("filterkeys", Map.of("NODES", "node/server-node", "COLS", "0"));
        assertThat(before.code()).as(before.out()).isNotZero();
        assertThat(before.out()).contains("V31");
        assertThat(Files.readString(calls)).doesNotContain("UPDATE");
    }

    @Test
    @DisplayName("🔴 details — 스펙 · 문답을 대기 표 둘에 COPY → 묶음마다 한 문장으로 그 표본 상품의 옛 행을 지우고 넣는다(두 벌 없음) · 두 표를 VACUUM · ANALYZE")
    void detailsReplacesSampleProductsRowsInOneStatement() throws Exception {
        Path work = Files.createDirectories(tmp.resolve("work"));
        Files.writeString(work.resolve("details.tsv"), "10\tBrand\tArbel Co.\n10\tMaterial\tMesh\n");
        Files.writeString(work.resolve("qa.tsv"), "10\tWhat is the material of this running shoes?\tIt is Mesh.\n");
        Run r = run("details", Map.of("NODES", "node/server-node"));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(Files.readString(stdin))
                .contains("COPY product.esci_details_stage FROM STDIN;\n10\tBrand\tArbel Co.\n10\tMaterial\tMesh\n\\.\n")
                .contains("COPY product.esci_qa_stage FROM STDIN;\n10\tWhat is the material of this running shoes?\tIt is Mesh.\n\\.\n");
        String log = Files.readString(calls);
        // 한 문장 = 한 트랜잭션: 그 묶음의 표본 상품만 지우고 넣는다
        // 필터 키 트리거(V31 · V32)는 그 문장에서 끈다 — 상세 줄마다 상품을 고쳐 쓰지 않게, 키는 뒤에서 묶음마다 다시 셈
        // [JA] 1 文 = 1 トランザクション: そのバッチの標本商品だけ削除して挿入する
        //      フィルタキーのトリガー(V31 · V32)はその文で切る — 詳細行ごとに商品を書き直さないように、キーは後でバッチごとに再計算
        Matcher m = Pattern.compile("WITH off AS \\(SELECT set_config\\('product.filter_keys_trigger', 'off', true\\) AS v\\),\\s*"
                + "ids AS \\(SELECT DISTINCT product_id FROM product.esci_details_stage, off WHERE product_id BETWEEN 10 AND \\d+\\)"
                + "(?s).*DELETE FROM product.product_details d USING ids.*DELETE FROM product.product_qa q USING ids"
                + ".*INSERT INTO product.product_details \\(product_id, name, value, createdAt, version\\)"
                + ".*INSERT INTO product.product_qa \\(product_id, question, answer, createdAt, version\\)").matcher(log);
        assertThat(m.find()).as(log).isTrue();
        assertThat(log).contains("VACUUM (PARALLEL 0) product.product_details, product.product_qa")
                .contains("ANALYZE product.product_details, product.product_qa")
                .contains("DROP TABLE product.esci_details_stage, product.esci_qa_stage")
                .as("이미 채운 필터 키는 바뀐 상세로 다시 셈").contains("SET filter_keys = product.product_filter_keys(p.product_id)")
                .contains("AND p.filter_keys IS NOT NULL RETURNING 1")
                .doesNotContain(":lo").doesNotContain(":hi");
    }

    private long vacuums() throws Exception {
        return Files.readAllLines(calls).stream().filter(l -> l.contains("VACUUM (PARALLEL 0) product.product")).count();
    }

    @Test
    @DisplayName("🔴 names — DB 볼륨 여유가 모자라면 시작하지 않고(DB 에 아무것도 보내지 않음), 묶음 사이에 모자라면 멈춘다(다시 돌리면 이어서) — 2026-12-02 실습 PostgreSQL 축출")
    void namesGuardsDiskSpace() throws Exception {
        Run low = run("names", Map.of("NODES", "node/server-node", "FORCE", "0", "FREE", "8:40", "NAMES_MIN_FREE_GB", "10"));
        assertThat(low.code()).as(low.out()).isNotZero();
        assertThat(low.out()).contains("DB ボリュームの空き 8G(40%) < 10G");
        // 🐛 2026-12-02 두 번째 축출 — GB 는 넉넉해도 비율이 낮으면(큰 디스크) 시작하지 않는다
        // [JA] 🐛 2026-12-02 二度目の退去 — GB に余裕があっても割合が低ければ（大きいディスク）開始しない
        Run lowPct = run("names", Map.of("NODES", "node/server-node", "FORCE", "0", "FREE", "30:9"));
        assertThat(lowPct.code()).as(lowPct.out()).isNotZero();
        assertThat(lowPct.out()).contains("DB ボリュームの空き 30G(9%)");
        assertThat(Files.readString(stdin)).isEmpty();
        assertThat(Files.readString(calls)).doesNotContain("UPDATE");

        Run window = run("names", Map.of("NODES", "node/server-node", "BACKUP_WINDOW_NOW", "0300"));
        assertThat(window.code()).as(window.out()).isNotZero();
        assertThat(window.out()).contains("バックアップ窓(02:45 ~ 05:15 UTC)");

        Files.deleteIfExists(tmp.resolve("free.calls"));
        Run mid = run("names", Map.of("NODES", "node/server-node", "FREE", "50:40 12:7"));
        assertThat(mid.code()).as(mid.out()).isNotZero();
        assertThat(mid.out()).contains("DB ボリュームの空き 12G(7%) < 6G · 15% — 止まる(id 10 から残り)");
        assertThat(Files.readString(calls)).doesNotContain("WITH u AS (UPDATE");
    }

    @Test
    @DisplayName("🔴 Redis 비밀번호 — 두 네임스페이스에 같은 값, 화면 · 명령줄에는 길이만")
    void redisSecretNeverPrintsThePassword() throws Exception {
        Run r = run("redis-secret", Map.of("NODES", "node/server-node"));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("長さ 40");
        Matcher m = Pattern.compile("password: (\\S+)").matcher(Files.readString(stdin));
        assertThat(m.find()).isTrue();
        String first = m.group(1);
        assertThat(m.find()).as("두 번째 네임스페이스").isTrue();
        assertThat(m.group(1)).isEqualTo(first);
        String plain = new String(java.util.Base64.getDecoder().decode(first), StandardCharsets.UTF_8);
        assertThat(plain).hasSize(40);
        assertThat(r.out()).doesNotContain(plain);
        assertThat(Files.readString(calls)).doesNotContain(plain).contains("-n autocomplete create secret", "-n ecommerce create secret");
    }

    @Test
    @DisplayName("🔴 매니페스트 — 전용 Redis 는 noeviction · 영속화 끔 · 라벨 · 데이터 노드, 서비스 · 정책 · 이름이 서로 맞다")
    void manifestsAgree() throws Exception {
        String infra = Files.readString(repoRoot().resolve("k8s/90-dev-infra.yaml"));
        String block = infra.substring(infra.indexOf("name: autocomplete-redis\n  namespace: autocomplete"));
        block = block.substring(0, block.indexOf("# ── Kafka"));
        assertThat(block).contains("\"--maxmemory-policy\", \"noeviction\"", "\"--save\", \"\"", "\"--appendonly\", \"no\"",
                "labels: { ecommerce.io/infra: autocomplete-redis }", "nodeSelector: { ecommerce.io/data: \"true\" }")
                .doesNotContain("persistentVolumeClaim");
        String svc = Files.readString(repoRoot().resolve("k8s/51-autocomplete-service.yaml"));
        assertThat(svc).contains("value: \"autocomplete-redis.autocomplete.svc.cluster.local\"", "name: autocomplete-redis-auth");
        String netpol = Files.readString(repoRoot().resolve("k8s/95-network-policy.yaml"));
        assertThat(netpol).contains("name: allow-autocomplete-service-only\n  namespace: autocomplete");
        String cfg = Files.readString(repoRoot().resolve("k8s/10-configmap.yaml"));
        assertThat(cfg).contains("/api/internal/autocomplete/terms=autocomplete-service").contains("AUTOCOMPLETE_ES_ENABLED: \"false\"");
        // 앱의 기본 Redis 포트(로컬 개발)와 클러스터 포트가 다를 수 있다 — 클러스터는 매니페스트가 정한다
        // [JA] アプリの既定 Redis ポート(ローカル開発)とクラスターのポートは違いうる — クラスターはマニフェストが決める
        assertThat(svc).contains("name: AUTOCOMPLETE_REDIS_PORT\n              value: \"6379\"");
        Map<String, String> none = new HashMap<>();
        assertThat(none).isEmpty();
    }

    @Test
    @DisplayName("🔴 filterkeys 의 완료 판정 — NULL 0 만으로는 성공이 아니다: SKU 가 있는데 빈 배열 · 무작위 표본이 키 함수와 다르면 실패(조용한 0건을 막는다), filterkeys-check 는 읽기만")
    void filterKeysVerifiesNotOnlyNull() throws Exception {
        Run empty = run("filterkeys", Map.of("NODES", "node/server-node", "EMPTYSKU", "7"));
        assertThat(empty.code()).as(empty.out()).isNotZero();
        assertThat(empty.out()).contains("SKU があるのに空配列 7").contains("FILTERKEYS_ALL=1").doesNotContain("フィルタキー正常");

        Run differ = run("filterkeys", Map.of("NODES", "node/server-node", "MISMATCH", "3"));
        assertThat(differ.code()).as(differ.out()).isNotZero();
        assertThat(differ.out()).contains("キー関数と不一致 3");

        Files.writeString(calls, "");
        Run check = run("filterkeys-check", Map.of("NODES", "node/server-node"));
        assertThat(check.code()).as(check.out()).isZero();
        assertThat(check.out()).contains("フィルタキー正常");
        assertThat(Files.readString(calls)).as("읽기만").doesNotContain("UPDATE").doesNotContain("VACUUM");
        assertThat(run("filterkeys-check", Map.of("NODES", "node/instance-oci")).code()).as("운영은 ALLOW_PROD=1").isNotZero();
    }

    /**
     * 가격 범위(catalog V34 — 좁은 가격 띠를 두 칸으로 먼저 좁힘, docs/85 §8-1)를 채우는 묶음 · 완료 판정. 빈 칸이 남은 채 스위치를 켜면 그 상품이
     * 가격 필터에서 조용히 빠진다 — 가격 있는 사이즈가 있는데 빈 칸 · 최저 > 최고 · 무작위 표본이 셈과 다르면 실패.
     * [JA] 価格範囲(V34)を埋める束 · 完了判定。NULL が残ったまま有効にすると商品が価格フィルターから黙って漏れる。
     */
    @Test
    @DisplayName("🔴 pricerange — 빈 칸(min_price IS NULL)만 묶음마다 한 문장(product.shown_price 의 최저 · 최고) · 판정은 빈 칸 · 최저 > 최고 · 표본이 셈과 다름 셋, V34 전 · 운영은 바꾸지 않는다, PRICERANGE_ALL=1 이면 다른 값도")
    void priceRangeFillsEmptyRowsAndVerifies() throws Exception {
        Run r = run("pricerange", Map.of("NODES", "node/server-node", "MAXID", "12", "NAMES_BATCH_IDS", "1"));
        assertThat(r.code()).as(r.out()).isZero();
        String log = Files.readString(calls);
        assertThat(log).contains("min(product.shown_price(z.price, s.discount))").contains("max(product.shown_price(z.price, s.discount))")
                .contains("SET min_price = r.lo, max_price = r.hi").contains("AND p.min_price IS NULL RETURNING 1");
        assertThat(log).as("묶음 셋(10 · 11 · 12)").contains("BETWEEN 10 AND 10").contains("BETWEEN 12 AND 12").doesNotContain(":lo").doesNotContain(":hi");
        assertThat(r.out()).contains("価格範囲は正しい").contains("CATALOG_SEARCH_PRICE_RANGE");

        Files.writeString(calls, "");
        Run all = run("pricerange", Map.of("NODES", "node/server-node", "PRICERANGE_ALL", "1"));
        assertThat(all.code()).as(all.out()).isZero();
        assertThat(Files.readString(calls)).as("모두 다시 — 다른 값만").doesNotContain("min_price IS NULL RETURNING")
                .contains("IS DISTINCT FROM (r.lo, r.hi) RETURNING 1");

        for (String[] fault : new String[][] { { "EMPTYSKU", "価格があるのに空欄 4" }, { "INVERTED", "最低 > 最高 4" }, { "MISMATCH", "計算と違う 4" } }) {
            Run bad = run("pricerange", Map.of("NODES", "node/server-node", fault[0], "4"));
            assertThat(bad.code()).as(bad.out()).isNotZero();
            assertThat(bad.out()).contains(fault[1]).doesNotContain("価格範囲は正しい");
        }

        Files.writeString(calls, "");
        Run before = run("pricerange", Map.of("NODES", "node/server-node", "COLS", "0"));
        assertThat(before.code()).as(before.out()).isNotZero();
        assertThat(before.out()).contains("V34");
        assertThat(Files.readString(calls)).doesNotContain("UPDATE");

        Files.writeString(calls, "");
        Run check = run("pricerange-check", Map.of("NODES", "node/server-node"));
        assertThat(check.code()).as(check.out()).isZero();
        assertThat(Files.readString(calls)).as("읽기만").doesNotContain("UPDATE").doesNotContain("VACUUM");
        assertThat(run("pricerange", Map.of("NODES", "node/instance-oci")).code()).as("운영은 ALLOW_PROD=1").isNotZero();
    }
}
