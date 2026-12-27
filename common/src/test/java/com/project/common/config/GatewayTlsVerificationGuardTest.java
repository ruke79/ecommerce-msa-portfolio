package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 🔒 게이트웨이의 다운스트림 TLS 검증을 끄는 설정이 저장소에 없다(보안 감사 A7).
 *
 * <p>{@code useInsecureTrustManager: true} 는 아무 인증서나 통과시켜 결제 트래픽 구간의 MITM 을 허용하고 trust-store 도 무시한다.
 * 과도기용 스위치 {@code GATEWAY_INSECURE_TRUST_MANAGER} 가 남아 있었는데 쓰는 곳도, 켜졌을 때 막는 것도 없었다. 스위치를 지웠고,
 * 이름을 어떻게 쓰든(yml 키 · 환경 변수 · 자바의 InsecureTrustManagerFactory) 다시 들어오면 여기서 실패한다. 값은 보지 않는다 —
 * {@code false} 로 둔 스위치도 배포 환경에서 켤 수 있다.
 *
 * <p>[JA] ゲートウェイの下流 TLS 検証を切る設定がリポジトリに無い。過渡期用スイッチは使う所も止めるものも無かったので削除した。
 * 値は見ない — {@code false} のスイッチもデプロイ環境で有効にできる。
 */
@DisplayName("게이트웨이 TLS 검증을 끄는 스위치 없음")
class GatewayTlsVerificationGuardTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /** 주석을 뗀 줄에 검증을 끄는 이름이 있는가 — 대소문자 · 구분자({@code - _ .})를 무시한다. */
    // [JA] コメントを除いた行に検証を切る名前があるか — 大文字小文字 · 区切り文字を無視する。
    static boolean disablesVerification(String line) {
        String code = line.replaceFirst("(^|\\s)(#|//).*$", "").replaceFirst("^\\s*/?\\*.*$", "");
        return code.toLowerCase(Locale.ROOT).replaceAll("[-_.]", "").contains("insecuretrustmanager");
    }

    @Test
    @DisplayName("🔴 설정 · 매니페스트 · 스크립트 · 본 코드 어디에도 insecure trust manager 가 없다 (주석은 제외)")
    void nothingTurnsVerificationOff() throws IOException {
        List<String> found = new ArrayList<>();
        int files = 0;
        try (Stream<Path> walk = Files.walk(repoRoot())) {
            for (Path f : walk.filter(p -> !RepoCopies.isCopy(repoRoot(), p)).filter(Files::isRegularFile)
                    .filter(p -> p.toString().matches(".*\\.(ya?ml|properties|sh|java)$"))
                    .filter(p -> !p.toString().replace('\\', '/').matches(".*/(node_modules|src/test)/.*")).sorted().toList()) {
                files++;
                for (String line : Files.readString(f).split("\\R")) {
                    if (disablesVerification(line)) {
                        found.add(repoRoot().relativize(f) + ": " + line.trim());
                    }
                }
            }
        }
        assertThat(files).as("파일을 읽었다").isGreaterThan(500);
        assertThat(found).as("다운스트림 TLS 검증을 끈다 — 인증서를 고친다(docs/18), 검증을 끄지 않는다").isEmpty();
    }

    @Test
    @DisplayName("판정 — yml 키 · 환경 변수 두 모양 · 자바를 잡고, 주석은 지나간다")
    void detectsEverySpelling() {
        for (String bad : List.of("  useInsecureTrustManager: ${GATEWAY_INSECURE_TRUST_MANAGER:false}", "use-insecure-trust-manager: true",
                "- name: SPRING_CLOUD_GATEWAY_SERVER_WEBFLUX_HTTPCLIENT_SSL_USEINSECURETRUSTMANAGER",
                "GATEWAY_INSECURE_TRUST_MANAGER=true", "b.trustManager(InsecureTrustManagerFactory.INSTANCE);")) {
            assertThat(disablesVerification(bad)).as(bad).isTrue();
        }
        for (String ok : List.of("  # useInsecureTrustManager 는 두지 않는다", " * InsecureTrustManagerFactory", "trust-store: file:x")) {
            assertThat(disablesVerification(ok)).as(ok).isFalse();
        }
    }
}
