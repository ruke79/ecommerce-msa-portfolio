package com.project.common.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B-125 결제 복식부기 원장(docs/127) — 쌓기만 · 한 패키지에서만 · 돈이 움직이는 곳은 모두 분개한다.
 *
 * <p>원장의 값은 "언제 얼마가 어느 계정에서 어디로" 의 이력이다. 다른 코드가 표를 직접 쓰거나 고치면 균형 · 멱등을 지키는 한 곳
 * ({@code OrderLedger})을 건너뛰고, 돈 경로를 새로 만들며 분개를 빠뜨리면 대사(P2)가 어긋난다. DB 트리거(V31)가 고치기 · 지우기 ·
 * 불균형을 막지만, 그 트리거를 나중 마이그레이션이 지우는 것도 여기서 본다.
 *
 * <p>[JA] 元帳は積むだけ · ledger パッケージからだけ書く · お金が動く所はすべて仕訳する。後のマイグレーションがトリガーを外すことも見る。
 */
class LedgerGuardTest {

    private static final String LEDGER_PKG = "order-service/src/main/java/com/project/order_service/ledger/";
    private static final Pattern LEDGER_TABLE = Pattern.compile("(?i)\\bledger_(transaction|entry|account)\\b");
    private static final Pattern MUTATION = Pattern.compile(
            "(?i)\\b(UPDATE\\s+(orders\\.)?ledger_|DELETE\\s+FROM\\s+(orders\\.)?ledger_|TRUNCATE\\s+(TABLE\\s+)?(orders\\.)?ledger_"
                    + "|DROP\\s+TRIGGER\\s+\\w*ledger|DROP\\s+FUNCTION\\s+(orders\\.)?ledger_|DISABLE\\s+TRIGGER)");
    private static final Pattern MIGRATION_VERSION = Pattern.compile("^V(\\d+)__.*\\.sql$");

    /** 돈이 움직이는 메서드 → 그 안에서 불러야 하는 원장 호출(docs/127 §4-2 E1 ~ E7). 새 돈 경로를 만들면 여기에 더한다. */
    // [JA] お金が動くメソッド → その中で呼ぶべき元帳の呼び出し。新しいお金の経路を作ったらここに足す。
    private static final Map<String, List<String>> CALL_SITES = Map.of(
            "order-service/src/main/java/com/project/order_service/service/OrderDataService.java", List.of(
                    "void recordVerifiedPayment(=ledger.paid(order)",     // E1 · E2' 카드 · PG · 가상계좌 [JA] カード · PG · 仮想口座
                    "Order refundOrder(=ledger.refunded(order, refund)",  // E4 · E5 · E7
                    "ExternalRefund recordExternalRefund(=ledger.refunded(order, refund)", // E6
                    "Order confirmDeposit(=ledger.paid(order)"),          // E2 무통장 입금 [JA] 銀行振込
            "order-service/src/main/java/com/project/order_service/service/OrderStatusChanger.java", List.of(
                    "boolean change(=ledger.delivered(order)"));                  // E3 매출 인식 [JA] 売上認識

