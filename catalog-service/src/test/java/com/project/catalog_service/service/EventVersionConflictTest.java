package com.project.catalog_service.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.project.catalog_service.dto.EventDtos.EventRequest;
import com.project.catalog_service.model.Event;
import com.project.catalog_service.model.EventStatus;
import com.project.catalog_service.repository.jpa.data.CategoryRepository;
import com.project.catalog_service.repository.jpa.data.EventRepository;
import com.project.catalog_service.repository.jpa.data.ProductRepository;
import com.project.common.domain.exception.StateConflictException;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * 충돌이 409(StateConflictException)로 나간다 — 그대로 두면 관리자 화면에 500 이 뜬다.
 * 실제 DB 에서의 겹침은 {@link EventConcurrentUpdateTest}(컨테이너)가 본다.
 *
 * <p>[JA] 競合は 409 で返す。実 DB での重なりは {@link EventConcurrentUpdateTest} が見る。
 */
@DisplayName("기획전 버전 충돌 — 409 로 알린다")
class EventVersionConflictTest {

    private final EventRepository repository = mock(EventRepository.class);
    private final EventService service = new EventService(
            repository, mock(ProductRepository.class), mock(CategoryRepository.class));

    private Event existing(EventStatus status) {
        Event event = Event.builder().eventId(3L).version(5L).title("원래").slug("sale").status(status).build();
        when(repository.findById(3L)).thenReturn(Optional.of(event));
        return event;
    }

    private static EventRequest request(Long version) {
        return new EventRequest("새 제목", "sale", null, null, null, null, null, null,
                null, null, null, null, null, null, version);
    }

    @Test
    @DisplayName("화면의 버전이 옛것이면 거절하고 아무것도 바꾸지 않는다")
    void staleVersion() {
        Event event = existing(EventStatus.ACTIVE);
        assertThatThrownBy(() -> service.update(3L, request(4L))).isInstanceOf(StateConflictException.class);
        assertThat(event.getTitle()).isEqualTo("원래");
    }

    @Test
    @DisplayName("같은 버전이면 저장한다 · 버전을 안 보내는 옛 화면도 저장한다")
    void currentOrMissingVersion() {
        Event event = existing(EventStatus.ACTIVE);
        service.update(3L, request(5L));
        assertThat(event.getTitle()).isEqualTo("새 제목");
        service.update(3L, request(null));
    }

    @Test
    @DisplayName("저장 · 즉시 종료 · 삭제의 락 실패가 모두 409 가 된다")
    void lockFailureBecomesConflict() {
        doThrow(new OptimisticLockingFailureException("stale")).when(repository).flush();
        existing(EventStatus.ACTIVE);
        assertThatThrownBy(() -> service.update(3L, request(5L))).isInstanceOf(StateConflictException.class);
        assertThatThrownBy(() -> service.endNow(3L)).isInstanceOf(StateConflictException.class);
        existing(EventStatus.DRAFT);
        assertThatThrownBy(() -> service.delete(3L)).isInstanceOf(StateConflictException.class);
    }
}
