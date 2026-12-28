package com.project.order_service.config;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import com.project.order_service.payment.portone.PortOneGateway;
import com.project.order_service.payment.portone.PortOneV2PaymentGateway;
import com.project.order_service.payment.portone.PortOneV2WebhookVerifier;

import lombok.extern.slf4j.Slf4j;

/**
 * 포트원 배선 — <b>V2 만</b>({@code api.portone.io}).
 *
 * <pre>
 *   portone.enabled = false  (기본) 붙이지 않는다 — 결제수단 목록에도 안 뜬다
 *                   = true   API Secret 과 웹훅 시크릿이 모두 필요하고, 없으면 기동이 실패한다
 * </pre>
 *
 * <p>Stripe 와 같은 규칙이다. 새로 추가되는 수단이라 기본은 꺼짐이고, <b>켠 뒤에 키가
 * 없으면 기동을 막는다</b> — 반쯤 켜진 상태(목록에는 뜨는데 누르면 500)가 제일 나쁘다.
 *
 * <h3>V1(아임포트)은 지웠다 (2026-12-28, 보안 감사 D9)</h3>
 *
 * <p>V1 웹훅에는 서명이 없어 누구나 부를 수 있었고, "본문을 믿지 않는다" 로만 버텼다. 새 계정은 V2 뿐이고 V1 로 받은
 * 결제도 없어 경로째 지웠다. {@code portone.version} 은 옛 설정({@code v1})이 남은 환경을 <b>기동에서</b> 멈추려고만 읽는다 —
 * 조용히 V2 로 뜨면 키가 맞지 않아 결제할 때에야 드러난다.
 *
 * <p>[JA] V1(アイムポート)は削除した。V1 のウェブフックには署名がなく誰でも呼べたため。portone.version は古い設定(v1)が
 * 残った環境を起動時に止めるためだけに読む。
 */
@Slf4j
@Configuration
@ConditionalOnProperty(name = "portone.enabled", havingValue = "true")
public class PortOneConfig {

    @Value("${portone.version:v2}")
    private String version;

    @Value("${portone.v2.api-base-url:https://api.portone.io}")
    private String apiBaseUrl;

    @Value("${portone.v2.api-secret:}")
    private String apiSecret;

    @Value("${portone.v2.webhook-secret:}")
    private String webhookSecret;

    @Value("${portone.connect-timeout-ms:3000}")
    private int connectTimeoutMs;

    @Value("${portone.read-timeout-ms:5000}")
    private int readTimeoutMs;

    @Bean
    public PortOneGateway portOnePaymentGateway() {
        if (!"v2".equalsIgnoreCase(version)) {
            throw new IllegalStateException("portone.version 은 v2 만 지원합니다: " + version);
        }
        if (apiSecret.isBlank()) {
            throw new IllegalStateException(
                    "portone.enabled=true 인데 PORTONE_V2_API_SECRET 이 비어 있습니다. "
                            + "콘솔 → 결제연동 → API Keys 의 V2 API Secret 을 채우거나 PORTONE_ENABLED=false 로 끄세요.");
        }
        ClientHttpRequestFactory factory = new RestTemplateBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .readTimeout(Duration.ofMillis(readTimeoutMs))
                .buildRequestFactory();
        // 🔒 시크릿은 절대 찍지 않는다. 길이만 — "넘어오긴 했는지" 대조용이다.
        // [JA] 🔒 シークレットは絶対に出力しない。長さだけ — 「渡ってきてはいるか」の照合用だ。
        log.info("포트원 V2 결제 활성화 (endpoint={} apiSecret={}자)", apiBaseUrl, apiSecret.length());
        log.warn("⚠️ 포트원은 키만으로 테스트/실결제를 구분할 수 없습니다 — 채널 설정을 확인하세요.");
        return new PortOneV2PaymentGateway(
                RestClient.builder().baseUrl(apiBaseUrl).requestFactory(factory).build(),
                apiSecret);
    }

    /**
     * 웹훅 서명 검증기 — 포트원을 켜면 <b>언제나</b> 있다. 비밀이 없으면 기동을 막는다: 웹훅은 인증 없이 열린 경로라
     * 서명이 발신자를 증명하는 유일한 근거다.
     *
     * <p>[JA] ウェブフックの署名検証器 — PortOne を有効にすれば必ずある。秘密がなければ起動を止める。
     */
    @Bean
    public PortOneV2WebhookVerifier portOneV2WebhookVerifier() {
        if (webhookSecret.isBlank()) {
            throw new IllegalStateException(
                    "portone.enabled=true 인데 PORTONE_V2_WEBHOOK_SECRET 이 비어 있습니다. "
                            + "콘솔 → 결제연동 → 웹훅에서 엔드포인트를 만들면 나오는 whsec_… 을 채우세요.");
        }
        return new PortOneV2WebhookVerifier(webhookSecret);
    }
}
