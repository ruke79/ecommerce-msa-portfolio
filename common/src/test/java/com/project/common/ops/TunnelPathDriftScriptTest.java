package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ops/28 의 운영 터널 경로 점검(check_tunnel_paths) — <b>운영 cloudflared 설정의 게이트웨이 정규식이 저장소와 다르면 알리는가.</b>
 *
 * <p>🐛 2026-12-01 운영: 터널 설정(ConfigMap cloudflared-config)은 ops/28 이 적용하지 않아 옛 판 그대로였다. 저장소 정규식에는
 * {@code autocomplete} 가 있었지만(B-82) 운영에서 {@code /autocomplete-service/…} 는 traefik → 프론트 nginx 의 index.html 200 으로 갔다
 * (게이트웨이 직접은 정상, docs/105 §15-3 6.). 이제 배포 전에 두 정규식을 견주고, 다르면 빠진 접두사와 고치는 명령을 알린다(막지 않는다).
 *
 * <p>[JA] ops/28 の本番トンネル経路点検 — 本番 cloudflared 設定のゲートウェイ正規表現がリポジトリと違えば知らせるか。2026-12-01 本番で
 * /autocomplete-service/… がフロントの index.html 200 に行っていた。デプロイ前に二つを比べ、抜けた接頭辞と直すコマンドを出す。
 */
@DisplayName("ops/28 — 운영 터널의 게이트웨이 경로가 저장소와 다르면 알린다")
class TunnelPathDriftScriptTest {

    @TempDir
    Path tmp;

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static boolean bashAvailable() {
        return Files.isExecutable(Path.of("/bin/bash")) || Files.isExecutable(Path.of("/usr/bin/bash"));
    }

    /** 가짜 kubectl — 터널 ConfigMap 의 config.yaml 을 돌려준다(없으면 실패). 호출은 모두 적는다. [JA] 偽の kubectl — トンネル ConfigMap の config.yaml を返す(なければ失敗)。呼び出しはすべて記録する。 */
    private static final String FAKE_KUBECTL = """
            #!/usr/bin/env bash
            a="$*"
            echo "$a" >> "$CALLS"
            case "$a" in
              *"get configmap cloudflared-config -o jsonpath"*) [ "$CF_EXISTS" = 1 ] || exit 1; printf '%s\\n' "$CF_LIVE" ;;
              *) echo "unexpected: $a" >&2; exit 1 ;;
            esac
            """;

    /** 운영 ConfigMap 의 config.yaml 모양(터널 ID 는 치환됨) — 정규식만 바꿔 쓴다. [JA] 本番 ConfigMap の config.yaml の形(トンネル ID は置換済み) — 正規表現だけ替えて使う。 */
    private static String live(String regex) {
        return String.join("\n",
                "tunnel: 0f1e2d3c-aaaa-bbbb-cccc-000000000000",
                "credentials-file: /etc/cloudflared/creds/credentials.json",
                "ingress:",
                "  - path: " + regex,
                "    service: https://gateway-server.ecommerce.svc.cluster.local:8000",
                "    originRequest:",
                "      noTLSVerify: true",
                // 게이트웨이로 가지 않는 path 규칙 — 비교에 섞이면 안 된다
                // [JA] ゲートウェイへ行かない path 規則 — 比較に混ざってはならない
                "  - path: \"^/internal-probe(/|$)\"",
                "    service: http_status:404",
                "  - service: http://traefik.kube-system.svc.cluster.local:80");
    }

    private static final String OLD = "^/((user|catalog|cart|order|pay|coupon|chat|notification|delivery)-service|saga-projection)(/|$)";

    private record Run(String out, String calls) {}

