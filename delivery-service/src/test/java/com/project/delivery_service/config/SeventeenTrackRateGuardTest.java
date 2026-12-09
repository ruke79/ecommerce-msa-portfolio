package com.project.delivery_service.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 17TRACK 초당 상한(계정 단위 초당 3)을 파드가 늘어도 넘지 않는다 — 파드마다의 값({@code rate-per-second} 기본값 · 매니페스트가 덮는 값) ×
 * 파드 최대 수(k8s/70 HPA maxReplicas · Deployment replicas 중 큰 쪽) ≤ 3.
 *
 * <p>🐛 2026-12-07 18:05 UTC 실습: 기본값 1.5 는 평소 파드 둘 기준이었는데, 밀림 비우기의 CPU 로 HPA 가 셋으로 늘려 초당 4.5 가 나갔다 — 모의 서버는
 * 상한을 보지 않아 드러나지 않았고, 진짜 17TRACK 이면 429 였다(docs/108 §8-3-3).
 *
 * <p>[JA] 17TRACK の毎秒上限(アカウント単位で毎秒 3)を Pod が増えても超えない — Pod ごとの値 × Pod の最大数 ≤ 3。以前は 1.5 で、HPA が 3 つに
 *      増やすと毎秒 4.5 だった。
 */
@DisplayName("17TRACK 초당 상한 × 파드 최대 수 ≤ 3")
class SeventeenTrackRateGuardTest {

    static final double ACCOUNT_LIMIT_PER_SECOND = 3.0;

    private static Path root() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("settings.gradle"))) {
            p = p.getParent();
        }
        if (p == null) {
            throw new IllegalStateException("저장소 루트(settings.gradle)를 찾지 못했다");
        }
        return p;
    }

    /** yml 의 {@code rate-per-second: ${DELIVERY_17TRACK_RATE_PER_SECOND:x}} 기본값. */
    // [JA] yml の {@code rate-per-second: ${DELIVERY_17TRACK_RATE_PER_SECOND:x}} のデフォルト値。
    static double ymlDefaultRate(String yml) {
        Matcher m = Pattern.compile("rate-per-second:\\s*\\$\\{DELIVERY_17TRACK_RATE_PER_SECOND:([0-9.]+)}").matcher(yml);
        assertThat(m.find()).as("delivery yml 에 17TRACK rate-per-second 기본값이 없다 — 형식이 바뀌었으면 이 시험을 고친다").isTrue();
        return Double.parseDouble(m.group(1));
    }

    /** k8s/70 의 delivery-service HPA maxReplicas. */
    // [JA] k8s/70 の delivery-service HPA maxReplicas。
    static int hpaMax(String autoscaling) {
        for (String doc : autoscaling.split("(?m)^---")) {
            if (doc.contains("kind: HorizontalPodAutoscaler") && doc.contains("name: delivery-service }")) {
                Matcher m = Pattern.compile("maxReplicas:\\s*(\\d+)").matcher(doc);
                assertThat(m.find()).isTrue();
                return Integer.parseInt(m.group(1));
            }
        }
        throw new AssertionError("k8s/70 에 delivery-service HPA 가 없다");
    }

    /** 매니페스트 · 오버레이가 env 로 덮는 값(따옴표 있든 없든). */
    // [JA] マニフェスト · オーバーレイが env で上書きする値(引用符の有無を問わず)。
    static List<Double> manifestOverrides(Path root) throws IOException {
        List<Double> out = new ArrayList<>();
        Pattern p = Pattern.compile("name:\\s*DELIVERY_17TRACK_RATE_PER_SECOND\\s*[,\\n]\\s*value:\\s*\"?([0-9.]+)");
        for (String dir : List.of("k8s", "k8s-overlays")) {
            try (Stream<Path> files = Files.walk(root.resolve(dir))) {
                for (Path f : files.filter(x -> x.toString().endsWith(".yaml") || x.toString().endsWith(".yml")).toList()) {
                    Matcher m = p.matcher(Files.readString(f));
                    while (m.find()) {
                        out.add(Double.parseDouble(m.group(1)));
                    }
                }
            }
        }
        return out;
    }

    @Test
    @DisplayName("🔴 기본값과 매니페스트가 덮는 값 모두 × delivery 파드 최대 수 ≤ 계정 상한 3")
    void ratePerPodTimesMaxPodsWithinAccountLimit() throws IOException {
        Path root = root();
        int maxPods = Math.max(hpaMax(Files.readString(root.resolve("k8s/70-autoscaling.yaml"))), 2);
        List<Double> rates = new ArrayList<>(manifestOverrides(root));
        rates.add(ymlDefaultRate(Files.readString(root.resolve("delivery-service/src/main/resources/application-local.yml"))));

        for (double rate : rates) {
            assertThat(rate * maxPods).as("파드마다 초당 %s × 파드 최대 %d", rate, maxPods)
                    .isLessThanOrEqualTo(ACCOUNT_LIMIT_PER_SECOND);
        }
    }
}
