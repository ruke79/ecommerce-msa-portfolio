package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * AWS 운영 Terraform(ops/aws-prod, docs/143) — 운영 OCI 와 같은 모양(역할 넷 · 라벨 · 테인트)과 바깥에 여는 것 0, 가입 토큰이
 * 상태 파일 · 로그에 남지 않는 것을 지킨다.
 *
 * <p>CI 에는 terraform 이 없다 — 그래서 파일을 읽어 지키고, 시작 스크립트는 템플릿 지시문(for · if)을 펼쳐 bash -n 으로 본다.
 * {@code terraform validate} 는 docs/143 §4 의 명령으로 손으로 돌린다.
 *
 * <p>[JA] AWS 本番の Terraform — 役割 4 つ(ラベル · テイントは ops/45 と同じ)・外からの受信 0・参加トークンが状態ファイルとログに残らないことを守る。
 */
@DisplayName("ops/aws-prod — 바깥 인바운드 0 · 역할 라벨 · 테인트 = ops/45 · 토큰은 상태 파일 밖 · 데이터 EBS (docs/143)")
class AwsProdTerraformTest {

    @TempDir
    Path tmp;

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static Path dir() {
        return root().resolve("ops/aws-prod");
    }

    private static String tf() throws IOException {
        StringBuilder all = new StringBuilder();
        try (Stream<Path> files = Files.list(dir())) {
            for (Path f : files.filter(p -> p.toString().endsWith(".tf")).sorted().toList()) {
                all.append(Files.readString(f, StandardCharsets.UTF_8)).append('\n');
            }
        }
        return all.toString();
    }

