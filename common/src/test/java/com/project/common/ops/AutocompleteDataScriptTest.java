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
                "    *count*) echo 0 ;;",
                "esac",
                "exit 0") + "\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(bin.resolve("kubectl"), PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private Run run(String action, Map<String, String> env) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", repoRoot().resolve("ops/69-autocomplete-data.sh").toString(), action)
                .redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        pb.environment().put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        pb.environment().put("WORK", tmp.resolve("work").toString());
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
        assertThat(sent).startsWith("BEGIN;").contains("COPY s FROM STDIN;\nlaptop\ten\t2940\tesci\ntent\ten\t12\tcatalog\n\\.\n")
                .contains("WHERE t.source IN ('catalog', 'esci')")
                .contains("WHERE product.autocomplete_term.source <> 'manual'")
                .endsWith("COMMIT;\n");
    }

    @Test
    @DisplayName("🔴 Redis 비밀번호 — 두 네임스페이스에 같은 값, 화면 · 명령줄에는 길이만")
    void redisSecretNeverPrintsThePassword() throws Exception {
        Run r = run("redis-secret", Map.of("NODES", "node/server-node"));
        assertThat(r.code()).as(r.out()).isZero();
        assertThat(r.out()).contains("길이 40");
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
}
