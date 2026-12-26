package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 트랜잭셔널 프로듀서의 {@code transactional.id} 규칙을 지킨다(docs/38 §1.17).
 *
 * <p>{@code transactional.id} 는 "이 프로듀서의 다음 화신"을 식별하는 값이라 <b>재시작 사이에 같아야</b>
 * 펜싱이 된다. 기동마다 {@code UUID.randomUUID()} 를 넣으면 컴파일도 기동도 멀쩡하고 트랜잭션도
 * 되지만, 좀비 프로듀서는 영원히 펜싱되지 않고 브로커에는 다시는 안 쓰일 트랜잭션 상태가 쌓인다 —
 * 즉 <b>설정이 걸려 있다고 믿지만 그 설정이 주는 보장은 없는</b> 상태다. 반대로 접두사가 같은
 * id 를 두 팩토리(또는 두 서비스)가 쓰면 서로를 펜싱해 'ProducerFencedException' 이 난다.
 *
 * <p>[JA] トランザクショナルプロデューサーの {@code transactional.id} のルールを守る(docs/38 §1.17)。
 * {@code transactional.id} は「このプロデューサーの次の化身」を識別する値なので、<b>再起動の間で同じでなければ</b>フェンシングにならない。
 * 起動のたびに {@code UUID.randomUUID()} を入れると、コンパイルも起動も正常でトランザクションも動くが、ゾンビプロデューサーは永遠にフェンシングされず、
 * ブローカーには二度と使われないトランザクション状態が溜まる — つまり<b>設定がかかっていると信じているが、その設定が与える保証はない</b>状態だ。
 * 逆に接頭辞が同じ id を 2 つのファクトリー(または 2 つのサービス)が使うと、互いをフェンシングして 'ProducerFencedException' が出る。
 */
