package com.project.catalog_service.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.project.catalog_service.dto.ContentDtos.BannerRequest;
import com.project.catalog_service.model.Banner;
import com.project.catalog_service.repository.jpa.data.BannerRepository;
import com.project.catalog_service.service.BannerService;
import com.project.catalog_service.util.SafeLinks;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;

/**
 * 서비스 층의 {@code SafeLinks.check} 가 남아 있는지 — {@link SafeLink} 가 그것을 <b>대신하지 않는다</b>.
 *
 * <p>애노테이션은 HTTP 로 들어오는 요청만 본다. 일괄 등록 · 배치 · 다른 서비스처럼 컨트롤러를 거치지 않는
 * 경로에서는 서비스의 호출이 유일한 방어선이고, 이 링크는 홈을 여는 모든 방문자에게 그려진다(저장형 XSS).
 *
 * <p>그리고 {@code check} 는 판정만 하지 않는다 — <b>값을 다듬는다</b>: 앞뒤 공백을 떼고, 빈 값을
 * {@code null} 로 바꾼다. 애노테이션만 남기고 이 호출을 빼면 {@code "  /sale  "} 이 그대로 저장되고
 * 공백만 있는 값이 빈 문자열로 남아 화면이 {@code <a href="   ">} 를 그린다.
 *
 * <p>[JA] サービス層の {@code SafeLinks.check} が残っているか — アノテーションはそれを置き換えない
 * (HTTP を経ない経路の防御線であり、値の正規化も兼ねる)。
 */
@DisplayName("배너 링크 — 서비스 층의 검증 · 정규화는 그대로 남는다")
class BannerLinkServiceGuardTest {

    private final BannerRepository repository = mock(BannerRepository.class);
    private final BannerService service = new BannerService(repository);

    private static BannerRequest request(String linkUrl) {
        return new BannerRequest("제목", "https://img.example/x.png", linkUrl, 0, false, null, null);
    }

    private Banner saved(String linkUrl) {
        when(repository.save(any(Banner.class))).thenAnswer(i -> i.getArgument(0));
        service.create(request(linkUrl));
        ArgumentCaptor<Banner> captor = ArgumentCaptor.forClass(Banner.class);
        verify(repository).save(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("앞뒤 공백을 뗀 값이 저장된다 — 애노테이션은 값을 다듬지 않는다")
    void stripsBeforeSaving() {
        assertThat(saved("  /sale  ").getLinkUrl()).isEqualTo("/sale");
    }

    @Test
    @DisplayName("공백뿐이면 null — 빈 문자열을 저장하면 화면이 href=\"   \" 를 그린다")
    void blankBecomesNull() {
        assertThat(saved("   ").getLinkUrl()).isNull();
    }

    @Test
    @DisplayName("컨트롤러를 거치지 않아도 막는다 — 서비스에서 바로 거절")
    void rejectsWithoutHttpLayer() {
        assertThatThrownBy(() -> service.create(request("javascript:alert(1)")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 수정은 save 를 부르지 않는다(변경 감지) — 조회된 엔티티에 남은 값을 본다. */
    // [JA] 更新は save を呼ばない（変更検知）— 取得したエンティティに残った値を見る。
    private Banner existing() {
        Banner banner = Banner.builder().title("원래").imageUrl("https://img.example/x.png").linkUrl("/old").build();
        when(repository.findById(7L)).thenReturn(Optional.of(banner));
        return banner;
    }

    @Test
    @DisplayName("수정도 앞뒤 공백을 뗀다")
    void updateStrips() {
        Banner banner = existing();
        service.update(7L, request("  /sale  "));
        assertThat(banner.getLinkUrl()).isEqualTo("/sale");
    }

    @Test
    @DisplayName("수정에서 공백뿐이면 null — 링크를 지우는 요청이다")
    void updateBlankBecomesNull() {
        Banner banner = existing();
        service.update(7L, request("   "));
        assertThat(banner.getLinkUrl()).isNull();
    }

    @Test
    @DisplayName("수정도 서비스에서 바로 거절하고 원래 링크가 남는다")
    void updateRejectsWithoutHttpLayer() {
        Banner banner = existing();
        assertThatThrownBy(() -> service.update(7L, request("javascript:alert(1)")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(SafeLinks.MESSAGE);
        assertThat(banner.getLinkUrl()).isEqualTo("/old");
    }
}
