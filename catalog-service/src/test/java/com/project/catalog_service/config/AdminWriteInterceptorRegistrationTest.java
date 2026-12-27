package com.project.catalog_service.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockServletContext;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * 🔒 catalog 의 유일한 역할 검사가 실제로 걸려 있다(보안 감사 B3).
 *
 * <p>{@code AdminWriteInterceptorTest} 는 인터셉터를 <b>직접</b> 부르거나 손으로 끼워 넣어, 운영 설정({@code WebMvcConfig})에서 등록이
 * 빠져도 초록이다. 여기서는 그 설정 그대로 디스패처를 띄워 요청을 보낸다. 등록이 {@code /api/**} 이므로 컨트롤러가 그 밖의 경로를
 * 쓰면 검사가 닿지 않는다 — 그것도 본다.
 *
 * <p>[JA] catalog で唯一の権限チェックが実際に掛かっている。既存のテストはインターセプターを直接呼ぶので、運用設定から登録が抜けても
 * 緑のままだった。ここでは設定そのままでディスパッチャーを立てる。コントローラーが {@code /api/**} の外を使わないことも見る。
 */
@DisplayName("AdminWriteInterceptor 등록 — 운영 설정 그대로")
class AdminWriteInterceptorRegistrationTest {

    @Configuration
    @EnableWebMvc
    @Import({WebMvcConfig.class, AdminWriteInterceptor.class})
    static class Web {

        @Bean
        EdgeCacheHeaders edgeCacheHeaders() {
            return new EdgeCacheHeaders(true, Duration.ofSeconds(30), Duration.ofSeconds(30));
        }

        @Bean
        Probe probe() {
            return new Probe();
        }
    }

    /** 모든 경로를 받는다 — 막히지 않으면 200. [JA] すべてのパスを受ける — 止められなければ 200 */
    @RestController
    static class Probe {
        @RequestMapping("/**")
        String any() {
            return "reached";
        }
    }

    @Test
    @DisplayName("🔴 쓰기는 신원 없으면 401 · 손님이면 403 · 관리자만 통과, 관리자 읽기와 내부 경로도 손님은 403")
    void registeredOnEveryApiPath() throws Exception {
        try (AnnotationConfigWebApplicationContext ctx = new AnnotationConfigWebApplicationContext()) {
            ctx.setServletContext(new MockServletContext());
            ctx.register(Web.class);
            ctx.refresh();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(ctx).build();

            for (String path : List.of("/api/product", "/api/category/subcategory", "/api/content/admin/banners", "/api/brand-new/x")) {
                for (HttpMethod m : List.of(HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE)) {
                    mvc.perform(request(m, path)).andExpect(status().isUnauthorized());
                    mvc.perform(request(m, path).header("User-Id", "42").header("User-Role", "ROLE_USER"))
                            .andExpect(status().isForbidden());
                    mvc.perform(request(m, path).header("User-Id", "1").header("User-Role", "ROLE_ADMIN"))
                            .andExpect(status().isOk());
                }
            }
            for (String path : List.of("/api/content/admin/notices", "/api/internal/stock/reservations")) {
                mvc.perform(get(path).header("User-Id", "42").header("User-Role", "ROLE_USER")).andExpect(status().isForbidden());
            }
            // 반대 방향 — 공개 읽기와 내부 호출은 막지 않는다. [JA] 逆方向 — 公開の読み取りと内部呼び出しは止めない
            mvc.perform(get("/api/product/products")).andExpect(status().isOk());
            mvc.perform(post("/api/internal/stock/reservations")).andExpect(status().isOk());
        }
    }

    @Test
    @DisplayName("🔴 catalog 의 모든 핸들러가 /api/ 아래다 — 밖이면 역할 검사가 닿지 않는다")
    void everyHandlerIsUnderApi() throws Exception {
        ClassPathScanningCandidateComponentProvider scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        List<String> outside = new ArrayList<>();
        int handlers = 0;
        for (var bean : scan.findCandidateComponents("com.project.catalog_service")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            if (type.isMemberClass()) {
                continue;   // 시험 안의 가짜 컨트롤러. [JA] テスト内の偽コントローラー
            }
            RequestMapping onType = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping.class);
            String[] bases = onType == null || onType.path().length == 0 ? new String[] {""} : onType.path();
            for (Method method : type.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null) {
                    continue;
                }
                handlers++;
                for (String base : bases) {
                    for (String path : mapping.path().length == 0 ? new String[] {""} : mapping.path()) {
                        String full = ("/" + base + "/" + path).replaceAll("/+", "/");
                        if (!full.startsWith("/api/")) {
                            outside.add(type.getSimpleName() + "." + method.getName() + " " + full);
                        }
                    }
                }
            }
        }
        assertThat(handlers).as("핸들러를 읽었다").isGreaterThan(30);
        assertThat(outside).as("/api/ 밖의 경로 — WebMvcConfig 의 등록 범위가 덮지 않는다").isEmpty();
    }
}