@DisplayName("Kafka 가드레일 · transactional.id 는 안정적이고 유일해야 한다")
class KafkaTransactionGuardrailTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static final Pattern STABLE_ID = Pattern.compile("KafkaTransactionalIds\\s*\\.\\s*stable\\s*\\(\\s*\"([^\"]+)\"\\s*\\)");

    @Test
    @DisplayName("TRANSACTIONAL_ID_CONFIG 는 KafkaTransactionalIds.stable(접두사) 로만 넣고, 접두사는 저장소 전체에서 유일하다")
    void transactionalIdsAreStableAndUnique() throws IOException {
        List<String> offenders = new ArrayList<>();
        Map<String, String> prefixOwners = new HashMap<>();

        try (Stream<Path> paths = Files.walk(repoRoot())) {
            List<Path> sources = paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    .filter(p -> !RepoCopies.isCopy(repoRoot(), p))
                    .toList();

            for (Path p : sources) {
                String rel = repoRoot().relativize(p).toString();
                List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i).strip();
                    if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) {
                        continue;
                    }
                    if (!line.contains("TRANSACTIONAL_ID_CONFIG")) {
                        continue;
                    }
                    // 설정을 **빼는** 줄은 규칙 밖이다(트랜잭션을 쓰지 않겠다는 뜻).
                    // [JA] 設定を**外す**行はルールの対象外だ(トランザクションを使わないという意味)。
                    if (line.contains(".remove(")) {
                        continue;
                    }
                    if (line.contains("UUID")) {
                        offenders.add(rel + ":" + (i + 1) + " → 기동마다 다른 id (UUID) — 펜싱이 되지 않는다");
                        continue;
                    }
                    Matcher m = STABLE_ID.matcher(line);
                    if (!m.find()) {
                        offenders.add(rel + ":" + (i + 1) + " → KafkaTransactionalIds.stable(\"<유일 접두사>\") 로 넣을 것");
                        continue;
                    }
                    String prefix = m.group(1);
                    String owner = prefixOwners.putIfAbsent(prefix, rel + ":" + (i + 1));
                    if (owner != null) {
                        offenders.add(rel + ":" + (i + 1) + " → 접두사 '" + prefix + "' 이 " + owner
                                + " 와 같다 — 두 프로듀서가 서로를 펜싱한다");
                    }
                }
            }
        }

        assertThat(offenders)
                .as("transactional.id 는 재시작 사이에 같아야 펜싱이 되고, 프로듀서마다 달라야 서로를 펜싱하지 않는다")
                .isEmpty();
        // 규칙이 실제로 무언가를 검사하고 있는지 — 트랜잭셔널 프로듀서가 하나도 없으면 이 테스트는 공허하다.
        // [JA] ルールが実際に何かを検査しているか — トランザクショナルプロデューサーが一つもなければこのテストは空虚だ。
        assertThat(prefixOwners).as("order-service 의 사가 보상 프로듀서 넷").hasSizeGreaterThanOrEqualTo(4);
    }

    // ── 아웃박스 릴레이의 발행기 — 트랜잭션 프로듀서는 먼저 커밋한다(docs/37 §2.2.1) ───────────────────────
    //
    // 릴레이는 발송 뒤 같은 DB 트랜잭션에 COMPLETED 를 적는다. 트랜잭션 프로듀서가 그 DB 트랜잭션에 붙으면(TransactionalSends.run ·
    // 템플릿에 직접 send) Kafka 커밋이 DB 커밋 뒤라, 그 커밋이 실패할 때 메시지는 버려지고 아웃박스는 끝난 것으로 남는다.
    // 실제 Kafka 로는 order-service KafkaTransactionRollbackTest(컨테이너) — 그 시험은 지금 있는 발행기만 본다. 새 발행기는 여기서 잡는다.
    // [JA] アウトボックスリレーのパブリッシャー — トランザクショナルプロデューサーは先にコミットする。DB トランザクションに乗ると
    // Kafka のコミットが DB コミットの後になり、失敗時にメッセージだけが消える。新しいパブリッシャーはここで捕まえる。

    private static final Pattern CONFIG_METHOD = Pattern.compile("Map\\s*<\\s*String\\s*,\\s*Object\\s*>\\s+(\\w+)\\s*\\(\\s*\\)\\s*\\{");
    private static final Pattern FACTORY = Pattern.compile(
            "ProducerFactory\\s*<\\s*[\\w.]+\\s*,\\s*([\\w.]+)\\s*>\\s+\\w+\\s*\\(\\s*\\)\\s*\\{[^}]*?new\\s+DefaultKafkaProducerFactory\\s*<[^>]*>\\s*\\(\\s*(\\w+)\\s*\\(\\s*\\)");
    private static final Pattern OUTBOX_PARAMETER = Pattern.compile("[(,]\\s*(?:final\\s+)?\\w*OutboxEvent\\s+\\w+\\s*[,)]");
    private static final Pattern TEMPLATE_FIELD = Pattern.compile("KafkaTemplate\\s*<\\s*[\\w.]+\\s*,\\s*([\\w.]+)\\s*>\\s+(\\w+)\\s*;");
    private static final Pattern JOINING_RUN = Pattern.compile("TransactionalSends\\s*\\.\\s*run\\s*\\(");
    private static final Pattern COMMITTED_RUN = Pattern.compile("TransactionalSends\\s*\\.\\s*runCommitted\\s*\\(");

    private static String withoutComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
    }

    private static String simpleName(String type) {
        return type.substring(type.lastIndexOf('.') + 1);
    }

    /** 설정 클래스 하나에서 트랜잭션 프로듀서 팩토리의 값 타입(단순 이름)을 모은다. */
    // [JA] 設定クラス 1 つからトランザクショナルプロデューサーファクトリーの値型(単純名)を集める。
    static java.util.Set<String> transactionalValueTypes(String configSource) {
        String code = withoutComments(configSource);
        java.util.Set<String> transactionalConfigs = new java.util.HashSet<>();
        Matcher method = CONFIG_METHOD.matcher(code);
        List<int[]> starts = new ArrayList<>();
        List<String> names = new ArrayList<>();
        while (method.find()) {
            starts.add(new int[] { method.end() });
            names.add(method.group(1));
        }
        for (int i = 0; i < names.size(); i++) {
            int from = starts.get(i)[0];
            int to = code.indexOf("@Bean", from);
            String body = code.substring(from, to < 0 ? code.length() : to);
            if (body.contains("TRANSACTIONAL_ID_CONFIG") && !body.contains(".remove(")) {
                transactionalConfigs.add(names.get(i));
            }
        }
        java.util.Set<String> types = new java.util.HashSet<>();
        Matcher factory = FACTORY.matcher(code);
        while (factory.find()) {
            if (transactionalConfigs.contains(factory.group(2))) {
                types.add(simpleName(factory.group(1)));
            }
        }
        return types;
    }

    /** 릴레이 발행기(아웃박스 행을 받는 메서드가 있는 클래스) 하나의 위반. 릴레이 발행기가 아니면 null, 트랜잭션 템플릿이 없으면 빈 목록. */
    // [JA] リレーパブリッシャー(アウトボックス行を受け取るメソッドを持つクラス)1 つの違反。リレーでなければ null。
    static List<String> relayViolations(String publisherSource, java.util.Set<String> transactionalTypes) {
        String code = withoutComments(publisherSource);
        if (!OUTBOX_PARAMETER.matcher(code).find()) {
            return null;
        }
        List<String> violations = new ArrayList<>();
        if (JOINING_RUN.matcher(code).find()) {
            violations.add("TransactionalSends.run 은 릴레이의 DB 트랜잭션에 붙는다 — runCommitted 로");
        }
        Matcher field = TEMPLATE_FIELD.matcher(code);
        boolean transactional = false;
        while (field.find()) {
            if (!transactionalTypes.contains(simpleName(field.group(1)))) {
                continue;
            }
            transactional = true;
            if (Pattern.compile("\\b" + field.group(2) + "\\s*\\.\\s*send\\w*\\s*\\(").matcher(code).find()) {
                violations.add("트랜잭션 템플릿 '" + field.group(2) + "' 에 직접 send — DB 트랜잭션에 붙는다, runCommitted 로");
            }
            if (!COMMITTED_RUN.matcher(code).find()) {
                violations.add("트랜잭션 템플릿 '" + field.group(2) + "' 을 쓰는데 TransactionalSends.runCommitted 가 없다");
            }
        }
        return transactional || !violations.isEmpty() ? violations : List.of();
    }

    @Test
    @DisplayName("아웃박스 릴레이의 발행기는 트랜잭션 프로듀서를 runCommitted 로만 쓴다 — DB 트랜잭션에 붙이지 않는다")
    void relayPublishersCommitBeforeTheOutboxIsMarked() throws IOException {
        Map<String, java.util.Set<String>> typesByModule = new HashMap<>();
        Map<String, String> candidates = new HashMap<>();
        try (Stream<Path> paths = Files.walk(repoRoot())) {
            List<Path> sources = paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    .filter(p -> !RepoCopies.isCopy(repoRoot(), p))
                    .toList();
            for (Path p : sources) {
                String rel = repoRoot().relativize(p).toString().replace('\\', '/');
                String source = Files.readString(p, StandardCharsets.UTF_8);
                String module = rel.substring(0, rel.indexOf('/'));
                if (source.contains("TRANSACTIONAL_ID_CONFIG")) {
                    typesByModule.computeIfAbsent(module, k -> new java.util.HashSet<>()).addAll(transactionalValueTypes(source));
                }
                if (source.contains("OutboxEvent") && (source.contains("KafkaTemplate") || source.contains("TransactionalSends"))) {
                    candidates.put(rel, source);
                }
            }
        }

        List<String> offenders = new ArrayList<>();
        int guarded = 0;
        for (Map.Entry<String, String> candidate : candidates.entrySet()) {
            String module = candidate.getKey().substring(0, candidate.getKey().indexOf('/'));
            List<String> violations = relayViolations(candidate.getValue(), typesByModule.getOrDefault(module, java.util.Set.of()));
            if (violations == null) {
                continue;
            }
            if (COMMITTED_RUN.matcher(withoutComments(candidate.getValue())).find()) {
                guarded++;
            }
            violations.forEach(v -> offenders.add(candidate.getKey() + " → " + v));
        }

        assertThat(offenders)
                .as("릴레이는 발송 뒤 같은 DB 트랜잭션에 COMPLETED 를 적는다 — Kafka 커밋이 그 뒤면 실패할 때 메시지만 사라진다(docs/37 §2.2.1)")
                .isEmpty();
        // 공허하지 않은지 — 트랜잭션 팩토리의 값 타입을 읽어 냈고, 그것을 쓰는 릴레이 발행기를 찾았다.
        // [JA] 空虚でないか — トランザクショナルファクトリーの値型を読み取り、それを使うリレーパブリッシャーを見つけた。
        assertThat(typesByModule.getOrDefault("order-service", java.util.Set.of()))
                .contains("ProductUpdateRequest", "CartEmptyRequest", "CouponRollbackRequest", "CartRollbackRequest");
        assertThat(guarded).as("product-update · cart-empty 릴레이 발행기").isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("가드 자체 — 붙는 run · 직접 send · runCommitted 없음을 잡고, 트랜잭션이 아닌 템플릿과 사가 발행기는 지나간다")
    void relayGuardCatchesEachShape() {
        java.util.Set<String> tx = java.util.Set.of("StockRequest");
        String head = "class P { private final KafkaTemplate<String, StockRequest> template; ";
        String relay = "boolean publish(PaymentOutboxEvent event, BiConsumer<A, B> callback) { ";

        assertThat(relayViolations(head + relay + "TransactionalSends.runCommitted(template, ops -> ops.send(T, k, v)); } }", tx)).isEmpty();
        assertThat(relayViolations(head + relay + "TransactionalSends\n .run(template, ops -> ops.send(T, k, v)); } }", tx))
                .anyMatch(v -> v.contains("TransactionalSends.run 은"));
        assertThat(relayViolations(head + relay + "template.send(T, k, v); } }", tx))
                .anyMatch(v -> v.contains("직접 send")).anyMatch(v -> v.contains("runCommitted 가 없다"));
        assertThat(relayViolations(head + relay + "TransactionalSends.runCommitted(template, o -> o.send(T, k, v)); template.send(T, k, v); } }", tx))
                .anyMatch(v -> v.contains("직접 send"));
        // 주석 속의 runCommitted 는 세지 않는다
        // [JA] コメント内の runCommitted は数えない
        assertThat(relayViolations(head + relay + "/* TransactionalSends.runCommitted( */ template.send(T, k, v); } }", tx))
                .anyMatch(v -> v.contains("runCommitted 가 없다"));
        // 주석 속의 run 은 위반이 아니다
        // [JA] コメント内の run は違反ではない
        assertThat(relayViolations(head + relay
                + "// 예전: TransactionalSends.run(template, ...)\n TransactionalSends.runCommitted(template, o -> o.send(T, k, v)); } }", tx)).isEmpty();
        // 트랜잭션이 아닌 템플릿의 릴레이 발행기 — 직접 send 가 맞다
        // [JA] トランザクショナルでないテンプレートのリレーパブリッシャー — 直接 send でよい
        assertThat(relayViolations("class P { private final KafkaTemplate<String, PlainRequest> template; " + relay
                + "template.send(T, k, v); } }", tx)).isEmpty();
        // 아웃박스 행을 받지 않는 사가 보상 발행기 — DB 트랜잭션에 붙는 것이 맞다(대상 밖)
        // [JA] アウトボックス行を受け取らない Saga 補償パブリッシャー — DB トランザクションに乗るのが正しい(対象外)
        assertThat(relayViolations(head + "void publish(StockRequest message) { TransactionalSends.run(template, o -> o.send(T, k, message)); } }", tx))
                .isNull();
        assertThat(transactionalValueTypes("""
                @Bean public Map<String, Object> plain() { return b().put(ACKS_CONFIG, "all").build(); }
                @Bean public ProducerFactory<String, PlainRequest> plainFactory() { return new DefaultKafkaProducerFactory<>(plain(), a, b); }
                @Bean public Map<String, Object> stock() {
                    // 설명
                    return b().put(ProducerConfig.TRANSACTIONAL_ID_CONFIG, KafkaTransactionalIds.stable("x")).build(); }
                @Bean public ProducerFactory<String, com.x.StockRequest> stockFactory() {
                    return new DefaultKafkaProducerFactory<>(stock(), a, b); }
                """)).containsExactly("StockRequest");
    }
}
