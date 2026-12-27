package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.audit.AdminAudited;
import com.project.common.security.AdminLogin;

/**
 * 🔒 B-129: 관리자는 2단계 인증 · 패스키로 로그인하고, 돈 · 권한을 바꾸는 작업은 최근 로그인을 요구한다(보안 감사 D2, docs/141).
 *
 * <p>실습용 스위치가 운영 설정으로 새거나, 새 로그인 경로가 강한 인증이라고 스스로 적거나, 대상 작업의 표시가 빠지면 멈춘다.
 *
 * <p>[JA] B-129: 管理者は 2 段階認証 · パスキーでログインし、お金 · 権限を変える操作は最近のログインを要求する。実習用スイッチが本番設定へ
 * 漏れる · 新しいログイン経路が強い認証だと自称する · 対象操作の印が抜けると止まる。
 */
@DisplayName("B-129: 관리자 2단계 인증 필수 · 최근 로그인")
class AdminLoginGuardTest {

    /** 돈 · 권한이 바뀌는 관리자 작업. [JA] お金 · 権限が変わる管理者操作 */
    private static final List<String> SENSITIVE = List.of("ORDER_REFUND", "RETURN_RECEIVED", "DEPOSIT_CONFIRMED", "COUPON_ADD",
            "COUPON_UPDATE", "USER_ROLE", "USER_PASSWORD");

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static List<Path> files(String suffixes) throws IOException {
        Pattern p = Pattern.compile(".*(" + suffixes + ")");
        try (Stream<Path> s = Files.walk(repoRoot())) {
            return s.filter(f -> p.matcher(f.toString()).matches()).filter(f -> !RepoCopies.isCopy(repoRoot(), f))
                    .filter(f -> !f.toString().contains("/node_modules/")).filter(Files::isRegularFile).toList();
        }
    }

    private static List<Path> mainJava() throws IOException {
        return files("\\.java").stream().filter(f -> f.toString().contains("/src/main/")).toList();
    }

    @Test
    @DisplayName("🔴 실습용 스위치는 설정 파일 어디에도 없다 — 코드의 기본값(필수 · 10분)이 운영 값이다")
    void switchesAreNowhereInConfig() throws IOException {
        List<Path> config = files("\\.ya?ml|\\.properties|\\.env[^/]*");
        assertThat(config).as("훑은 설정 파일").hasSizeGreaterThan(50);
        for (Path f : config) {
            assertThat(Files.readString(f)).as(repoRoot().relativize(f).toString())
                    .doesNotContain("ADMIN_TWO_FACTOR_REQUIRED", "ADMIN_RECENT_LOGIN_WINDOW", "require-two-factor", "recent-login-window");
        }
        String all = String.join("\n", mainJava().stream().map(AdminLoginGuardTest::read).toList());
        assertThat(all).contains("${ADMIN_TWO_FACTOR_REQUIRED:true}", "${ADMIN_RECENT_LOGIN_WINDOW:PT10M}");
    }

    @Test
    @DisplayName("🔴 돈 · 권한 작업은 모두 최근 로그인을 요구한다")
    void sensitiveActionsNeedRecentLogin() throws IOException {
        Pattern p = Pattern.compile("@" + AdminAudited.class.getSimpleName() + "\\(action = \"(\\w+)\"([^\\n]*)");
        var marked = new TreeSet<String>();
        for (Path f : mainJava()) {
            Matcher m = p.matcher(read(f));
            while (m.find()) {
                if (m.group(2).contains("recentLogin = true")) {
                    marked.add(m.group(1));
                }
            }
        }
        assertThat(marked).containsAll(SENSITIVE);
    }

    @Test
    @DisplayName("🔴 강한 인증이라고 적는 곳은 둘뿐 — 2단계 인증 확인과 패스키 로그인")
    void onlyTwoPlacesIssueStrongLogins() throws IOException {
        var issuers = new TreeSet<String>();
        for (Path f : mainJava()) {
            Matcher m = Pattern.compile("LoginProof(?:\\.now)?\\([^()]*\\btrue\\s*\\)").matcher(read(f));
            for (int i = 1; m.find(); i++) {
                issuers.add(f.getFileName() + "#" + i);
            }
        }
        assertThat(issuers).containsExactly("AuthController.java#1", "PasskeyController.java#1");
    }

    @Test
    @DisplayName("🔴 로그인 시각 머리는 게이트웨이만 쓴다 — 서비스는 AdminLogin.HEADER 로 읽기만 한다")
    void onlyTheGatewayWritesTheHeader() throws IOException {
        var literal = new TreeSet<String>();
        var users = new TreeSet<String>();
        for (Path f : mainJava()) {
            String src = read(f);
            if (src.contains("\"" + AdminLogin.HEADER + "\"")) {
                literal.add(f.getFileName().toString());
            }
            if (src.contains("AdminLogin.HEADER")) {
                users.add(f.getFileName().toString());
            }
        }
        assertThat(literal).containsExactly("AdminLogin.java", "IdentityHeaderScrubFilter.java");
        assertThat(users).containsExactly("AdminActor.java", "JwtAuthorizationGatewayFilterFactory.java");
    }

    private static String read(Path f) {
        try {
            return Files.readString(f);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
