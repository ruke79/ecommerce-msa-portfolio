package com.project.catalog_service.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.project.catalog_service.dto.EventDtos.EventRequest;
import com.project.catalog_service.model.Event;
import com.project.catalog_service.model.EventStatus;
import com.project.catalog_service.repository.jpa.data.CategoryRepository;
import com.project.catalog_service.repository.jpa.data.EventRepository;
import com.project.catalog_service.repository.jpa.data.ProductRepository;
import com.project.catalog_service.service.EventService;
import com.project.catalog_service.util.SafeLinks;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기획전 링크도 서비스 층의 {@code SafeLinks.check} 가 남아 있는지 — 이유는 {@link BannerLinkServiceGuardTest} 와 같다.
 *
 * <p>배너 등록만 시험이 지키고 있어, 기획전의 등록 · 수정에서 호출을 빼도 아무 시험도 실패하지 않았다.
 *
 * <p>[JA] 企画展のリンクも、サービス層の {@code SafeLinks.check} が残っているかを見る
 * (登録 · 更新の呼び出しを外しても、どのテストも失敗しなかった)。
 */
@DisplayName("기획전 링크 — 서비스 층의 검증 · 정규화는 그대로 남는다")
class EventLinkServiceGuardTest {

    private final EventRepository repository = mock(EventRepository.class);
    private final EventService service = new EventService(
            repository, mock(ProductRepository.class), mock(CategoryRepository.class));

    private static EventRequest request(String linkUrl) {
        return new EventRequest("제목", "sale", null, null, linkUrl, null, null, null,
                null, null, null, null, null, null, null);
    }

    private String created(String linkUrl) {
        when(repository.save(any(Event.class))).thenAnswer(i -> i.getArgument(0));
        return service.create(request(linkUrl)).linkUrl();
    }

    private Event existing() {
        Event event = Event.builder().title("원래").slug("sale").linkUrl("/old").status(EventStatus.DRAFT).build();
        when(repository.findById(3L)).thenReturn(Optional.of(event));
        return event;
    }

    @Test
    @DisplayName("등록 — 앞뒤 공백을 뗀 값이 저장된다")
    void createStrips() {
        assertThat(created("  /sale  ")).isEqualTo("/sale");
    }

    @Test
    @DisplayName("등록 — 공백뿐이면 null")
    void createBlankBecomesNull() {
        assertThat(created("   ")).isNull();
    }

    @Test
    @DisplayName("등록 — 컨트롤러를 거치지 않아도 거절하고 저장하지 않는다")
    void createRejectsWithoutHttpLayer() {
        assertThatThrownBy(() -> service.create(request("javascript:alert(1)")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(SafeLinks.MESSAGE);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("수정 — 앞뒤 공백을 뗀다")
    void updateStrips() {
        Event event = existing();
        service.update(3L, request("  /sale  "));
        assertThat(event.getLinkUrl()).isEqualTo("/sale");
    }

    @Test
    @DisplayName("수정 — 공백뿐이면 null")
    void updateBlankBecomesNull() {
        Event event = existing();
        service.update(3L, request("   "));
        assertThat(event.getLinkUrl()).isNull();
    }

    @Test
    @DisplayName("수정 — 거절하고 원래 링크가 남는다")
    void updateRejectsWithoutHttpLayer() {
        Event event = existing();
        assertThatThrownBy(() -> service.update(3L, request("javascript:alert(1)")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(SafeLinks.MESSAGE);
        assertThat(event.getLinkUrl()).isEqualTo("/old");
    }
}
