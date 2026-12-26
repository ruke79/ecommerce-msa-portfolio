package com.project.common.config;

import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Boot 4 판 올림 1단계(docs/104 §3) — HTTP 변환기가 Jackson 2 매퍼를 쓰게 하는 기본값.
 *
 * <p>Boot 4 의 기본 JSON 은 Jackson 3 이다. 서비스 코드 · 캐시 · Kafka · Feign 이 아직 Jackson 2({@code com.fasterxml})라
 * 변환기만 Jackson 3 이면 같은 응답이 다른 모양이 된다(긴 id 를 문자열로 내는 모듈 · 날짜 · null 원시값 규칙이 빠진다).
 * yml 이 아니라 여기 두는 까닭: application-common.yml 은 프로필 파일에서만 import 돼 시험 슬라이스(@WebMvcTest)에는
 * 실리지 않는다. 가장 낮은 우선순위라 서비스 설정 · 환경 변수가 덮어쓸 수 있다. Jackson 3 로 옮기면 지운다.
 *
 * <p>[JA] Boot 4 へのバージョンアップ第 1 段階 — HTTP 変換器が Jackson 2 のマッパーを使う既定値。yml でなくここに置くのは、
 * application-common.yml がプロファイルのファイルからしか import されずテストのスライスに載らないため。最も低い優先度。
 * Jackson 3 に移ったら消す。
 */
public class Jackson2Defaults implements EnvironmentPostProcessor, Ordered {

    static final String PROPERTY = "spring.http.converters.preferred-json-mapper";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment.getPropertySources().addLast(new MapPropertySource("jackson2Defaults", Map.of(PROPERTY, "jackson2")));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
