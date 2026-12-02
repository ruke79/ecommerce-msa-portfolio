package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 가상 스레드(JDK 21, docs/75 §5 — 기본 끔 · 실습에서 vt=1 로 비교)를 켜도 되는 코드인가.
 *
 * <p>JDK 21 의 가상 스레드는 {@code synchronized} 안에서 I/O 로 막히거나 그 모니터를 기다리면 캐리어 스레드까지 붙잡는다(pinning,
 * JDK 24 의 JEP 491 전까지). 파드는 1 코어라 캐리어가 하나 — 그동안 그 파드의 모든 요청이 멈춘다. 그래서 운영 코드에 {@code synchronized}
 * 를 새로 두지 않는다 — I/O 가 없다는 이유를 단 허용 목록만. 2026-11-19 에 넷을 ReentrantLock 으로 바꿨다(첫 화면 캐시 · PayPal ·
 * 포트원 토큰 · 기능 플래그 파일). 첫 화면 캐시는 JFR 로 따로 잰다(catalog {@code HomeViewCachePinningTest}).
 *
 * <p>[JA] 仮想スレッドを有効にしたままにできるか — synchronized 内の I/O はキャリアごと止める。運用コードの synchronized は理由付きの許可リストだけ。
 */
@DisplayName("가상 스레드 준비 — 운영 코드의 synchronized 는 허용 목록만 · 스위치는 VIRTUAL_THREADS_ENABLED (docs/75 §5)")
class VirtualThreadReadinessTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    /** 파일 → 이유. 안에서 I/O 를 하지 않거나 가상 스레드가 닿지 않는 곳. [JA] ファイル → 理由。中で I/O をしないか、仮想スレッドが届かない場所。 */
    private static final Map<String, String> ALLOWED = Map.of(
            "common/src/main/java/com/project/common/i18n/ClientText.java", "클래스패스 문구 파일을 처음 한 번 읽는다(기동 직후 한 번)",
            "notification-service/src/main/java/com/project/notification_service/sms/LoggingSmsSender.java", "메모리 목록만(드라이런 기록)",
            "notification-service/src/main/java/com/project/notification_service/mail/LoggingMailSender.java", "메모리 목록만(드라이런 기록)",
            "catalog-service/src/main/java/com/project/catalog_service/batch/reader/KeysetItemReader.java",
            "배치 전용 플랫폼 스레드 풀(ElasticsearchBatchConfig 의 taskExecutor)에서만 돈다");

    private static final Pattern SYNC = Pattern.compile("(?<![\\w.])synchronized\\s*[({]|\\bsynchronized\\s+(?:[\\w<>\\[\\],\\s]+)\\s+\\w+\\s*\\(");

    private static String stripComments(String java) {
        return java.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
    }

    @Test
    @DisplayName("🔴 운영 코드의 synchronized 는 이유를 단 허용 목록만 — I/O 를 감싸면 가상 스레드가 캐리어를 붙잡는다")
    void noSynchronizedOutsideTheAllowList() throws IOException {
        List<String> found = new ArrayList<>();
        int files = 0;
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path main = module.resolve("src/main/java");
                if (!Files.isDirectory(main)) {
                    continue;
                }
                try (Stream<Path> paths = Files.walk(main)) {
                    for (Path f : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
                        files++;
                        String rel = repoRoot().relativize(f).toString().replace('\\', '/');
                        String code = stripComments(Files.readString(f, StandardCharsets.UTF_8));
                        if (SYNC.matcher(code).find() && !ALLOWED.containsKey(rel)) {
                            found.add(rel);
                        }
                    }
                }
            }
        }
        assertThat(files).as("훑은 파일").isGreaterThan(500);
        assertThat(found).as("synchronized 대신 ReentrantLock(가상 스레드는 lock() 대기 중 캐리어를 내려놓는다) — I/O 가 없으면 이유와 함께 허용 목록에")
                .isEmpty();
    }

    @Test
    @DisplayName("허용 목록은 낡지 않는다 — 목록의 파일에 정말 synchronized 가 있다")
    void allowListIsNotStale() throws IOException {
        for (String rel : ALLOWED.keySet()) {
            Path f = repoRoot().resolve(rel);
            assertThat(f).as(rel).exists();
            assertThat(SYNC.matcher(stripComments(Files.readString(f, StandardCharsets.UTF_8))).find())
                    .as(rel + " 에 synchronized 가 없으면 목록에서 뺀다").isTrue();
        }
    }

    @Test
    @DisplayName("가상 스레드 스위치 — spring.threads.virtual.enabled 는 VIRTUAL_THREADS_ENABLED(기본 끔 — 비교 측정 전에 운영 동작을 바꾸지 않는다)로, 서비스 설정이 덮지 않는다")
    void virtualThreadsHaveAnEnvSwitch() throws IOException {
        String common = Files.readString(repoRoot().resolve("common/src/main/resources/application-common.yml"), StandardCharsets.UTF_8);
        assertThat(common).containsPattern("(?m)^  threads:\\n    virtual:\\n      enabled: \\$\\{VIRTUAL_THREADS_ENABLED:false}$");
        List<String> overriding = new ArrayList<>();
        try (Stream<Path> modules = Files.list(repoRoot())) {
            for (Path module : modules.filter(Files::isDirectory).toList()) {
                Path res = module.resolve("src/main/resources");
                if (!Files.isDirectory(res) || module.getFileName().toString().equals("common")) {
                    continue;
                }
                try (Stream<Path> paths = Files.list(res)) {
                    for (Path f : paths.filter(p -> p.getFileName().toString().matches("application.*\\.ya?ml")).toList()) {
                        String y = Files.readString(f, StandardCharsets.UTF_8);
                        if (y.contains("threads:") && y.contains("virtual:")) {
                            overriding.add(repoRoot().relativize(f).toString());
                        }
                    }
                }
            }
        }
        assertThat(overriding).as("서비스마다 따로 끄고 켜지 않는다 — 비교는 환경 변수 하나로(ops/53 jvm vt=)").isEmpty();
    }
}