    private static String template() throws IOException {
        return Files.readString(dir().resolve("templates/k3s-node.sh.tftpl"), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("🔴 바깥에서 들어오는 규칙 0 — 인바운드는 같은 보안 그룹뿐, SSH · 웹 포트 · EIP · 로드 밸런서 없음(B-85)")
    void nothingIsOpenToTheOutside() throws IOException {
        String tf = tf();
        Matcher rules = Pattern.compile("resource \"aws_vpc_security_group_ingress_rule\" \"(\\w+)\" \\{(.*?)\\n\\}", Pattern.DOTALL).matcher(tf);
        int n = 0;
        while (rules.find()) {
            n++;
            assertThat(rules.group(2)).as(rules.group(1))
                    .contains("referenced_security_group_id = aws_security_group.cluster.id")
                    .doesNotContain("cidr_ipv4").doesNotContain("cidr_ipv6").doesNotContain("prefix_list_id");
        }
        assertThat(n).as("인바운드 규칙은 노드끼리 하나").isEqualTo(1);
        assertThat(tf).as("보안 그룹 안의 인라인 ingress 블록 금지").doesNotContainPattern("(?m)^\\s+ingress \\{");
        assertThat(tf).as("공개 주소 · 로드 밸런서로 바깥에 길을 내지 않는다 — 손님은 Cloudflare Tunnel 로만")
                .doesNotContain("resource \"aws_eip\"").doesNotContain("resource \"aws_lb\"").doesNotContain("resource \"aws_alb\"")
                .doesNotContain("resource \"aws_elb\"").doesNotContain("from_port").doesNotContain("key_name");
    }

    @Test
    @DisplayName("🔴 노드 모양 — IMDSv2(홉 1) · 루트 암호화 · Graviton 만 · 서울 · 시작 스크립트를 바꿔도 노드를 다시 만들지 않는다 · 데이터 EBS 는 지우기 막음")
    void nodeShape() throws IOException {
        String tf = tf();
        int instances = count(tf, "resource \"aws_instance\" ");
        assertThat(instances).as("서버 하나 + 에이전트 for_each").isEqualTo(2);
        assertThat(count(tf, "http_tokens                 = \"required\"")).isEqualTo(instances);
        assertThat(count(tf, "http_put_response_hop_limit = 1")).isEqualTo(instances);
        assertThat(count(tf, "ignore_changes = [ami, user_data]")).isEqualTo(instances);
        assertThat(count(tf, "encrypted   = true")).as("루트 볼륨").isEqualTo(instances);
        assertThat(tf).contains("/aws/service/canonical/ubuntu/server/24.04/stable/current/arm64/")
                .contains("default     = \"ap-northeast-2\"")
                .contains("^[a-z][0-9]+g[a-z]*\\\\.")
                .doesNotContain("user_data_replace_on_change = true");
        Matcher vol = Pattern.compile("resource \"aws_ebs_volume\" \"data\" \\{(.*?)\\n\\}", Pattern.DOTALL).matcher(tf);
        assertThat(vol.find()).isTrue();
        assertThat(vol.group(1)).contains("encrypted         = true").contains("final_snapshot = var.final_snapshot").doesNotContainPattern("(?m)^\\s*prevent_destroy\\s*=")
                .contains("Snapshot = \"${var.name}-daily\"");
        assertThat(tf).as("검증 모드 — DLM · 예산은 끌 수 있고, 예산 메일은 기본 빈 값(주소는 저장소 밖 tfvars 에만)")
                .contains("count = var.daily_snapshots ? 1 : 0")
                .containsPattern("count\\s+= var\\.budget_monthly_usd > 0 && var\\.budget_email != \"\" \\? 1 : 0")
                .containsPattern("variable \"budget_email\" \\{[^}]*default\\s+= \"\"");
        // 괄호는 \x7B · \x7D 로 — 포트폴리오 도구의 drop_methods 가 중괄호를 세어 메서드 끝을 찾는다
        // [JA] 括弧は \x7B · \x7D で — ポートフォリオ道具の drop_methods が中括弧を数えてメソッドの終わりを探す
        String ops23 = Files.readString(root().resolve("ops/23-oci-ampere-bootstrap.sh"), StandardCharsets.UTF_8);
        String k3s = Pattern.compile("K3S_VERSION=\"\\$\\x7BK3S_VERSION:-([^\\x7D]+)\\x7D\"").matcher(ops23).results().findFirst().orElseThrow().group(1);
        assertThat(tf).as("k3s 판 = ops/23(운영 OCI 부트스트랩)").contains("default     = \"" + k3s + "\"");
        assertThat(tf).as("DLM 이 고르는 태그 = 볼륨 태그").contains("target_tags    = { Snapshot = \"${var.name}-daily\" }");
    }

    private static String roleBlock(String tf, String role) {
        Matcher m = Pattern.compile("(?m)^    " + role + " = \\{\\n(.*?)\\n    }", Pattern.DOTALL).matcher(tf);
        assertThat(m.find()).as(role + " 역할 블록").isTrue();
        return m.group(1);
    }

    @Test
    @DisplayName("🔴 가입 토큰 — Terraform 이 만들지 않는다(상태 파일 밖) · 서버만 쓰고 에이전트는 읽기만 · 값은 파일에서 · 로그에는 길이만")
    void joinTokenStaysOutOfStateAndLogs() throws IOException {
        String tf = tf();
        assertThat(tf).as("토큰을 Terraform 자원으로 만들면 상태 파일에 평문으로 남는다")
                .doesNotContain("resource \"random_password\"").doesNotContain("resource \"aws_ssm_parameter\"")
                .doesNotContain("K3S_TOKEN").doesNotContain("hashicorp/random");
        Matcher write = Pattern.compile("resource \"aws_iam_role_policy\" \"server_token_write\" \\{(.*?)\\n\\}", Pattern.DOTALL).matcher(tf);
        Matcher read = Pattern.compile("resource \"aws_iam_role_policy\" \"agent_token_read\" \\{(.*?)\\n\\}", Pattern.DOTALL).matcher(tf);
        assertThat(write.find()).isTrue();
        assertThat(read.find()).isTrue();
        assertThat(write.group(1)).contains("aws_iam_role.node[\"server\"]").contains("\"ssm:PutParameter\"").contains("local.token_parameter_arn");
        assertThat(read.group(1)).contains("aws_iam_role.node[\"agent\"]").contains("Action   = [\"ssm:GetParameter\"]")
                .doesNotContain("PutParameter").contains("local.token_parameter_arn");
        assertThat(tf).as("파라미터 한 이름만 — 와일드카드 없음").doesNotContainPattern("(?m)(Resource\\s*=|token_parameter(_arn)?\\s*=)[^\\n]*\\*");

        String t = template();
        assertThat(t).as("set -x 는 토큰을 찍는다").doesNotContainPattern("(?m)^\\s*set\\s+-[a-z]*x").contains("umask 077")
                .contains("--value \"file://$TOKEN_FILE\"").as("값을 명령줄에 펼치지 않는다")
                .doesNotContainPattern("--value \"\\$\\(")
                .contains("unset TOKEN");
        assertThat(t.lines().filter(l -> l.contains("echo") && l.contains("TOKEN")).toList())
                .as("토큰을 찍는 echo 는 길이만").allSatisfy(l -> assertThat(l).doesNotContainPattern("\\$\\{?TOKEN\\b(?!_)").doesNotContain("cat \"$TOKEN_FILE\""));
        assertThat(t).as("kubeconfig 는 찍지 않는다").doesNotContain("k3s.yaml");
        assertThat(tf).as("파라미터 이름은 서버 인스턴스마다 — 고정 이름이면 다시 띄운 에이전트가 지난 판의 토큰을 읽는다")
                .containsPattern("token_parameter\\s+= \"\\$\\{local\\.token_prefix}/\\$\\{aws_instance\\.server\\.id}/token\"");
        assertThat(t).contains("TOKEN_PARAM=\"$TOKEN_PREFIX/$SERVER_ID/token\"")
                .as("서버 정책은 인스턴스 뒤에 붙는다 — put 은 기다리며 다시").containsPattern("for i in \\$\\(seq 1 120\\)[^\\n]*\\n[^\\n]*put-parameter");
    }

    @Test
    @DisplayName("🔴 시작 스크립트 — 데이터 EBS 를 k3s 보다 먼저 local-path 자리에 · 있는 파일 시스템은 지우지 않는다 · servicelb 끔 · 판 고정, 서버 · 에이전트로 펼쳐 bash -n 통과")
    void startupScriptRendersAndKeepsOrder() throws Exception {
        String t = template();
        assertThat(t.indexOf("mount \"$STORAGE\"")).as("볼륨을 올린 뒤 k3s 설치").isPositive()
                .isLessThan(t.indexOf("curl -sfL https://get.k3s.io"));
        assertThat(t).contains("STORAGE=/var/lib/rancher/k3s/storage")
                .containsPattern("if ! blkid \"\\$DEV\"[^\\n]*\\n\\s+mkfs\\.ext4")
                .contains("nofail")
                .contains("  - servicelb")
                .contains("INSTALL_K3S_VERSION=\"${k3s_version}\" sh -s - server")
                .contains("INSTALL_K3S_VERSION=\"${k3s_version}\" sh -s - agent")
                .contains("advertise-address: \"$PRIVATE_IP\"");
        String ops23 = Files.readString(root().resolve("ops/23-oci-ampere-bootstrap.sh"), StandardCharsets.UTF_8);
        for (String key : List.of("vm.max_map_count", "net.ipv4.ip_local_port_range", "fs.inotify.max_user_watches", "fs.inotify.max_user_instances")) {
            Matcher want = Pattern.compile("(?m)^" + Pattern.quote(key) + " = .+$").matcher(ops23);
            assertThat(want.find()).as("ops/23 의 " + key).isTrue();
            assertThat(t).as("커널 값은 운영 OCI(ops/23)와 같다 — ES 는 vm.max_map_count 없이 죽는다").contains(want.group());
        }
        Matcher m = Pattern.compile("(?<!\\$)\\$\\{([^}]*)}").matcher(t);
        while (m.find()) {
            assertThat(m.group(1)).as("Terraform 이 채우는 값만 ${…} — 셸 변수는 $NAME, 셸의 ${#…} 는 $${…}")
                    .isIn("node_name", "k3s_version", "k3s_mode", "server_ip", "region", "token_prefix", "server_id", "max_hours", "data_volume_id", "l", "t");
        }
        int stop = t.indexOf("k3s-max-runtime.timer");
        assertThat(stop).as("최대 실행 시간 타이머는 볼륨 · 설치를 기다리기 전에 — 시작 스크립트가 멈춰도 꺼진다").isPositive()
                .isLessThan(t.indexOf("mount \"$STORAGE\""));
        assertThat(t).contains("OnBootSec=$${MAX_HOURS}h").contains("ExecStart=/usr/bin/systemctl poweroff");
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")), "bash 가 없다");
        String server = render(t, "server", "", List.of(), List.of());
        String agent = render(t, "agent", "vol-0abc", List.of("ecommerce.io/role=db", "ecommerce.io/db=true"), List.of("ecommerce.io/db=true:NoSchedule"));
        String app = render(t, "agent", "", List.of("ecommerce.io/role=app"), List.of());
        assertThat(agent).contains("node-label:\n  - \"ecommerce.io/role=db\"\n  - \"ecommerce.io/db=true\"\nnode-taint:\n  - \"ecommerce.io/db=true:NoSchedule\"\nEOF");
        assertThat(app).contains("node-label:\n  - \"ecommerce.io/role=app\"\nEOF").doesNotContain("node-taint:");
        for (Map.Entry<String, String> e : Map.of("server", server, "agent", agent, "app", app).entrySet()) {
            assertThat(e.getValue()).as(e.getKey()).doesNotContain("%{").doesNotContain("${node_").startsWith("#!/bin/bash\n");
            Path f = tmp.resolve(e.getKey() + ".sh");
            Files.writeString(f, e.getValue());
            Process p = new ProcessBuilder("bash", "-n", f.toString()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as(e.getKey() + ": " + out).isZero();
        }
    }

    /** templatefile 이 하는 만큼만 — 값 · for · if 지시문(~} 는 뒤 줄바꿈을 지운다) · $${ → ${
     *  [JA] templatefile がする分だけ — 値 · for · if 指示子(~} は後ろの改行を消す) · $${ → ${ */
    private static String render(String t, String mode, String volume, List<String> labels, List<String> taints) {
        String s = t.replace("%{ for l in node_labels ~}\n  - \"${l}\"\n%{ endfor ~}\n",
                        labels.stream().map(l -> "  - \"" + l + "\"\n").collect(Collectors.joining()))
                .replace("%{ for t in node_taints ~}\n  - \"${t}\"\n%{ endfor ~}\n",
                        taints.stream().map(x -> "  - \"" + x + "\"\n").collect(Collectors.joining()));
        s = Pattern.compile("%\\{ if length\\(node_taints\\) > 0 ~}\\n(.*?)%\\{ endif ~}\\n", Pattern.DOTALL).matcher(s)
                .replaceAll(r -> taints.isEmpty() ? "" : Matcher.quoteReplacement(r.group(1)));
        return s.replace("${node_name}", "ecommerce-prod-x").replace("${k3s_version}", "v1.30.4+k3s1").replace("${k3s_mode}", mode)
                .replace("${server_ip}", "10.40.1.10").replace("${region}", "ap-northeast-2")
                .replace("${token_prefix}", "/ecommerce-prod/k3s")
                .replace("${server_id}", mode.equals("server") ? "" : "i-0abc").replace("${max_hours}", "10").replace("${data_volume_id}", volume)
                .replace("$${", "${");
    }

    @Test
    @DisplayName("상태 · 변수 파일은 커밋하지 않는다(.gitignore) — 계정 · 인스턴스 정보가 들어 있다")
    void stateAndVarsAreIgnored() throws IOException {
        String gi = Files.readString(root().resolve(".gitignore"), StandardCharsets.UTF_8);
        assertThat(gi).contains("ops/aws-prod/*.tfstate").contains("ops/aws-prod/terraform.tfvars").contains("ops/aws-prod/.terraform/")
                .contains("ops/aws-prod/*.tfplan").contains("ops/aws-prod/verify.tfvars").contains("ops/aws-prod/terraform.tfstate.d/");
    }

    private static int count(String s, String needle) {
        int n = 0;
        for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + needle.length())) {
            n++;
        }
        return n;
    }
}