    private Run run(boolean exists, String liveYaml, String skip) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path kubectl = bin.resolve("kubectl");
        Files.writeString(kubectl, FAKE_KUBECTL);
        Files.setPosixFilePermissions(kubectl, PosixFilePermissions.fromString("rwx------"));
        Path calls = tmp.resolve("calls-" + System.nanoTime());
        Files.writeString(calls, "");
        String body = "set -uo pipefail; NS=ecommerce; "
                + "eval \"$(sed -n '/^info() {/p; /^warn() {/p' ops/28-deploy.sh)\"; "
                + "eval \"$(sed -n '/^tunnel_gateway_paths() {/,/^}/p; /^check_tunnel_paths() {/,/^}/p' ops/28-deploy.sh)\"; "
                + "check_tunnel_paths 2>&1; echo \"done rc=$?\"";
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", body).directory(repoRoot().toFile()).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().put("CALLS", calls.toString());
        pb.environment().put("CF_EXISTS", exists ? "1" : "0");
        pb.environment().put("CF_LIVE", liveYaml);
        if (skip != null) {
            pb.environment().put("SKIP_TUNNEL_CHECK", skip);
        }
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Run(out, Files.readString(calls));
    }

    /** 저장소 정규식 — 이 시험이 따로 적지 않고 매니페스트에서 읽는다(바뀌어도 시험이 따라간다). [JA] リポジトリの正規表現 — この試験は別に書かずマニフェストから読む(変わっても試験が追従する)。 */
    private static String repoRegex() throws Exception {
        String yaml = Files.readString(repoRoot().resolve("k8s-overlays/prod/cloudflared.yaml"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*-\\s*path:\\s*(\\S+)\\s*\\n\\s*service:\\s*https://gateway-server").matcher(yaml);
        assertThat(m.find()).as("cloudflared.yaml 에 게이트웨이 규칙이 있어야 한다").isTrue();
        return m.group(1);
    }

    @Test
    @DisplayName("🔴 운영 정규식에 접두사가 빠졌으면 빠진 접두사 · 두 정규식 · 고치는 명령(백업 · 그 정규식만 바꿈 · 재시작)을 알린다 — 2026-12-01 autocomplete")
    void missingPrefixIsReported() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run(true, live(OLD), null);
        assertThat(r.out()).as(r.out())
                .contains("本番トンネルのゲートウェイ経路がリポジトリと違います")
                .contains("/autocomplete-service")
                .contains(OLD)
                .contains("cloudflared-config-")
                .contains("s.replace(sys.argv[1], sys.argv[2], 1)")
                .contains("rollout restart deploy/cloudflared")
                .contains("done rc=0")
                .doesNotContain("unexpected:");
        // 이미 운영에 있는 접두사는 '빠졌다' 에 넣지 않는다
        // [JA] すでに本番にある接頭辞は「抜けた」に入れない
        String missingLine = r.out().lines().filter(l -> l.contains("届かない接頭辞")).findFirst().orElse("");
        assertThat(missingLine).contains("/autocomplete-service").doesNotContain("/catalog-service").doesNotContain("/saga-projection");
    }

    @Test
    @DisplayName("🔴 알려 준 고치기 명령을 그대로 돌리면 운영 설정의 정규식만 저장소 것으로 바뀐다(터널 ID 는 그대로)")
    void printedFixReplacesOnlyTheRegex() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run(true, live(OLD), null);
        String cmd = r.out().lines().filter(l -> l.contains("python3 -c")).findFirst().orElseThrow().trim();
        // 'kubectl … -o yaml | python3 … | kubectl apply -f -' 에서 가운데 python3 만 떼어 운영 설정에 돌린다
        // [JA] 'kubectl … -o yaml | python3 … | kubectl apply -f -' から真ん中の python3 だけを取り出して本番設定に流す
        String py = cmd.substring(cmd.indexOf("python3 -c"), cmd.lastIndexOf("| kubectl apply")).trim();
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "printf '%s\\n' \"$CF\" | " + py).redirectErrorStream(true);
        pb.environment().put("CF", live(OLD));
        Process p = pb.start();
        String fixed = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(fixed).as(fixed).isEqualTo(live(repoRegex()) + "\n");
    }

    @Test
    @DisplayName("같으면 한 줄로 알리고 고칠 것이 없다")
    void sameRegexIsQuiet() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run r = run(true, live(repoRegex()), null);
        assertThat(r.out()).as(r.out()).contains("本番トンネルのゲートウェイ経路 = リポジトリ").doesNotContain("違います").contains("done rc=0");
        assertThat(Files.readString(repoRoot().resolve("ops/28-deploy.sh"))).as("배포 전에 실제로 부른다")
                .containsPattern("(?m)^check_secret_drift\\ncheck_tunnel_paths$");
    }

    @Test
    @DisplayName("터널 설정이 없는 클러스터(실습 · 데모 · 개발)는 아무 말도 하지 않는다 · SKIP_TUNNEL_CHECK=1 은 kubectl 도 부르지 않는다")
    void noTunnelOrSkippedIsSilent() throws Exception {
        assumeTrue(bashAvailable(), "bash 가 없다");
        Run none = run(false, "", null);
        assertThat(none.out()).as(none.out()).contains("done rc=0").doesNotContain("本番トンネル").doesNotContain("unexpected:");
        Run skipped = run(true, live(OLD), "1");
        assertThat(skipped.out()).as(skipped.out()).doesNotContain("本番トンネル");
        assertThat(skipped.calls()).isEmpty();
    }
}
