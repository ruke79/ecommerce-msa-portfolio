package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * B-86: Eureka 에 등록하는 파드는 <b>자기 신원 인증서</b>로 등록한다 — Eureka 는 등록부를 바꾸는 요청을 그 CN 이 앱 이름과 같을 때만
 * 받는다(eureka-server {@code RegistryWriteGuard}, docs/57 §16 "Eureka 쓰기"). 고리 하나가 빠지면 enforce 에서 그 서비스의
 * 하트비트가 403 → 90초 뒤 등록부에서 빠지고 그 서비스로 가는 {@code lb://} 호출이 전부 503 이다.
 *
 * <p>고리: 공통 설정의 {@code eureka.client.tls}(application-common.yml — JVM 키스토어는 Eureka 클라이언트가 쓰지 않는다)
 * ← 매니페스트의 {@code EUREKA_CLIENT_TLS_ENABLED=true} · {@code /app/identity} 마운트 ← Secret {@code tls-id-<서비스>} 발급
 * (ops/38 · ops/39 · k8s/96) · 받는 쪽 {@code SERVER_SSL_CLIENT_AUTH=want} · ConfigMap {@code EUREKA_WRITE_AUTH_MODE}.
 *
 * <p>[JA] B-86: Eureka に登録する Pod は<b>自分の身元証明書</b>で登録する — Eureka は登録簿を変える要求を、その CN がアプリ名と同じときだけ
 * 受け付ける(eureka-server {@code RegistryWriteGuard}、docs/57 §16「Eureka 書き込み」)。鎖が一つ抜けると enforce でそのサービスの
 * ハートビートが 403 → 90 秒後に登録簿から外れ、そのサービスへの {@code lb://} 呼び出しがすべて 503 になる。
 * 鎖: 共通設定の {@code eureka.client.tls}(application-common.yml — JVM キーストアは Eureka クライアントが使わない)← マニフェストの
 * {@code EUREKA_CLIENT_TLS_ENABLED=true} · {@code /app/identity} マウント ← Secret {@code tls-id-<サービス>} の発行(ops/38 · ops/39 · k8s/96)
 * · 受け手の {@code SERVER_SSL_CLIENT_AUTH=want} · ConfigMap {@code EUREKA_WRITE_AUTH_MODE}。
 *
 * <p>[JA] Eureka に登録するポッドは自分の身元証明書で登録する。鎖が一つ抜けると enforce でそのサービスのハートビートが 403 になり、
 * 登録から外れて lb:// 呼び出しが 503 になる。
 */
@DisplayName("B-86: Eureka 클라이언트는 자기 신원 인증서로 등록한다")
class EurekaClientIdentityGuardTest {

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String read(String file) throws IOException {
        return Files.readString(root().resolve(file));
    }

    /** k8s/3x · 4x 의 Deployment 매니페스트(파일 이름 → 내용). */
    // [JA] k8s/3x · 4x の Deployment マニフェスト(ファイル名 → 内容)。
    private static List<Path> deployments() throws IOException {
        try (Stream<Path> s = Files.list(root().resolve("k8s"))) {
            return s.filter(p -> p.getFileName().toString().matches("[34]\\d-.*\\.yaml")).sorted().toList();
        }
    }

    private static final Pattern IDENTITY = Pattern.compile("secretName: (tls-id-[a-z-]+)");
    private static final Pattern TLS_ON = Pattern.compile("- name: EUREKA_CLIENT_TLS_ENABLED\\s*\\n\\s*value: \"true\"");

    @Test
    @DisplayName("🔴 공통 설정이 Eureka 클라이언트 TLS 를 신원 keystore 로 낸다 — 켜기는 EUREKA_CLIENT_TLS_ENABLED(기본 꺼짐)")
    void commonConfigPresentsIdentity() throws IOException {
        String yml = read("common/src/main/resources/application-common.yml");
        assertThat(yml).contains(
                "enabled: ${EUREKA_CLIENT_TLS_ENABLED:false}",
                "key-store: ${EUREKA_CLIENT_KEY_STORE:file:/app/identity/keystore.p12}",
                "trust-store: file:${LOCAL_TRUST_STORE_PATH:/app/resources/truststore.p12}");
        // 자리까지 본다 — eureka.instance 아래에 두면 아무도 읽지 않는다(게이트웨이에 실제로 그렇게 있었다).
        // [JA] 場所まで見る — eureka.instance の下に置くと誰も読まない(ゲートウェイに実際にそうあった)。
        Object tls = null;
        for (Object doc : new org.yaml.snakeyaml.Yaml().loadAll(yml)) {
            tls = at(doc, "eureka", "client", "tls");
            if (tls != null) {
                break;
            }
        }
        assertThat(tls).as("eureka.client.tls").isInstanceOf(java.util.Map.class);
        assertThat(((java.util.Map<?, ?>) tls).get("enabled")).isEqualTo("${EUREKA_CLIENT_TLS_ENABLED:false}");
    }

    @Test
    @DisplayName("🔴 신원을 마운트한 Deployment 는 모두 Eureka TLS 를 켠다 — 켠 Deployment 는 모두 신원을 /app/identity 에 마운트한다")
    void identityMountsAndEurekaTlsAgree() throws IOException {
        List<String> offenders = new ArrayList<>();
        int checked = 0;
        for (Path f : deployments()) {
            String y = Files.readString(f);
            boolean identity = IDENTITY.matcher(y).find();
            boolean tlsOn = TLS_ON.matcher(y).find();
            if (identity || tlsOn) {
                checked++;
            }
            if (identity && !tlsOn) {
                offenders.add(f.getFileName() + ": 신원을 마운트했는데 EUREKA_CLIENT_TLS_ENABLED=\"true\" 가 없다 — Eureka 등록이 인증서 없이 간다");
            }
            if (tlsOn && !(identity && y.contains("mountPath: /app/identity"))) {
                offenders.add(f.getFileName() + ": Eureka TLS 를 켰는데 신원(tls-id-*)을 /app/identity 에 마운트하지 않는다 — 기동 실패");
            }
        }
        assertThat(checked).as("백엔드 10 + 게이트웨이 + config-server").isGreaterThanOrEqualTo(12);
        assertThat(offenders).isEmpty();
    }

    @Test
    @DisplayName("🔴 매니페스트가 마운트하는 신원은 모두 발급된다 — ops/38 · ops/39 목록 · k8s/96 Certificate · Reloader 주석")
    void everyMountedIdentityIsIssued() throws IOException {
        Set<String> mounted = new TreeSet<>();
        List<String> offenders = new ArrayList<>();
        for (Path f : deployments()) {
            String y = Files.readString(f);
            Matcher m = IDENTITY.matcher(y);
            while (m.find()) {
                mounted.add(m.group(1).substring("tls-id-".length()));
                if (!y.contains("secret.reloader.stakater.com/reload: \"" + m.group(1) + "\"")) {
                    offenders.add(f.getFileName() + ": Reloader 주석이 없다 — 갱신된 인증서를 읽지 않아 만료일에 그 서비스만 끊긴다");
                }
            }
        }
        assertThat(mounted).contains("config-server", "gateway-server", "user-service");
        Set<String> ops38 = services(read("ops/38-issue-service-identities.sh"), "SERVICES=\"\\$\\{SERVICES:-([^}]+)\\}\"");
        Set<String> ops39 = services(read("ops/39-cert-manager.sh"), "(?m)^SERVICES=\"([^\"]+)\"");
        String certs = read("k8s/96-service-identities.yaml");
        for (String s : mounted) {
            if (!ops38.contains(s)) {
                offenders.add("ops/38 SERVICES 에 " + s + " 가 없다");
            }
            if (!ops39.contains(s)) {
                offenders.add("ops/39 SERVICES 에 " + s + " 가 없다");
            }
            if (!certs.contains("secretName: tls-id-" + s + "\n  commonName: " + s + "\n")) {
                offenders.add("k8s/96 에 tls-id-" + s + " (CN=" + s + ") Certificate 가 없다");
            }
        }
        assertThat(offenders).isEmpty();
    }

    @Test
    @DisplayName("🔴 받는 쪽 — eureka-server 가 클라이언트 인증서를 요청하고(want), 쓰기 판정 모드는 enforce 다")
    void eurekaServerAsksForCertificates() throws IOException {
        assertThat(read("k8s/30-eureka-server.yaml")).containsPattern("- name: SERVER_SSL_CLIENT_AUTH\\s*\\n\\s*value: \"want\"");
        // observe 는 어긋난 쓰기를 로그만 남기고 통과시킨다 — 전환 때(2026-11)의 중간 단계였고 지금 운영은 enforce 다. observe 도 받아 주면
        // 누가 enforce 를 observe 로 내려도 이 가드가 초록이고 등록부 쓰기는 조용히 열린다(보안 감사 A3). 실습으로 내릴 때는 덧씌우기에서.
        // [JA] observe は外れた書き込みをログに残して通す — 移行時の中間段階で、今の本番は enforce。observe も受け入れると、
        //      誰かが observe に下げてもこのガードは緑のままレジストリへの書き込みが静かに開く。実習で下げるならオーバーレイで。
        assertThat(read("k8s/10-configmap.yaml"))
                .as("EUREKA_WRITE_AUTH_MODE 는 enforce — observe · off 는 등록부 쓰기를 막지 않는다")
                .containsPattern("(?m)^  EUREKA_WRITE_AUTH_MODE: \"enforce\"$");
    }

    /** yml 문서들에서 처음 나오는 eureka.client.tls. */
    // [JA] yml ドキュメント群で最初に出てくる eureka.client.tls。
    private static Object tlsOf(String yml) {
        for (Object doc : new org.yaml.snakeyaml.Yaml().loadAll(yml)) {
            Object tls = at(doc, "eureka", "client", "tls");
            if (tls != null) {
                return tls;
            }
        }
        return null;
    }

    @Test
    @DisplayName("🔴 common 을 쓰지 않는 모듈이 Eureka TLS 를 켜면 자기 yml 에 공통과 같은 eureka.client.tls 가 있다")
    void modulesWithoutCommonCarryTheTlsBlock() throws IOException {
        Object common = tlsOf(read("common/src/main/resources/application-common.yml"));
        assertThat(common).isNotNull();
        List<String> offenders = new ArrayList<>();
        int withoutCommon = 0;
        for (Path f : deployments()) {
            String y = Files.readString(f);
            if (!TLS_ON.matcher(y).find()) {
                continue;
            }
            Matcher name = Pattern.compile("(?m)^  name: ([a-z-]+)$").matcher(y);
            assertThat(name.find()).as(f.getFileName().toString()).isTrue();
            Path module = root().resolve(name.group(1));
            Path build = Files.exists(module.resolve("build.gradle")) ? module.resolve("build.gradle") : module.resolve("build.gradle.kts");
            if (!Files.exists(build)) {
                continue;
            }
            String gradle = Files.readString(build);
            if (gradle.contains("project(':common')") || gradle.contains("project(\":common\")")) {
                continue;   // application-common.yml 이 클래스패스에 있다 [JA] application-common.yml がクラスパスにある
            }
            withoutCommon++;
            Path yml = module.resolve("src/main/resources/application-local.yml");
            Object tls = Files.exists(yml) ? tlsOf(Files.readString(yml)) : null;
            if (!common.equals(tls)) {
                offenders.add(name.group(1) + ": common 을 쓰지 않아 application-common.yml 의 eureka.client.tls 를 받지 못한다 — "
                        + "자기 application-local.yml 에 같은 블록이 없으면 키 없는 SSL 로 등록한다(인증서 없음)");
            }
        }
        assertThat(withoutCommon).as("config-server").isGreaterThanOrEqualTo(1);
        assertThat(offenders).isEmpty();
    }

    private static Object at(Object node, String... keys) {
        for (String k : keys) {
            if (!(node instanceof java.util.Map<?, ?> m)) {
                return null;
            }
            node = m.get(k);
        }
        return node;
    }

    private static Set<String> services(String script, String regex) {
        Matcher m = Pattern.compile(regex).matcher(script);
        assertThat(m.find()).as("SERVICES 목록을 읽었다: " + regex).isTrue();
        return new TreeSet<>(List.of(m.group(1).trim().split("\\s+")));
    }
}