    @Test
    @DisplayName("B-125 ledger_ 표를 쓰는 코드는 order-service ledger 패키지 안뿐이다")
    void onlyLedgerPackageTouchesLedgerTables() throws IOException {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(repoRoot())) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> p.toString().contains("/src/main/java/"))
                    .filter(p -> notCopy(repoRoot().relativize(p)))::iterator) {
                String rel = rel(file);
                if (rel.startsWith(LEDGER_PKG)) {
                    continue;
                }
                if (LEDGER_TABLE.matcher(Files.readString(file)).find()) {
                    offenders.add(rel);
                }
            }
        }
        assertThat(offenders).as("원장은 OrderLedger 로만 쓴다(docs/127 §6)").isEmpty();
    }

    @Test
    @DisplayName("B-125 ledger 패키지 · V31 뒤 마이그레이션에 원장을 고치 · 지우는 질의나 트리거 끄기가 없다")
    void ledgerIsAppendOnly() throws IOException {
        List<String> offenders = new ArrayList<>();
        Path pkg = repoRoot().resolve(LEDGER_PKG);
        assertThat(pkg).isDirectory();
        try (Stream<Path> files = Files.walk(pkg)) {
            for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                scan(file, offenders);
            }
        }
        Path migrations = repoRoot().resolve("order-service/src/main/resources/db/migration");
        try (Stream<Path> files = Files.list(migrations)) {
            for (Path file : (Iterable<Path>) files::iterator) {
                Matcher m = MIGRATION_VERSION.matcher(file.getFileName().toString());
                if (m.matches() && Integer.parseInt(m.group(1)) > 31) {
                    scan(file, offenders);
                }
            }
        }
        assertThat(offenders).as("틀린 분개는 반대 분개(REVERSAL)로 바로잡는다 — 고치기 · 지우기 금지(docs/127 §2)").isEmpty();
    }

    @Test
    @DisplayName("B-125 V31 이 쌓기만 · 균형 트리거를 둔다 · OrderLedger 는 부르는 쪽 트랜잭션을 요구한다(MANDATORY)")
    void triggersAndMandatoryTransaction() throws IOException {
        String v31 = Files.readString(repoRoot().resolve("order-service/src/main/resources/db/migration/V31__ledger.sql"));
        assertThat(v31)
                .contains("BEFORE UPDATE OR DELETE ON orders.ledger_transaction")
                .contains("BEFORE UPDATE OR DELETE ON orders.ledger_entry")
                .contains("DEFERRABLE INITIALLY DEFERRED")
                .contains("debit <> credit");
        String ledger = Files.readString(repoRoot().resolve(LEDGER_PKG + "OrderLedger.java"));
        assertThat(ledger).contains("@Transactional(propagation = Propagation.MANDATORY)");
    }

    @Test
    @DisplayName("B-125 돈이 움직이는 메서드(결제 확인 · 무통장 입금 · 환불 · 외부 환불 · 배송 완료)는 원장을 부른다")
    void moneyPathsPostToLedger() throws IOException {
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : CALL_SITES.entrySet()) {
            String src = Files.readString(repoRoot().resolve(e.getKey()));
            for (String site : e.getValue()) {
                String[] parts = site.split("=", 2);
                String body = methodBody(src, parts[0]);
                if (body == null) {
                    missing.add(e.getKey() + ": 메서드 없음 " + parts[0]);
                } else if (!body.contains(parts[1])) {
                    missing.add(e.getKey() + ": " + parts[0] + " 에 " + parts[1] + " 없음");
                }
            }
        }
        assertThat(missing).as("돈 경로가 원장을 빠뜨렸다(docs/127 §4-2) — 이름이 바뀌었으면 CALL_SITES 를 고친다").isEmpty();
    }

    /** 시그니처 조각이 나온 곳부터 짝이 맞는 첫 중괄호 블록. 같은 이름의 겹쳐 쓰기(refundOrder)는 모두 이어 붙인다. */
    // [JA] シグネチャの断片から対応する最初の波括弧ブロック。同名のオーバーロード(refundOrder)はすべてつなげる。
    private static String methodBody(String src, String signature) {
        StringBuilder out = new StringBuilder();
        int from = 0;
        while (true) {
            int at = src.indexOf(signature, from);
            if (at < 0) {
                break;
            }
            int open = src.indexOf('{', at);
            int semi = src.indexOf(';', at);
            if (open < 0 || (semi >= 0 && semi < open)) { // 호출 · 선언만 [JA] 呼び出し · 宣言だけ
                from = at + signature.length();
                continue;
            }
            int depth = 0;
            int i = open;
            for (; i < src.length(); i++) {
                char c = src.charAt(i);
                if (c == '{') {
                    depth++;
                } else if (c == '}' && --depth == 0) {
                    break;
                }
            }
            out.append(src, open, Math.min(i + 1, src.length())).append('\n');
            from = i;
        }
        return out.length() == 0 ? null : out.toString();
    }

    private static void scan(Path file, List<String> offenders) throws IOException {
        int n = 0;
        for (String line : Files.readAllLines(file)) {
            n++;
            String code = line.strip();
            if (code.startsWith("--") || code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) {
                continue;
            }
            if (MUTATION.matcher(code).find()) {
                offenders.add(rel(file) + ":" + n);
            }
        }
    }

    private static String rel(Path file) {
        return repoRoot().relativize(file).toString().replace('\\', '/');
    }

    private static boolean notCopy(Path relative) {
        String s = "/" + relative.toString().replace('\\', '/');
        return !s.contains("/build/") && !s.contains("/bin/") && !s.contains("/.");
    }

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }
}
