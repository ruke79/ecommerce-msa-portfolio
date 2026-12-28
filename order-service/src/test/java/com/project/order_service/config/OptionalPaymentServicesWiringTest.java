package com.project.order_service.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import tools.jackson.databind.json.JsonMapper;
import com.project.order_service.payment.portone.PortOneGateway;
import com.project.order_service.payment.portone.PortOneV2WebhookVerifier;
import com.project.order_service.payment.stripe.StripeCheckoutGateway;
import com.project.order_service.payment.stripe.StripeWebhookVerifier;
import com.project.order_service.service.BankTransferService;
import com.project.order_service.service.OrderCacheService;
import com.project.order_service.service.OrderDataService;
import com.project.order_service.service.PortOnePaymentService;
import com.project.order_service.service.StripePaymentService;

/**
 * 선택 결제수단의 서비스 빈은 <b>스위치를 따라간다.</b>
 *
 * <h3>🐛 끄면 기동이 실패했다</h3>
 *
 * <p>{@code StripeConfig}·{@code PortOneConfig} 는 {@code *.enabled=true} 일 때만 게이트웨이를
 * 만든다. 그런데 그 게이트웨이를 생성자로 받는 {@code StripePaymentService}·
 * {@code PortOnePaymentService} 에는 조건이 없었다. 결과: 둘 다 끈 클러스터 기본값에서
 * order-service 가 "No qualifying bean of type StripeCheckoutGateway" 로 <b>기동조차 못
 * 했고</b>, 배포 스크립트는 롤아웃 타임아웃 → 자동 복귀 → 옛 파드가 Running 이라 성공처럼
 * 보였다. 단위 테스트는 전부 통과했다 — 이 종류의 버그는 <b>컨텍스트를 띄워야만</b> 드러난다.
 *
 * <p>여기서는 전체 컨텍스트 대신 서비스 둘만 올려 조건을 고정한다. 의존은 전부 모의다 —
 * 검증 대상은 배선이지 동작이 아니다.
 *
 * <p>[JA] 選択式決済手段のサービス Bean は<b>スイッチに従う。</b>
 *
 * <h3>🐛 無効にすると起動が失敗した</h3>
 *
 * <p>{@code StripeConfig}・{@code PortOneConfig} は {@code *.enabled=true}
 * のときだけゲートウェイを作る。ところがそのゲートウェイをコンストラクタで受け取る {@code
 * StripePaymentService}・{@code PortOnePaymentService} には条件がなかった。結果:
 * 両方を切ったクラスター既定で order-service が "No qualifying bean of type
 * StripeCheckoutGateway" で<b>起動すらできず</b>、デプロイスクリプトはロールアウトタイムアウト → 自動復帰 →
 * 旧 Pod が Running なので成功のように見えた。単体テストはすべて通っていた —
 * この種のバグは<b>コンテキストを立ち上げて初めて</b>現れる。
 *
 * <p>ここではコンテキスト全体の代わりにサービス二つだけを載せて条件を固定する。依存はすべてモック — 検証対象は配線であって動作ではない。
 */
@DisplayName("선택 결제수단 서비스 빈의 조건")
class OptionalPaymentServicesWiringTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(OrderCacheService.class, () -> mock(OrderCacheService.class))
            .withBean(OrderDataService.class, () -> mock(OrderDataService.class))
            // OrderDataService 의 @Autowired 세터(OrderStatusChanger, docs/76)는 목 하위 클래스에도 적용된다 — 빈이 있어야 뜬다.
            // [JA] OrderDataService の @Autowired セッター(OrderStatusChanger、docs/76)
            //      はモックのサブクラスにも適用される — Bean がないと立ち上がらない。
            .withBean(com.project.order_service.service.OrderStatusChanger.class,
                    com.project.order_service.service.OrderStatusChanger::withoutEvents)
            // 원장(docs/127)도 같은 이유 — 둘 다 @Autowired 세터다. [JA] 元帳も同じ理由 — どちらも @Autowired セッター。
            .withBean(com.project.order_service.ledger.OrderLedger.class, () -> com.project.order_service.ledger.OrderLedger.NONE)
            .withBean(BankTransferService.class, () -> mock(BankTransferService.class))
            .withBean(JsonMapper.class, JsonMapper::new)
            .withPropertyValues("frontend.url=https://shop.example")
            .withUserConfiguration(StripePaymentService.class, PortOnePaymentService.class);

    /** 🔴 핵심 가드 — 클러스터 기본값(둘 다 꺼짐)에서 컨텍스트가 뜬다. */
    // [JA] 🔴 核心のガード — クラスター既定(両方無効)でコンテキストが立ち上がる。
    @Test
    @DisplayName("둘 다 꺼진 기본값이면 서비스 빈이 없고 컨텍스트는 뜬다")
    void disabledByDefault() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(StripePaymentService.class);
            assertThat(ctx).doesNotHaveBean(PortOnePaymentService.class);
        });
    }

    @Test
    @DisplayName("stripe.enabled=true 면 Stripe 서비스만 생긴다")
    void stripeOn() {
        runner.withPropertyValues("stripe.enabled=true")
                .withBean(StripeCheckoutGateway.class, () -> mock(StripeCheckoutGateway.class))
                .withBean(StripeWebhookVerifier.class, () -> mock(StripeWebhookVerifier.class))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(StripePaymentService.class);
                    assertThat(ctx).doesNotHaveBean(PortOnePaymentService.class);
                });
    }

    @Test
    @DisplayName("portone.enabled=true 면 포트원 서비스만 생긴다")
    void portOneOn() {
        runner.withPropertyValues("portone.enabled=true")
                .withBean(PortOneGateway.class, () -> mock(PortOneGateway.class))
                .withBean(PortOneV2WebhookVerifier.class, () -> mock(PortOneV2WebhookVerifier.class))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(PortOnePaymentService.class);
                    assertThat(ctx).doesNotHaveBean(StripePaymentService.class);
                });
    }

    /** 🔒 서명 검증기가 없으면 뜨지 않는다 — 검증 없는 웹훅이 조용히 열리지 않게(보안 감사 D9). */
    // [JA] 🔒 署名の検証器がなければ起動しない — 検証なしの Webhook が黙って開かないように。
    @Test
    @DisplayName("🔒 포트원을 켰는데 웹훅 검증기가 없으면 기동이 막힌다")
    void portOneWithoutVerifierFails() {
        runner.withPropertyValues("portone.enabled=true")
                .withBean(PortOneGateway.class, () -> mock(PortOneGateway.class))
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    /** 켰는데 게이트웨이가 없으면 — 그건 설정 오류이고 기동이 막혀야 한다(반쯤 켜진 상태 금지). */
    // [JA] 有効にしたのにゲートウェイがなければ — それは設定エラーで、起動が止まるべきである(半分有効な状態は禁止)。
    @Test
    @DisplayName("켰는데 게이트웨이가 없으면 기동이 막힌다")
    void enabledWithoutGatewayFails() {
        runner.withPropertyValues("stripe.enabled=true")
                .run(ctx -> assertThat(ctx).hasFailed());
    }
}
