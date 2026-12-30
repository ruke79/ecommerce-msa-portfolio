package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * RDS 장애 전환 비교(docs/144) — ops/aws-rds-failover 의 Terraform 이 잴 것을 재고, 그 밖의 문을 열지 않는지.
 *
 * <p>지키는 것: ① RDS 는 Multi-AZ · 바깥 공개 없음 · 마스터 비밀번호는 RDS 가 Secrets Manager 에(상태 파일에 값 없음) · 측정 중 자동 판 올림 없음
 * ② 바깥에서 들어오는 규칙 0 — RDS 5432 는 탐침의 보안 그룹에서만, SSH 없음 ③ 잊었을 때의 안전망 둘(RDS 멈춤 예약 · 탐침 전원 끔 — 끌 수 없다, 1 ~ 24시간)
 * ④ 탐침 EC2 는 저장소의 pg-write-probe-host.sh 를 그대로 싣는다 · 시작 스크립트는 비밀 값을 다루지 않는다 ⑤ 상태 · 변수 파일은 커밋하지 않는다.
 * [JA] Multi-AZ · 非公開 · マスターパスワードは Secrets Manager · 外からの受信 0 · 安全網 2 つ(1 ~ 24 時間) · プローブはリポジトリのスクリプト · 状態ファイルはコミットしない。
 */
@DisplayName("ops/aws-rds-failover — RDS Multi-AZ 전환 비교 Terraform (docs/144)")
class AwsRdsFailoverTerraformTest {

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static Path dir() {
        return root().resolve("ops/aws-rds-failover");
    }

    private static String read(String rel) throws IOException {
        return Files.readString(dir().resolve(rel), StandardCharsets.UTF_8);
    }

