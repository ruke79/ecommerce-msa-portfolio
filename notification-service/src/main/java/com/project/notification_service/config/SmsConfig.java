package com.project.notification_service.config;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.notification_service.sms.HttpSmsSender;
import com.project.notification_service.sms.LoggingSmsSender;
import com.project.notification_service.sms.SmsSender;
import com.project.notification_service.sms.SolapiSmsSender;

import lombok.extern.slf4j.Slf4j;

/**
 * 발송기 선택.
 *
 * <p><b>기본값이 로깅 발송기인 것은 의도적이다.</b> SMS 는 건당 과금이고 되돌릴 수 없다.
 * 설정이 덜 된 채 배포됐을 때 "아무 문자도 안 나간다"가 "모르는 사이 요금이 나간다"보다 낫다.
 * 실제 발송은 {@code notification.sms.provider=http} 로 명시해야 켜진다.
 * <p>[JA] 送信器の選択。
 * <b>既定がロギング送信器なのは意図的である。</b> SMS は件数課金で取り消せない。
 * 設定が不完全なままデプロイされたとき「何も送られない」方が「知らないうちに料金が発生する」よりましである。
 * 実際の送信は {@code notification.sms.provider=http} を明示して初めて有効になる。
 */
@Slf4j
@Configuration
public class SmsConfig {

    @Value("${notification.sms.provider:logging}")
    private String provider;

    @Value("${notification.sms.http.url:}")
    private String url;

    @Value("${notification.sms.http.auth-header:Authorization}")
    private String authHeader;

    @Value("${notification.sms.http.auth-value:}")
    private String authValue;

    @Value("${notification.sms.http.from:}")
    private String from;

    @Value("${notification.sms.http.to-field:to}")
    private String toField;

    @Value("${notification.sms.http.text-field:text}")
    private String textField;

    @Value("${notification.sms.http.from-field:from}")
    private String fromField;

    @Value("${notification.sms.http.timeout-ms:5000}")
    private long timeoutMs;

    // 솔라피(docs/24 §9-1) — 요청마다 HMAC 서명이라 http 발송기로는 안 된다(SolapiSmsSender).
    // [JA] ソラピ(docs/24 §9-1) — 要求ごとに HMAC 署名なので http 送信器では使えない(SolapiSmsSender)。
    @Value("${notification.sms.solapi.base-url:https://api.solapi.com}")
    private String solapiBaseUrl;

    @Value("${notification.sms.solapi.api-key:}")
    private String solapiApiKey;

    @Value("${notification.sms.solapi.api-secret:}")
    private String solapiApiSecret;

    @Value("${notification.sms.solapi.intl-to-format:significant}")
    private String solapiIntlToFormat;

    @Bean
    public SmsSender smsSender(ObjectMapper objectMapper) {
        if ("solapi".equalsIgnoreCase(provider)) {
            return solapi(objectMapper);
        }
        if (!"http".equalsIgnoreCase(provider)) {
            log.warn("SMS 발송기: logging (실제로 발송하지 않습니다). "
                    + "실제 발송은 notification.sms.provider=solapi 또는 http 로 켜세요.");
            return new LoggingSmsSender();
        }

        // 설정이 반쯤 된 상태로 실제 발송을 켜면, 매 발송이 실패하며 알림만 쌓인다.
        // 여기서 막고 이유를 분명히 알린다.
        // [JA] 設定が半端な状態で実送信を有効にすると、毎回の送信が失敗して通知だけが溜まる。
        //      ここで止めて理由をはっきり知らせる。
        if (url.isBlank() || from.isBlank()) {
            throw new IllegalStateException(
                    "notification.sms.provider=http 이지만 url 또는 from 이 비어 있습니다. "
                    + "한국에서는 from 이 사전 등록된 발신번호여야 합니다.");
        }

        // 위 검사는 **비어 있는 값**만 잡는다. 안 채운 값(REPLACE_ME…)은 통과한다 —
        // 메일 쪽에서 실제로 그렇게 새서 가입 확인 메일이 조용히 버려졌다(Placeholders 참조).
        // 여기서는 요금이 걸려 있어 더 나쁘다: 게이트웨이 주소가 자리 표시자면 매 발송이
        // 실패하며 알림만 쌓이고, 주소가 우연히 유효하면 엉뚱한 곳으로 나간다.
        // [JA] 上の検査は**空の値**しか捕まえない。埋めていない値(REPLACE_ME…)は通過する —
        //      メール側で実際にそうして漏れ、登録確認メールが黙って捨てられた(Placeholders 参照)。
        //      ここは料金が絡むのでさらに悪い: ゲートウェイのアドレスがプレースホルダーなら毎回の送信が
        //      失敗して通知だけが溜まり、アドレスがたまたま有効なら見当違いの所へ送られる。
        Placeholders.rejectUnfilled("notification.sms.provider=http", Placeholders.pairs(
                "notification.sms.http.url (SMS_API_URL)", url,
                "notification.sms.http.auth-value (SMS_AUTH_VALUE)", authValue,
                "notification.sms.http.from (SMS_FROM)", from));

        log.info("SMS 발송기: http → {} (실제 발송, 요금이 발생합니다)", url);
        return new HttpSmsSender(
                new HttpSmsSender.HttpConfig(url, authHeader, authValue, from,
                        toField, textField, fromField, Duration.ofMillis(timeoutMs)),
                objectMapper);
    }

    /**
     * 솔라피 — 키 · 비밀 · 발신번호(한국은 사전 등록 번호)가 모두 있어야 켜진다. 반쯤 된 설정으로 켜면
     * 매 발송이 401 · 발신번호 미등록으로 영구 실패하며 인증번호가 하나도 안 나간다 — 기동에서 막는다.
     * [JA] キー · シークレット · 発信番号が揃わなければ起動を止める。
     */
    SmsSender solapi(ObjectMapper objectMapper) {
        if (solapiApiKey.isBlank() || solapiApiSecret.isBlank() || from.isBlank()) {
            throw new IllegalStateException(
                    "notification.sms.provider=solapi 이지만 SOLAPI_API_KEY · SOLAPI_API_SECRET · SMS_FROM 중 비어 있는 것이 있습니다. "
                    + "SMS_FROM 은 솔라피에 등록한 발신번호여야 합니다.");
        }
        Placeholders.rejectUnfilled("notification.sms.provider=solapi", Placeholders.pairs(
                "notification.sms.solapi.api-key (SOLAPI_API_KEY)", solapiApiKey,
                "notification.sms.solapi.api-secret (SOLAPI_API_SECRET)", solapiApiSecret,
                "notification.sms.http.from (SMS_FROM)", from));
        SolapiSmsSender.IntlNumberFormat intl = SolapiSmsSender.IntlNumberFormat.parse(solapiIntlToFormat);
        log.info("SMS 발송기: solapi → {} (실제 발송, 요금이 발생합니다 · 해외 번호 형식 {})", solapiBaseUrl, intl);
        return new SolapiSmsSender(
                new SolapiSmsSender.SolapiConfig(solapiBaseUrl, solapiApiKey, solapiApiSecret, from, intl,
                        Duration.ofMillis(timeoutMs)),
                objectMapper);
    }
}
