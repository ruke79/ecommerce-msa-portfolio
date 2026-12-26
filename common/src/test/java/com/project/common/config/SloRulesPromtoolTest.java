package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.utility.DockerImageName;

/**
 * 경보 규칙을 운영과 같은 Prometheus 판(v2.53.0)의 promtool 로 — 문법 검사 + 단위 시험(observability/tests/slo-rules.test.yml):
 * SLO 소진율 경보가 5% 오류 · 50% 느림에서 울리고, 예산 안 · 요청이 적을 때 · 관리자 경로에서는 울리지 않는다. 컨슈머 지연도.
 *
 * <p>Docker Hub 가 막히면 {@code PROMETHEUS_IMAGE=mirror.gcr.io/prom/prometheus:v2.53.0}(같은 이미지).
 *
 * <p>[JA] 警報ルールを本番と同じ版の promtool で — 文法検査 + 単体テスト。
 */
@Tag("containers")
@DisplayName("SLO · 경보 규칙 — promtool check · test (docs/91)")
class SloRulesPromtoolTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    private static String promtool(String... args) {
        String image = System.getenv().getOrDefault("PROMETHEUS_IMAGE", "prom/prometheus:v2.53.0");
        try (GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse(image)
                .asCompatibleSubstituteFor("prom/prometheus"))
                .withFileSystemBind(repoRoot().resolve("observability").toString(), "/o", BindMode.READ_ONLY)
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("promtool"))
                .withCommand(args)
                .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(5)))) {
            c.start();
            return c.getLogs();
        }
    }

    @Test
    @DisplayName("🔴 promtool check rules — 문법 · 템플릿이 맞다")
    void rulesAreValid() {
        assertThat(promtool("check", "rules", "/o/alert-rules.yml")).contains("SUCCESS");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 소진율 · 컨슈머 지연 경보가 울릴 때만 울린다")
    void burnRateAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/slo-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — JVM: GC 부담 10% 가 10분 · GC 뒤 힙 90% 가 15분 · 힙 90%(잠깐 튄 GC 는 조용, docs/91 §4-3)")
    void jvmAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/jvm-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 14일 예산: 80% 면 절반 경보만 · 120% 면 소진 · 요청이 적으면 조용(10분 간격 15일)")
    void budgetAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/slo-budget.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 신뢰성 1단계(docs/93 ③): 아웃박스 발행 지연 5분이 10분 · 그 지표 없음 1시간 · 재고 예약 fail-open 15분 3건(한 건 · NaN 은 조용)")
    void reliabilityAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/reliability-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 인증(보안 감사 A4): 로그인 해제 확인 fail-open 15분 20건(느린 응답 몇 건 · 401 로 막은 revoked 는 조용)")
    void authAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/auth-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 매일 트래픽 시험(ops/70 · docs/106): 성공 26시간 없음 · 멈춤 · p99 가 7일 중앙값의 1.3 배로 두 실행(한 번 튄 날 · 50ms 아래는 조용)")
    void dailyLoadAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/daily-load-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 매일 합성 고객 여정(ops/80 · docs/133): 기대와 다른 단계 · 도중 멈춤이면 울림 · 모두 기대대로면 조용 · 성공 26시간 없음")
    void syntheticJourneyAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/synthetic-journey-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — PG 스탠바이(k8s/91 · ops/65): 지표 낡음 · 스트리밍 끊김 · 지연 · 슬롯 WAL 절반 · 슬롯 유실, 슬롯이 없으면 조용")
    void pgStandbyAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/pg-standby-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — ES 상품 검색(docs/112): 폴백 비율 5% · 10분 5건 이상만(깊은 쪽 · 드문 실패는 조용), 색인 대기열 15분 멈춤")
    void esSearchAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/es-search-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 결제 원장 대사(docs/127 P2): 균형 · 어긋남 · 원장 없음은 하나라도 있으면(첫 회차 전 NaN · 0 은 조용), 대사가 26시간 멈추면")
    void ledgerAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/ledger-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 금전 · 메시지 소실(docs/124 §4): DLT 한 건 · 이중 결제 · 아웃박스 행 FAILED · 수동 환불 · 결제 대사 15분 · 사가 멈춤 10분 · 다음 달 파티션 1시간(자동 환불 · 조용한 토픽은 조용)")
    void paymentAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/payment-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 바탕 · 전달(docs/124 §6): 지표가 통째로 없음 10분(그때 ServiceDown 은 못 운다) · 5xx 9% · 경보 전달 실패 · 백업 48시간 · WAL 아카이빙(방금 성공한 백업은 조용)")
    void platformAlertsFireOnlyWhenTheyShould() {
        assertThat(promtool("test", "rules", "/o/tests/platform-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }

    @Test
    @DisplayName("🔴 promtool test rules — 공용 Redis Sentinel(docs/119 §5): 주 바뀜 10분 · 복제 0 이 5분 · Sentinel 둘 아래 2분, 지표가 없거나 처음 생길 때는 조용")
    void redisHaAlerts() {
        assertThat(promtool("test", "rules", "/o/tests/redis-ha-rules.test.yml")).contains("SUCCESS").doesNotContain("FAILED");
    }
}
