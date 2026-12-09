package com.project.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 게이트웨이 유입 제한 전용 Redis(docs/107 §7 H1) — 운영 오버레이(k8s-overlays/local)만 GATEWAY_RATE_LIMITER_REDIS_HOST 를
 * k8s/90 의 ratelimit-redis Service(이름 · 네임스페이스 그대로)로, 베이스 k8s/10 은 빈 값(실습 · 데모에는 그 Redis 가 없을 수 있다 — 닿지
 * 못하면 유입 제한이 fail-open). 주소가 Service 와 어긋나거나 베이스가 값을 갖거나 패치가 빠지면 실패한다.
 * [JA] 本番オーバーレイだけ専用 Redis の Service へ、ベースは空。アドレスが Service とずれる · ベースが値を持つ · パッチが抜けると失敗。
 */
@DisplayName("유입 제한 전용 Redis — 운영만 ratelimit-redis Service 로, 베이스는 공용")
class RateLimiterRedisOverlayTest {

    private static Path root() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @Test
    @DisplayName("🔴 운영 패치의 주소 = k8s/90 ratelimit-redis Service 의 FQDN, 베이스는 빈 값")
    void onlyProductionUsesTheDedicatedRedis() throws Exception {
        String infra = Files.readString(root().resolve("k8s/90-dev-infra.yaml"));
        Matcher svc = Pattern.compile("(?ms)^kind: Service\\s*\\nmetadata:\\s*\\n  name: (ratelimit-redis)\\s*\\n  namespace: (\\S+)").matcher(infra);
        assertThat(svc.find()).as("k8s/90 의 ratelimit-redis Service").isTrue();
        String fqdn = svc.group(1) + "." + svc.group(2) + ".svc.cluster.local";

        Path local = root().resolve("k8s-overlays/local");
        assertThat(Files.readString(local.resolve("kustomization.yaml"))).containsPattern("(?m)^\\s*- path: ratelimit-redis\\.yaml(\\s|$)");
        String patch = Files.readString(local.resolve("ratelimit-redis.yaml"));
        assertThat(patch).contains("kind: ConfigMap").containsPattern("(?m)^  name: ecommerce-config$")
                .contains("GATEWAY_RATE_LIMITER_REDIS_HOST: \"" + fqdn + "\"");

        assertThat(Files.readString(root().resolve("k8s/10-configmap.yaml")))
                .as("베이스는 공용 — 실습 · 데모에 ratelimit-redis 가 없으면 유입 제한이 fail-open")
                .containsPattern("(?m)^  GATEWAY_RATE_LIMITER_REDIS_HOST: \"\"$");
    }
}
