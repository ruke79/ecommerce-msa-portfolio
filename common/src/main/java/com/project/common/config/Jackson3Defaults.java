package com.project.common.config;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Jackson 3 전환 2단계(docs/104 §2-3) — HTTP 변환기가 쓰는 Jackson 3 매퍼({@code JsonMapper})를 Jackson 2 때와 같은 모양으로 맞추는 기본값.
 *
 * <p>Boot 4 의 기본 JSON 은 Jackson 3 이고 기본값이 다르다(날짜 · 속성 순서 · null 원시값 · 생성자 찾기). Boot 의 'Jackson 2 때의 기본값'
 * 스위치만으로는 같아지지 않는다 — 그 스위치는 생성자 매개변수 이름 찾기를 끄고(Boot 3 의 Jackson 2 에는 ParameterNamesModule 이 있었다),
 * Lombok {@code @Builder} 만 있는 형의 패키지 전용 생성자를 쓰지 않으며, 생성자 인자를 앞에 정렬한다. 아래 넷으로 열두 모듈의 모든 형이
 * 같은 JSON 을 내고 읽는다(전환 때 모듈마다 견줬다 — docs/104 §2-3).
 *
 * <p>yml 이 아니라 여기 두는 까닭: application-common.yml 은 프로필 파일에서만 import 돼 시험 슬라이스(@WebMvcTest)에는 실리지 않는다.
 * 가장 낮은 우선순위라 서비스 설정 · 환경 변수가 덮어쓸 수 있다.
 *
 * <p>[JA] Jackson 3 移行の第 2 段階 — HTTP 変換器が使う Jackson 3 のマッパーを Jackson 2 の頃と同じ形に合わせる既定値。Boot の
 * 「Jackson 2 の既定値」スイッチだけでは同じにならない(コンストラクター引数名の検出を切る · パッケージプライベートのコンストラクターを
 * 使わない · コンストラクター引数を前に並べる)。yml でなくここに置くのは、テストのスライスに載らないため。最も低い優先度。
 */
public class Jackson3Defaults implements EnvironmentPostProcessor, Ordered {

    /** 시험 도우미(ServiceJson)도 이 값을 읽는다 — 한 곳. [JA] テストの補助(ServiceJson)もこの値を読む — 一か所。 */
    public static final Map<String, Object> PROPERTIES = properties();

    private static Map<String, Object> properties() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("spring.jackson.use-jackson2-defaults", "true");
        // 스위치가 끄는 것을 다시 켠다 — 어노테이션 없는 생성자로 읽던 형들 [JA] スイッチが切るものを戻す
        p.put("spring.jackson.mapper.detect-parameter-names", "true");
        // 생성자 인자를 앞에 두지 않는다 — Jackson 2 는 선언 순서 그대로 냈다 [JA] コンストラクター引数を前に置かない
        p.put("spring.jackson.mapper.sort-creator-properties-first", "false");
        // Lombok @Builder 만 있는 형의 생성자는 패키지 전용이다 — Jackson 2 는 그것으로 읽었다 [JA] @Builder だけの型のコンストラクターはパッケージプライベート
        p.put("spring.jackson.visibility.creator", "non_private");
        return Map.copyOf(p);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment.getPropertySources().addLast(new MapPropertySource("jackson3Defaults", PROPERTIES));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
