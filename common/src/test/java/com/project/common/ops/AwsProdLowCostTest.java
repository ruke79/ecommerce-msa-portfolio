package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * AWS 저가 실험 프로필(ops/aws-prod lowcost, docs/143 §7) — 노드 넷 모양은 그대로 두고 QoS 만 낮춘다.
 * 지키는 것: Spot 은 영구 요청 + 회수 때 멈춤(EBS · 사설 IP 가 남아 같은 노드가 다시 켜진다), t 계열 크레딧은 standard
 * (넘친 CPU 를 따로 내지 않는다), 기본값은 운영 모양 그대로(Spot 없음), 예시는 상한 $130 · 스스로 꺼지는 타이머 · 계속 운영이 아님.
 *
 * <p>[JA] AWS 低価格の実験プロファイル — ノード 4 台の形はそのまま QoS だけ下げる。Spot は永続リクエスト + 回収時は停止、
 * t 系のクレジットは standard、既定値は Spot なし、例は上限 $130 · 自動停止タイマー付き。
 */
@DisplayName("ops/aws-prod 저가 실험 — Spot 은 영구 + 멈춤 · 크레딧 standard · 기본은 온디맨드 · 예시 상한 $130 (docs/143 §7)")
class AwsProdLowCostTest {

    private static Path dir() {
        Path cwd = Paths.get("").toAbsolutePath();
        Path root = cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
        return root.resolve("ops/aws-prod");
    }

    private static String read(String name) throws IOException {
        return Files.readString(dir().resolve(name), StandardCharsets.UTF_8);
    }

    /** 이름 붙은 블록 하나(중괄호 짝을 센다) — resource "aws_instance" "server" { … } */
    /** [JA] 名前付きのブロック一つ(波かっこの対を数える)*/
    private static String block(String text, String header) {
        int start = text.indexOf(header);
        assertThat(start).as("블록 " + header).isGreaterThanOrEqualTo(0);
        int depth = 0;
        for (int i = text.indexOf('{', start); i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') depth++;
            if (c == '}' && --depth == 0) return text.substring(start, i + 1);
        }
        throw new AssertionError("닫히지 않은 블록 " + header);
    }

    @Test
    @DisplayName("노드 두 자원 모두: Spot 은 역할이 spot_roles 에 있을 때만 · persistent + stop, t 계열은 cpu_credits = var.burstable_credits")
    void nodesSpotAndCredits() throws IOException {
        String nodes = read("nodes.tf");
        String vars = read("variables.tf");
        for (String[] r : new String[][] {
                {"resource \"aws_instance\" \"server\"", "\"server\"", "var.nodes.server.instance_type"},
                {"resource \"aws_instance\" \"agent\"", "each.value.role", "each.value.instance_type"}}) {
            String b = block(nodes, r[0]);
            assertThat(b).as(r[0] + " Spot 조건")
                    .contains("for_each = contains(var.spot_roles, " + r[1] + ") ? [1] : []");
            assertThat(b).contains("market_type = \"spot\"")
                    .contains("spot_instance_type             = \"persistent\"")
                    .contains("instance_interruption_behavior = \"stop\"");
            // 회수 때 terminate 면 루트 · 사설 IP 가 사라지고 노드가 새로 붙는다 — 상태 노드가 갈 곳을 잃는다
            // [JA] 回収時に terminate だとルート · 私設 IP が消え、ノードが新しく参加する — 状態ノードが行き場を失う
            assertThat(b).doesNotContain("\"terminate\"").doesNotContain("\"hibernate\"");
            assertThat(b).as(r[0] + " 크레딧")
                    .contains("for_each = startswith(" + r[2] + ", \"t\") ? [1] : []")
                    .contains("cpu_credits = var.burstable_credits");
        }
        // 기본값 = 운영 모양 그대로(Spot 없음) · 크레딧 standard
        // [JA] 既定値 = 本番の形のまま(Spot なし)· クレジット standard
        String spot = block(vars, "variable \"spot_roles\"");
        assertThat(spot).containsPattern("default\\s*=\\s*\\[\\]");
        String credits = block(vars, "variable \"burstable_credits\"");
        assertThat(credits).containsPattern("default\\s*=\\s*\"standard\"");
    }

    @Test
    @DisplayName("lowcost 예시: 넷 모두 t4g · Spot · standard, 스스로 꺼짐 > 0, 예산 ≤ $130, 지울 때 스냅숏 남기지 않음, lowcost.tfvars 는 gitignore")
    void lowcostExample() throws IOException {
        String ex = read("lowcost.tfvars.example");
        for (String role : new String[] {"server", "db", "data", "state"}) {
            assertThat(ex).as(role).containsPattern("(?m)^\\s*" + role + "\\s*=\\s*\\{ instance_type = \"t4g\\.");
        }
        assertThat(ex).containsPattern("(?m)^spot_roles\\s*=\\s*\\[\"server\", \"db\", \"data\", \"state\"\\]");
        assertThat(ex).containsPattern("(?m)^burstable_credits\\s*=\\s*\"standard\"");
        assertThat(ex).containsPattern("(?m)^final_snapshot\\s*=\\s*false");
        Matcher hours = Pattern.compile("(?m)^max_runtime_hours\\s*=\\s*(\\d+)").matcher(ex);
        assertThat(hours.find()).isTrue();
        assertThat(Integer.parseInt(hours.group(1))).as("잊어도 꺼지는 타이머").isBetween(1, 72);
        Matcher budget = Pattern.compile("(?m)^budget_monthly_usd\\s*=\\s*(\\d+)").matcher(ex);
        assertThat(budget.find()).isTrue();
        assertThat(Integer.parseInt(budget.group(1))).as("예산 상한").isBetween(1, 130);
        assertThat(ex).as("주소는 예시에 적지 않는다").containsPattern("(?m)^budget_email\\s*=\\s*\"\"");
        assertThat(ex).as("계속 운영이 아님을 머리에").contains("常時運用しない");
        String gi = Files.readString(dir().getParent().getParent().resolve(".gitignore"), StandardCharsets.UTF_8);
        assertThat(gi).containsPattern("(?m)^ops/aws-prod/lowcost\\.tfvars$");
    }
}
