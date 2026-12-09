package com.project.delivery_service.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.project.delivery_service.carrier.CarrierAdapter;
import com.project.delivery_service.carrier.SeventeenTrackCarrierAdapter;

/**
 * 우체국(KOREA_POST)은 17TRACK 으로 조회한다(docs/108 §8-3-19) — 실제 설정 클래스를 띄워 본다.
 * 예전 전용 어댑터는 공식 API 와 다른 추측 형식이었고, 공식 API 는 HTTP 만이라(키 평문 · egress 443 만) 쓰지 않는다.
 *
 * <p>[JA] 韓国郵便は 17TRACK で照会する — 実際の設定クラスで確かめる。
 */
@DisplayName("택배사 설정 — 우체국은 17TRACK 국내 키")
class CarrierConfigKoreaPostTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(ObjectMapper.class)
            .withUserConfiguration(CarrierConfig.class)
            .withPropertyValues("delivery.carriers.simulated.enabled=false");

    @Test
    @DisplayName("🔴 KOREA_POST 어댑터는 17TRACK 'ePOST(Domestic)' 11054 — 다른 택배사도 모두 17TRACK")
    void koreaPostGoesThrough17Track() {
        runner.run(ctx -> {
            Map<String, CarrierAdapter> adapters = ctx.getBeansOfType(CarrierAdapter.class);
            CarrierAdapter post = adapters.values().stream()
                    .filter(a -> "KOREA_POST".equals(a.carrierCode())).findFirst().orElseThrow();
            assertThat(post).isInstanceOf(SeventeenTrackCarrierAdapter.class);
            assertThat(((SeventeenTrackCarrierAdapter) post).carrierKey()).isEqualTo(11054);
            assertThat(adapters.values()).allMatch(a -> a instanceof SeventeenTrackCarrierAdapter);
            assertThat(adapters.values()).extracting(CarrierAdapter::carrierCode)
                    .containsExactlyInAnyOrder("KOREA_POST", "YAMATO", "SAGAWA", "JAPAN_POST");
        });
    }

    @Test
    @DisplayName("키 번호는 설정으로 바꿀 수 있다(17TRACK 이 번호를 바꾸면 배포 없이)")
    void keyIsConfigurable() {
        runner.withPropertyValues("delivery.carriers.seventeen-track.keys.korea-post=11051").run(ctx ->
                assertThat(ctx.getBeansOfType(CarrierAdapter.class).values().stream()
                        .filter(a -> "KOREA_POST".equals(a.carrierCode()))
                        .map(a -> ((SeventeenTrackCarrierAdapter) a).carrierKey()).findFirst())
                        .contains(11051));
    }
}
