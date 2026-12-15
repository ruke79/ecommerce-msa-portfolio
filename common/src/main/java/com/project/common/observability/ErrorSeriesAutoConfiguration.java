package com.project.common.observability;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;

/**
 * {@link PrecreateErrorSeries} 가 붙은 핸들러의 5xx 요청 지표를 기동 때 0 으로 등록한다 — docs/118 §2-5(5단계).
 *
 * <p>태그는 실제 요청이 만드는 것과 <b>하나도 다르지 않아야</b> 한다 — 다르면 미리 만든 시리즈(영원히 0)와 실제 시리즈(사고 중에
 * 태어남)가 따로 놀아 과소 집계가 그대로 남고, 규칙은 둘 다 고르니 <b>조용히</b> 안 고쳐진다. 그래서:
 * <ul>
 *   <li>{@code uri} · {@code method} 는 손으로 적지 않고 핸들러 매핑에 등록된 그 메서드의 실제 패턴 · 메서드에서 읽는다
 *       (요청의 {@code uri} 태그가 바로 그 패턴 문자열이다 — 앞의 {@code /} 유무까지).</li>
 *   <li>{@code exception} · {@code error} 는 {@code none} — 응답으로 돌려준 5xx(직접 · {@code @ExceptionHandler})의 값.</li>
 *   <li>{@code traffic} 은 {@code customer} — 4단계 뒤 SLI 가 읽는 쪽. 2단계 태그를 빼먹으면 이 문제가 그대로 남는다.</li>
 * </ul>
 * 시험 {@code ErrorSeriesTest} 가 실제 Boot 필터를 지난 503 요청이 미리 만든 타이머와 <b>같은 하나</b>로 합쳐지는지 본다.
 *
 * <p>시점: 모든 싱글턴이 만들어진 뒤(핸들러 매핑이 찬 뒤) · 웹 서버가 요청을 받기 전. 끄려면
 * {@code ecommerce.metrics.precreate-error-series.enabled=false}.
 *
 * <p>[JA] {@link PrecreateErrorSeries} のハンドラの 5xx 指標を起動時に 0 で登録する。タグは実際のリクエストと一つも違ってはならない
 *      (違えば系列が二つに分かれ、過少集計が黙って残る)。uri · method はハンドラマッピングから読み、exception · error は none、
 *      traffic は customer。試験 ErrorSeriesTest が実際のリクエストと同じ一本にまとまるかを見る。
 */
@Slf4j
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({ RequestMappingHandlerMapping.class, MeterRegistry.class })
@ConditionalOnProperty(name = "ecommerce.metrics.precreate-error-series.enabled", havingValue = "true", matchIfMissing = true)
public class ErrorSeriesAutoConfiguration {

    @Bean
    SmartInitializingSingleton precreateErrorSeries(ListableBeanFactory beans, ObjectProvider<MeterRegistry> registry, Environment env) {
        return () -> {
            MeterRegistry meters = registry.getIfAvailable();
            if (meters == null) {
                return;
            }
            // 요청 타이머 이름 — TrafficTagAutoConfiguration · Boot 와 같은 설정에서. 관측 규칙 클래스는 import 하지 않는다
            // (TrafficTagTest 가 그 import 를 '자기 규칙을 둔 서비스' 로 막는다).
            // [JA] TrafficTagAutoConfiguration · Boot と同じ設定から名前を読む。規約クラスは import しない(TrafficTagTest が防ぐ)。
            String name = env.getProperty("management.observations.http.server.requests.name", "http.server.requests");
            int n = 0;
            for (RequestMappingHandlerMapping mapping : beans.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
                for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mapping.getHandlerMethods().entrySet()) {
                    PrecreateErrorSeries marker = e.getValue().getMethodAnnotation(PrecreateErrorSeries.class);
                    if (marker == null) {
                        continue;
                    }
                    for (Tags tags : seriesOf(e.getKey(), marker, e.getValue())) {
                        Timer.builder(name).tags(tags).register(meters);
                        n++;
                    }
                }
            }
            if (n > 0) {
                log.info("SLO 경로 5xx 요청 지표 {}개를 0 으로 만들었다(docs/118 §2-5)", n);
            }
        };
    }

    /** 한 핸들러의 미리 만들 시리즈 — 패턴 × 메서드 × 상태. [JA] パターン × メソッド × 状態 */
    static List<Tags> seriesOf(RequestMappingInfo info, PrecreateErrorSeries marker, HandlerMethod handler) {
        Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
        if (methods.isEmpty()) {
            // 메서드를 고르지 않은 매핑은 어느 메서드로 올지 모른다 — 붙이지 말 것. [JA] メソッドを選ばないマッピングには付けない
            throw new IllegalStateException(handler + ": @PrecreateErrorSeries 는 HTTP 메서드를 정한 매핑(@GetMapping · @PostMapping …)에만");
        }
        List<Tags> out = new ArrayList<>();
        for (int status : marker.statuses()) {
            if (status < 500 || status > 599) {
                throw new IllegalStateException(handler + ": @PrecreateErrorSeries 는 5xx 만 — " + status);
            }
            for (String pattern : info.getPatternValues()) {
                for (RequestMethod method : methods) {
                    out.add(Tags.of(
                            "error", "none",
                            "exception", "none",
                            "method", method.name(),
                            "outcome", "SERVER_ERROR",
                            "status", Integer.toString(status),
                            SyntheticTraffic.TAG, SyntheticTraffic.CUSTOMER,
                            // 기본 관측 규칙과 같이 빈 패턴은 "/". [JA] 既定の規約と同じく空のパターンは "/"
                            "uri", pattern.isEmpty() ? "/" : pattern));
                }
            }
        }
        return out;
    }
}