    /** 주석 줄을 뺀 모든 .tf — 주석의 낱말에 걸리지 않게. */
    // [JA] コメント行を除いたすべての .tf — コメントの語に引っかからないように。
    private static String allTf() throws IOException {
        try (Stream<Path> s = Files.list(dir())) {
            return s.filter(p -> p.toString().endsWith(".tf")).sorted().map(p -> {
                try {
                    return Files.readString(p, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).flatMap(String::lines).filter(l -> !l.trim().startsWith("#")).collect(Collectors.joining("\n"));
        }
    }

    private static boolean has(String text, String regex) {
        return Pattern.compile(regex, Pattern.MULTILINE).matcher(text).find();
    }

    @Test
    @DisplayName("RDS 는 Multi-AZ · 비공개 · 비밀번호는 RDS 관리 · 자동 판 올림 없음 · 운영과 같은 PostgreSQL 16 · Graviton")
    void rdsShape() throws IOException {
        String rds = read("rds.tf");
        assertThat(has(rds, "^\\s*multi_az\\s+= true$")).as("Multi-AZ 가 아니면 전환할 대기가 없다").isTrue();
        assertThat(has(rds, "^\\s*publicly_accessible\\s+= false$")).isTrue();
        assertThat(has(rds, "^\\s*manage_master_user_password = true")).as("비밀번호를 상태 파일에 두지 않는다").isTrue();
        assertThat(has(rds, "^\\s*password\\s*=")).as("비밀번호를 적지 않는다").isFalse();
        assertThat(has(rds, "^\\s*auto_minor_version_upgrade = false$")).as("재는 동안 스스로 재시작하지 않게").isTrue();
        assertThat(has(rds, "^\\s*storage_encrypted\\s+= true$")).isTrue();
        assertThat(rds).contains("subnet_ids = aws_subnet.private[*].id");
        String vars = read("variables.tf");
        assertThat(has(vars, "variable \"db_engine_version\"[\\s\\S]*?default\\s+= \"16\"")).as("운영 주 DB 와 같은 주 판").isTrue();
        assertThat(has(vars, "variable \"db_instance_class\"[\\s\\S]*?default\\s+= \"db\\.t4g\\.micro\"")).isTrue();
        String net = read("network.tf");
        assertThat(has(net, "resource \"aws_subnet\" \"private\" \\{\\s*count\\s+= 2")).as("Multi-AZ 의 서브넷 그룹은 AZ 둘").isTrue();
        assertThat(net).contains("availability_zone = data.aws_availability_zones.up.names[count.index]");
        assertThat(allTf()).as("NAT 는 RDS 보다 비싸다 — 만들지 않는다").doesNotContain("aws_nat_gateway");
    }

    @Test
    @DisplayName("바깥에서 들어오는 규칙 0 — RDS 5432 는 탐침 보안 그룹에서만 · SSH 키 없음 · IMDSv2")
    void noInbound() throws IOException {
        String all = allTf();
        // 들어오는 규칙은 하나 — RDS 가 탐침에서 받는 것뿐
        // [JA] 受信ルールは 1 つ — RDS がプローブから受けるものだけ
        assertThat(Pattern.compile("resource \"aws_vpc_security_group_ingress_rule\"").matcher(all).results().count()).isEqualTo(1);
        String sec = read("security.tf");
        assertThat(has(sec, "resource \"aws_vpc_security_group_ingress_rule\" \"rds_from_probe\" \\{[^}]*referenced_security_group_id = aws_security_group\\.probe\\.id[^}]*from_port\\s+= 5432[^}]*to_port\\s+= 5432"))
                .isTrue();
        assertThat(has(sec, "rds_from_probe \\{[^}]*cidr_ipv4")).as("대역으로 열지 않는다").isFalse();
        assertThat(all).doesNotContain("ingress {").doesNotContain("key_name").doesNotContain("from_port   = 22");
        String probe = read("probe.tf");
        assertThat(has(probe, "http_tokens\\s+= \"required\"")).isTrue();
        // 탐침은 비밀 하나만 읽는다(와일드카드 아님)
        // [JA] プローブはシークレット 1 つだけ読む(ワイルドカードではない)
        assertThat(sec).contains("Resource = aws_db_instance.this.master_user_secret[0].secret_arn");
        assertThat(sec).doesNotContain("Resource = \"*\"");
    }

    @Test
    @DisplayName("안전망 둘 — 만든 뒤 N 시간에 RDS 멈춤 예약 · 탐침은 부팅 뒤 N 시간에 전원 끔(1 ~ 24, 끌 수 없다)")
    void safetyNets() throws IOException {
        String vars = read("variables.tf");
        assertThat(has(vars, "variable \"max_runtime_hours\"[\\s\\S]*?default\\s+= 8[\\s\\S]*?var\\.max_runtime_hours >= 1 && var\\.max_runtime_hours <= 24"))
                .isTrue();
        String sch = read("schedule.tf");
        assertThat(sch).contains("timeadd(plantimestamp(), \"${var.max_runtime_hours}h\")");
        assertThat(sch).contains("arn:aws:scheduler:::aws-sdk:rds:stopDBInstance");
        assertThat(sch).contains("DbInstanceIdentifier = aws_db_instance.this.identifier");
        assertThat(has(sch, "Action = \\[\"rds:StopDBInstance\"\\], Resource = aws_db_instance\\.this\\.arn")).as("멈추기만 — 지우기 권한 없음").isTrue();
        assertThat(sch).contains("ignore_changes = [schedule_expression]");
        // 예산은 주소가 있을 때만
        // [JA] 予算はアドレスがあるときだけ
        assertThat(sch).contains("count        = var.budget_monthly_usd > 0 && var.budget_email != \"\" ? 1 : 0");

        String t = read("templates/probe-host.sh.tftpl");
        assertThat(t).contains("MAX_HOURS=\"${max_hours}\"").contains("OnBootSec=$${MAX_HOURS}h")
                .contains("ExecStart=/usr/bin/systemctl poweroff").contains("systemctl enable --now pg-probe-max-runtime.timer");
        assertThat(t.indexOf("pg-probe-max-runtime.timer")).as("전원 끔 예약은 설치보다 먼저 — 설치가 실패해도 꺼진다")
                .isLessThan(t.indexOf("dnf install"));
        assertThat(read("probe.tf")).contains("instance_initiated_shutdown_behavior = \"stop\"").contains("max_hours  = var.max_runtime_hours");
    }

    @Test
    @DisplayName("탐침 EC2 는 저장소의 pg-write-probe-host.sh 를 싣는다 · 시작 스크립트는 주소와 ARN 만(비밀 값 없음)")
    void probeHost() throws IOException {
        String probe = read("probe.tf");
        assertThat(probe).contains("probe_b64  = base64encode(file(\"${path.module}/../tools/pg-write-probe-host.sh\"))");
        assertThat(Files.isRegularFile(root().resolve("ops/tools/pg-write-probe-host.sh"))).isTrue();
        String t = read("templates/probe-host.sh.tftpl");
        assertThat(t).contains("PGHOST=${db_host}").contains("PROBE_SECRET_ARN=${secret_arn}").contains("/usr/local/bin/pg-write-probe-host");
        assertThat(t).doesNotContain("get-secret-value").doesNotContain("PGPASSWORD");
        // 템플릿의 Terraform 자리는 probe.tf 가 넘기는 다섯뿐 — 셸 변수를 ${…} 로 쓰면 templatefile 이 깨진다
        // [JA] テンプレートの Terraform 変数は probe.tf が渡す 5 つだけ — シェル変数を ${…} で書くと templatefile が壊れる
        var used = Pattern.compile("(?<!\\$)\\$\\{([a-z0-9_]+)}").matcher(t).results().map(m -> m.group(1)).collect(Collectors.toSet());
        assertThat(used).containsExactlyInAnyOrder("max_hours", "region", "db_host", "secret_arn", "probe_b64");
        assertThat(probe).contains("/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64");
        // dnf 로 psql 을 까는 데 550 ~ 650MB — nano(512MB)는 OOM 으로 죽어 탐침이 뜨지 않는다(docs/144 §4-1)
        // [JA] dnf で psql を入れるのに 550 ~ 650MB — nano(512MB)は OOM で落ち、プローブが起動しない(docs/144 §4-1)
        String vars = read("variables.tf");
        assertThat(has(vars, "variable \"probe_instance_type\"[^}]*default\\s+= \"t4g\\.small\"")).as("설치가 되는 크기").isTrue();
        assertThat(vars).as("nano · micro 는 plan 에서 거절").contains("!can(regex(\"\\\\.(nano|micro)$\", var.probe_instance_type))");
        assertThat(has(read("terraform.tfvars.example"), "^probe_instance_type = \"t4g\\.small\"$")).isTrue();
    }

    @Test
    @DisplayName("상태 · 변수 · 잠금 파일은 커밋하지 않는다 · 예시 파일에 주소 없음")
    void gitignore() throws IOException {
        String gi = Files.readString(root().resolve(".gitignore"), StandardCharsets.UTF_8);
        for (String p : new String[] { "ops/aws-rds-failover/.terraform/", "ops/aws-rds-failover/.terraform.lock.hcl",
                "ops/aws-rds-failover/*.tfstate", "ops/aws-rds-failover/*.tfstate.*", "ops/aws-rds-failover/terraform.tfvars",
                "ops/aws-rds-failover/*.tfplan" }) {
            assertThat(gi.lines()).as(p).contains(p);
        }
        assertThat(read("terraform.tfvars.example")).contains("budget_email       = \"\"").doesNotContain("@");
    }
}
