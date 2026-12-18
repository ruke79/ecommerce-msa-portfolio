package com.project.catalog_service.repository.jpa.data;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.project.catalog_service.model.Banner;

@Repository
public interface BannerRepository extends JpaRepository<Banner, Long> {

    /**
     * 공개 배너 캐시의 후보 — 공개된 것 가운데 <b>아직 끝나지 않은</b> 것(시작 전 포함), 노출 순서대로. 시작 · 끝 판정은 요청마다
     * 메모리에서 한다({@code BannerService.visible}) — 그래서 캐시가 있어도 노출 시작 · 끝이 늦어지지 않는다. 끝난 기획전은 여기서
     * 빠지므로 수백 개 쌓여도 메모리에 오르지 않는다.
     *
     * <p>[JA] 公開バナーキャッシュの候補 — 公開済みで<b>まだ終わっていない</b>もの(開始前を含む)。開始 · 終了の判定は
     * 要求ごとにメモリで行う — キャッシュがあっても表示の開始 · 終了は遅れない。
     */
    @Query("select b from Banner b where b.published = true "
            + "and (b.endsAt is null or b.endsAt >= :now) "
            + "order by b.sortOrder asc, b.bannerId asc")
    List<Banner> findNotEnded(@Param("now") LocalDateTime now);

    /** 관리자 목록 — 비공개·기간 지난 것까지 전부. */
    // [JA] 管理者一覧 — 非公開・期間切れのものまで全部。
    List<Banner> findAllByOrderBySortOrderAscBannerIdAsc();
}
