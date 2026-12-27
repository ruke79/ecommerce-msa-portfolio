package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 🔒 액세스 토큰을 스레드에 담아 두는 보관함이 없다(보안 감사 A5).
 *
 * <p>공통 필터 {@code JwtTokenFilter} 가 모든 서비스의 모든 요청에서 Authorization 을 정적 ThreadLocal({@code TokenContext})에 담았는데
 * 읽는 곳이 하나도 없었다. 예전에 읽던 코드는 스케줄러 스레드에서 null 을 읽어 {@code "Bearer null"} 을 보냈다(docs/38). 토큰이 필요하면
 * 요청에서 바로 읽고(Feign 설정), 비동기 경로에는 토큰을 싣지 않는다.
 *
 * <p>[JA] アクセストークンをスレッドに溜める保管場所が無い。共通フィルターが全リクエストのトークンを静的 ThreadLocal に入れていたが、
 * 読む所が一つも無かった。必要ならリクエストから直接読み、非同期経路にはトークンを載せない。
 */
@DisplayName("액세스 토큰 ThreadLocal 보관함 없음")
class AccessTokenHolderGuardTest {

    private static final Pattern HOLDER = Pattern.compile(
            "(?:Inheritable)?ThreadLocal<[^;=]*>\\s+(\\w*(?i:token|jwt|bearer|authorization)\\w*)\\s*[=;]");

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @Test
    @DisplayName("🔴 본 코드에 토큰을 담는 ThreadLocal 필드가 없다")
    void noThreadLocalHoldsAToken() throws IOException {
        assertThat(HOLDER.matcher("private static final ThreadLocal<String> tokenHolder = new ThreadLocal<>();").find()).isTrue();
        assertThat(HOLDER.matcher("private static final ThreadLocal<Buffer> buffer = new ThreadLocal<>();").find()).isFalse();
        List<String> found = new ArrayList<>();
        int files = 0;
        try (Stream<Path> walk = Files.walk(repoRoot())) {
            for (Path f : walk.filter(p -> !RepoCopies.isCopy(repoRoot(), p))
                    .filter(p -> p.toString().replace('\\', '/').matches(".*/src/main/java/.*\\.java")).sorted().toList()) {
                files++;
                if (HOLDER.matcher(Files.readString(f)).find()) {
                    found.add(repoRoot().relativize(f).toString());
                }
            }
        }
        assertThat(files).as("본 코드를 읽었다").isGreaterThan(300);
        assertThat(found).as("토큰을 스레드에 담는다 — 요청에서 바로 읽는다").isEmpty();
    }
}
