package com.project.catalog_service.validation;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.project.catalog_service.service.ProductImportService;
import com.project.catalog_service.controller.ContentAdminController;
import com.project.catalog_service.service.BannerService;
import com.project.catalog_service.service.EventScheduler;
import com.project.catalog_service.service.EventService;
import com.project.catalog_service.service.HomeSectionService;
import com.project.catalog_service.service.HomeViewCache;
import com.project.catalog_service.service.NoticeService;
import com.project.catalog_service.service.ProductService;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 배너 링크 모양이 틀렸을 때의 <b>상태 코드</b> 회귀 시험.
 *
 * <p>🐛 예전에는 {@code PUT /banners/{id}} 가 모양이 틀린 링크에 <b>404</b> 를 돌려줬다. 서비스의
 * {@code SafeLinks.check} 가 던지는 {@code IllegalArgumentException} 과 "없는 배너" 가 같은 타입이라,
 * 컨트롤러의 {@code catch (IllegalArgumentException e) -> notFound(e)} 가 둘을 구별하지 못했다.
 * 관리자 화면에는 "찾을 수 없습니다" 가 떠서 무엇이 틀렸는지 알 수 없었다(POST 는 처음부터 400 이었다).
 *
 * <p>{@code @SafeLink} 가 DTO 에 붙은 뒤로는 요청이 컨트롤러에 들어오기 전에 걸러져 <b>400</b> 이 된다 —
 * 서비스는 아예 불리지 않는다.
 *
 * <p>[JA] リンクの形が不正なときの状態コードの回帰テスト。以前は PUT が 404 を返していた。
 */
@DisplayName("배너 링크 모양 — PUT 도 400(예전에는 404)")
class BannerLinkStatusTest {

    private final BannerService bannerService = mock(BannerService.class);
    private final EventService eventService = mock(EventService.class);

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new ContentAdminController(
            bannerService,
            mock(NoticeService.class),
            mock(HomeSectionService.class),
            mock(HomeViewCache.class),
            mock(ProductImportService.class),
            mock(ProductService.class),
            eventService,
            mock(EventScheduler.class))).build();

    private static String body(String linkUrl) {
        return "{\"title\":\"행사\",\"imageUrl\":\"https://img.example/x.png\",\"linkUrl\":\"" + linkUrl + "\"}";
    }

    @Test
    @DisplayName("PUT 은 400 — 없는 배너(404)와 섞이지 않는다")
    void putRejectsBadLinkWith400() throws Exception {
        mvc.perform(put("/api/content/admin/banners/7").contentType(MediaType.APPLICATION_JSON)
                .content(body("javascript:alert(1)")))
                .andExpect(status().isBadRequest());
        // 입구에서 걸렸으므로 서비스까지 가지 않는다 — 가면 404 가 될 수 있다.
        // [JA] 入口で弾かれたのでサービスまで行かない — 行けば 404 になりうる。
        verify(bannerService, never()).update(anyLong(), any());
    }

    @Test
    @DisplayName("POST 도 400 — 예전부터 400 이었고 그대로다")
    void postRejectsBadLinkWith400() throws Exception {
        mvc.perform(post("/api/content/admin/banners").contentType(MediaType.APPLICATION_JSON)
                .content(body("//evil.example")))
                .andExpect(status().isBadRequest());
        verify(bannerService, never()).create(any());
    }

    @Test
    @DisplayName("기획전 링크도 같은 규칙 — PUT 400")
    void eventPutRejectsBadLink() throws Exception {
        mvc.perform(put("/api/content/admin/events/3").contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"행사\",\"linkUrl\":\"javascript:alert(1)\"}"))
                .andExpect(status().isBadRequest());
        verify(eventService, never()).update(anyLong(), any());
    }
}
