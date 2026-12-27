package com.project.common.json;

import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.project.common.config.Jackson3Defaults;

import tools.jackson.databind.json.JsonMapper;

/**
 * 서비스가 운영에서 쓰는 JSON 매퍼를 시험에 준다 — Boot 의 자동 설정 + {@link Jackson3Defaults}. 손으로 변환기를 짜는 시험
 * ({@code standaloneSetup} · 문맥 러너)이 맨 매퍼로 돌면 날짜 · 생성자 찾기가 운영과 달라 틀린 초록이 난다.
 * [JA] サービスが本番で使う JSON マッパーをテストに渡す — Boot の自動設定 + {@link Jackson3Defaults}。変換器を手で組むテストが素のマッパーで
 * 動くと、日付 · コンストラクターの検出が本番と違い、誤った緑になる。
 */
public final class ServiceJson {

    /** 서비스의 Jackson 설정 — 러너 · 문맥에 줄 꼴({@code "키=값"}). [JA] サービスの Jackson 設定 — ランナー · コンテキストに渡す形。 */
    public static final String[] PROPERTIES = Jackson3Defaults.PROPERTIES.entrySet().stream()
            .map(e -> e.getKey() + "=" + e.getValue()).toArray(String[]::new);

    private ServiceJson() {
    }

    public static JsonMapper mapper() {
        // 문맥은 닫지 않는다 — Boot 의 매퍼는 빈 공장을 쥔 처리기(SpringBeanHandlerInstantiator)를 쓰므로, 닫힌 문맥의 매퍼는
        // 생성자를 찾지 못해 멀쩡한 형을 '읽지 못한다' 고 한다. [JA] コンテキストは閉じない — 閉じるとマッパーがコンストラクターを見つけられない。
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        TestPropertyValues.of(PROPERTIES).applyTo(context);
        context.register(JacksonAutoConfiguration.class);
        context.refresh();
        return context.getBean(JsonMapper.class);
    }
}
