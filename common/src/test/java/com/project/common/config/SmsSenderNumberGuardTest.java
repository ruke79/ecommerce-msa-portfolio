package com.project.common.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SMS 발신번호(SMS_FROM)는 Secret 에서만 — 매니페스트에 값으로 적지 않는다(docs/24 §9-1, 2026-12-17).
 * 발신번호는 실제 전화번호다. k8s/ · k8s-overlays/ 는 공개 포트폴리오로 옮겨지고, 한 번 커밋하면 이력에 남는다.
 * [JA] SMS 送信元番号(SMS_FROM)は Secret からのみ — マニフェストに値として書かない。実在の電話番号で、マニフェストは公開ポートフォリオへ移される。
 */
@DisplayName("SMS 발송 설정 — 발신번호는 Secret 참조만 · 실제 발송은 운영 오버레이만 (docs/24 §9-1)")
class SmsSenderNumberGuardTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /** 평문 Secret(20-secret.yaml*)은 gitignore 대상이라 뺀다 — 예시 · 암호문은 값이 비었거나 ENC[…] 다. */
    // [JA] 平文の Secret(20-secret.yaml*)は gitignore 対象なので除く — 例と暗号文は値が空か ENC[…]。
    private static List<Path> manifests() {
        List<Path> out = new ArrayList<>();
        for (String dir : new String[]{"k8s", "k8s-overlays"}) {
            Path d = repoRoot().resolve(dir);
            if (!Files.isDirectory(d)) continue;
            try (Stream<Path> s = Files.walk(d)) {
                s.filter(p -> p.toString().matches(".*\\.ya?ml$"))
                        .filter(p -> !p.getFileName().toString().startsWith("20-secret"))
                        .forEach(out::add);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return out;
    }

    @Test
    @DisplayName("🔴 SMS_FROM 환경 변수는 모두 secretKeyRef(key SMS_FROM) — value 로 적지 않는다")
    void senderNumberComesFromSecretOnly() throws IOException {
        List<String> found = new ArrayList<>();
        List<String> bad = new ArrayList<>();
        for (Path p : manifests()) {
            List<String> lines = Files.readAllLines(p);
            for (int i = 0; i < lines.size(); i++) {
                if (!lines.get(i).matches("\\s*-\\s*name:\\s*\"?SMS_FROM\"?\\s*$")) continue;
                String where = repoRoot().relativize(p) + ":" + (i + 1);
                found.add(where);
                // 바로 다음의 주석 아닌 두 줄 — valueFrom: 과 secretKeyRef(key: SMS_FROM)
                // [JA] 直後のコメントでない二行 — valueFrom: と secretKeyRef(key: SMS_FROM)
                List<String> next = new ArrayList<>();
                for (int j = i + 1; j < lines.size() && next.size() < 2; j++) {
                    String t = lines.get(j).trim();
                    if (!t.isEmpty() && !t.startsWith("#")) next.add(t);
                }
                boolean ok = next.size() == 2
                        && next.get(0).equals("valueFrom:")
                        && next.get(1).matches("secretKeyRef:.*\\bkey:\\s*SMS_FROM\\b.*");
                if (!ok) bad.add(where + " → " + next);
            }
        }
        assertThat(found).as("k8s/47 의 SMS_FROM 을 찾지 못했다 — 가드가 아무것도 보지 않는다").isNotEmpty();
        assertThat(bad).as("SMS_FROM 은 secretKeyRef 로만 (발신번호는 Secret — docs/24 §9-1)").isEmpty();
    }

    /**
     * 실제 발송(solapi · http)은 운영 오버레이(k8s-overlays/local)에서만 켠다 — 베이스 k8s/47 은 logging.
     * 베이스를 바꾸면 그 베이스를 쓰는 실습 · 데모 notification 이 키 없이 기동 검사에 걸려 뜨지 못한다(2026-12-17).
     * [JA] 実際の送信は本番オーバーレイだけで有効にする — ベースは logging。ベースを変えると実習 · デモが起動できない。
     */
    @Test
    @DisplayName("🔴 SMS_PROVIDER — 베이스는 logging, 실제 발송은 운영 오버레이(k8s-overlays/local)에서만")
    void realSmsProviderOnlyInProductionOverlay() throws IOException {
        List<String> base = new ArrayList<>();
        List<String> bad = new ArrayList<>();
        Path local = repoRoot().resolve("k8s-overlays/local");
        for (Path p : manifests()) {
            List<String> lines = Files.readAllLines(p);
            for (int i = 0; i < lines.size(); i++) {
                if (!lines.get(i).matches("\\s*-\\s*name:\\s*\"?SMS_PROVIDER\"?\\s*$")) continue;
                String value = "";
                for (int j = i + 1; j < lines.size(); j++) {
                    String t = lines.get(j).trim();
                    if (t.isEmpty() || t.startsWith("#")) continue;
                    value = t.replaceFirst("^value:\\s*", "").replace("\"", "").trim();
                    break;
                }
                String where = repoRoot().relativize(p) + ":" + (i + 1);
                if (p.endsWith(Paths.get("k8s", "47-notification-service.yaml"))) base.add(value);
                if (!value.equals("logging") && !p.startsWith(local)) bad.add(where + " = " + value);
            }
        }
        assertThat(base).as("k8s/47 의 SMS_PROVIDER").containsExactly("logging");
        assertThat(bad).as("실제 발송은 k8s-overlays/local 에서만 (docs/24 §9-1)").isEmpty();
    }

    @Test
    @DisplayName("🔴 예시 Secret 에 SMS_FROM 자리가 있다 — 값은 비어 있다")
    void exampleSecretHasEmptySenderNumber() throws IOException {
        List<String> lines = Files.readAllLines(repoRoot().resolve("k8s/20-secret.example.yaml"));
        assertThat(lines).anyMatch(l -> l.matches("\\s*SMS_FROM:\\s*\"\"\\s*$"));
    }
}
