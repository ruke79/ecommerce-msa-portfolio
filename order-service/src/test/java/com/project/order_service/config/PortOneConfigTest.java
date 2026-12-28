package com.project.order_service.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.project.order_service.payment.portone.PortOneGateway;
import com.project.order_service.payment.portone.PortOneV2PaymentGateway;
import com.project.order_service.payment.portone.PortOneV2WebhookVerifier;

/**
 * 포트원 배선 — V2 만, 켜면 비밀 둘이 모두 있어야 뜬다(보안 감사 D9, docs/49 §5).
 *
 * <p>[JA] PortOne の配線 — V2 のみ。有効にするなら秘密二つがそろわないと起動しない。
 */
@DisplayName("포트원 배선")
class PortOneConfigTest {

    /** 형식만 맞춘 가짜 값(base64). [JA] 形式だけ合わせた偽の値。 */
    private static final String WEBHOOK = "portone.v2.webhook-secret=whsec_dGVzdC1vbmx5LW5vdC1hLXNlY3JldA==";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PortOneConfig.class);

    @Test
    @DisplayName("기본은 꺼짐 — 빈이 없다")
    void offByDefault() {
        runner.run(ctx -> assertThat(ctx).hasNotFailed().doesNotHaveBean(PortOneGateway.class));
    }

    @Test
    @DisplayName("켜면 V2 게이트웨이와 서명 검증기가 함께 생긴다 — 버전을 적지 않아도")
    void onMeansV2WithVerifier() {
        runner.withPropertyValues("portone.enabled=true", "portone.v2.api-secret=test", WEBHOOK).run(ctx -> {
            assertThat(ctx).hasNotFailed().hasSingleBean(PortOneV2WebhookVerifier.class);
            assertThat(ctx.getBean(PortOneGateway.class)).isInstanceOf(PortOneV2PaymentGateway.class);
        });
    }

    @Test
    @DisplayName("🔴 옛 설정(v1)이 남아 있으면 기동이 막힌다 — 조용히 V2 로 뜨지 않는다")
    void v1IsRefused() {
        runner.withPropertyValues("portone.enabled=true", "portone.version=v1", "portone.v2.api-secret=test", WEBHOOK)
                .run(ctx -> assertThat(ctx).getFailure().rootCause().hasMessageContaining("v2 만 지원합니다"));
    }

    @Test
    @DisplayName("🔴 웹훅 비밀이 없으면 기동이 막힌다 — 서명 없는 웹훅을 열지 않는다")
    void webhookSecretIsRequired() {
        runner.withPropertyValues("portone.enabled=true", "portone.v2.api-secret=test")
                .run(ctx -> assertThat(ctx).getFailure().rootCause().hasMessageContaining("PORTONE_V2_WEBHOOK_SECRET"));
    }

    @Test
    @DisplayName("API Secret 이 없으면 기동이 막힌다")
    void apiSecretIsRequired() {
        runner.withPropertyValues("portone.enabled=true", WEBHOOK)
                .run(ctx -> assertThat(ctx).getFailure().rootCause().hasMessageContaining("PORTONE_V2_API_SECRET"));
    }
}
