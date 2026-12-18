package com.project.catalog_service.config.redis;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.catalog_service.dto.ContentDtos.BannerSlot;

/**
 * 공개 배너 캐시(banners_cache)의 값이 Redis 를 거쳐 같은 타입 · 같은 값으로 돌아온다 — 꺼낼 때 맵으로 나오면
 * ClassCastException 이고(캐시 실패로 잡혀 DB 로 가므로 화면은 멀쩡하지만 캐시가 아무 일도 안 한다), 시각이 빠지면 예약
 * 배너가 상시로 보인다.
 *
 * <p>[JA] 公開バナーキャッシュの値が Redis を経て同じ型 · 同じ値で戻る — マップで戻ると取り出しで ClassCastException
 * (キャッシュ失敗として DB に行くので画面は正常だが、キャッシュが何もしない)。時刻が落ちると予約バナーが常時表示になる。
 */
@DisplayName("공개 배너 캐시 값 직렬화")
class BannerCacheSerializationTest {

    @Test
    @DisplayName("BannerSlot 목록이 타입 · 기간 그대로 돌아온다")
    void slotsRoundTrip() {
        LocalDateTime start = LocalDateTime.of(2026, 12, 24, 0, 0);
        List<BannerSlot> stored = new ArrayList<>(List.of(
                new BannerSlot(1L, "성탄", "img", "/event/xmas", start, start.plusDays(2)),
                new BannerSlot(2L, "상시", "img2", null, null, null)));

        Object back = RedisCacheConfig.cacheValueSerializer().deserialize(RedisCacheConfig.cacheValueSerializer().serialize(stored));

        assertThat(back).isInstanceOf(List.class);
        List<?> list = (List<?>) back;
        assertThat(list).allSatisfy(o -> assertThat(o).isInstanceOf(BannerSlot.class));
        BannerSlot first = (BannerSlot) list.get(0);
        assertThat(first.title()).isEqualTo("성탄");
        assertThat(first.startsAt()).isEqualTo(start);
        assertThat(first.inPeriod(start.plusDays(1))).isTrue();
        assertThat(((BannerSlot) list.get(1)).endsAt()).isNull();
    }
}
