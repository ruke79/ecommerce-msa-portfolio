package com.project.catalog_service.service;

import java.time.LocalDateTime;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.project.catalog_service.model.Banner;
import com.project.catalog_service.dto.ContentDtos.BannerAdminView;
import com.project.catalog_service.dto.ContentDtos.BannerRequest;
import com.project.catalog_service.dto.ContentDtos.BannerSlot;
import com.project.catalog_service.dto.ContentDtos.BannerView;
import com.project.catalog_service.repository.jpa.data.BannerRepository;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@Transactional(readOnly = true)
public class BannerService {

    /**
     * 공개 배너 후보를 담는 캐시(Redis — 모든 파드가 같은 값을 본다). 관리자가 배너를 바꾸면 커밋 뒤 비운다.
     * [JA] 公開バナー候補のキャッシュ(Redis — 全 Pod が同じ値を見る)。管理者の変更はコミット後に消す。
     */
    static final String CACHE = "banners_cache";
    static final String KEY = "not-ended";

    private final BannerRepository bannerRepository;
    private final CacheManager cacheManager;

    /** 캐시 없이(시험) — 공개 목록을 요청마다 DB 에서 읽는다. ／ [JA] キャッシュなし(テスト)。 */
    public BannerService(BannerRepository bannerRepository) {
        this(bannerRepository, (CacheManager) null);
    }

    @Autowired
    public BannerService(BannerRepository bannerRepository, ObjectProvider<CacheManager> cacheManager) {
        this(bannerRepository, cacheManager.getIfAvailable());
    }

    BannerService(BannerRepository bannerRepository, CacheManager cacheManager) {
        this.bannerRepository = bannerRepository;
        this.cacheManager = cacheManager;
    }

    /**
     * 한 번에 내려보내는 최대 배너 수. 실수로 100개가 공개돼도 홈 화면이 그걸 전부
     * 받아 오지는 않게 한다.
     *
     * <p>[JA] 一度に返す最大バナー数。誤って 100 個が公開されても、ホーム画面がそれを全部受け取ってこないようにする。
     */
    @Value("${content.banner.max-visible:10}")
    private int maxVisible;

    /**
     * 지금 노출되는 배너.
     *
     * <h3>왜 캐시하나</h3>
     * <p>홈을 여는 손님마다 부르는데 값은 관리자가 바꿀 때만 바뀐다. 2026-12-18 실습 프로파일(catalog 1 파드 · 약 400 요청/초)에서
     * 이 경로가 요청마다 DB 질의 하나로 catalog CPU 의 6% 를 썼다(docs/91 §4-2-2).
     *
     * <h3>노출이 늦어지지 않게</h3>
     * <ul>
     * <li>캐시에는 '아직 끝나지 않은 공개 배너' 를 담고, 시작 · 끝 판정은 <b>요청마다 지금 시각으로</b> 한다 — 예약한 기획전은 캐시가
     *     있어도 정각에 뜨고 정각에 내려간다.
     * <li>관리자의 만들기 · 고치기 · 지우기는 <b>커밋 뒤</b> 캐시를 비운다 — 커밋 전에 비우면 그 사이 다른 요청이 옛 값을 다시 담는다.
     *     캐시가 Redis 라 모든 파드가 바로 따라온다.
     * <li>캐시가 실패하면(Redis 멈춤) DB 에서 읽는다 — 지금과 같다.
     * <li>트랜잭션 밖이다(SUPPORTS) — 캐시에 맞으면 DB 커넥션을 잡지 않는다. 읽기 트랜잭션은 시작만으로 커넥션을 잡는다.
     * </ul>
     *
     * <p>[JA] 公開中のバナー。ホームを開く客ごとに呼ばれるが値は管理者の変更でしか変わらない(12-18 の実習プロファイルで
     * 要求ごとの DB 照会が catalog CPU の 6%)。キャッシュには「まだ終わっていない公開バナー」を入れ、開始 · 終了は要求ごとに
     * 今の時刻で判定する — 予約した企画は定刻に出て定刻に消える。管理者の変更はコミット後に消す(Redis なので全 Pod が即座に
     * 従う)。キャッシュ失敗は DB から読む。トランザクションの外 — ヒットなら DB コネクションを取らない。
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public List<BannerView> visible() {
        return visibleAt(LocalDateTime.now());
    }

    List<BannerView> visibleAt(LocalDateTime now) {
        return candidates(now).stream()
                .filter(b -> b.inPeriod(now))
                .limit(maxVisible)
                .map(BannerSlot::view)
                .toList();
    }

    private List<BannerSlot> candidates(LocalDateTime now) {
        Cache cache = cacheManager == null ? null : cacheManager.getCache(CACHE);
        if (cache == null) {
            return load(now);
        }
        try {
            List<BannerSlot> cached = cache.get(KEY, () -> load(now));
            return cached == null ? load(now) : cached;
        } catch (RuntimeException e) {
            log.warn("배너 캐시 실패 — DB 에서 읽는다 ({})", e.getClass().getSimpleName());
            return load(now);
        }
    }

    private List<BannerSlot> load(LocalDateTime now) {
        return new java.util.ArrayList<>(bannerRepository.findNotEnded(now).stream().map(BannerSlot::of).toList());
    }

    /** 커밋 뒤(트랜잭션이 없으면 바로) 공개 배너 캐시를 비운다. ／ [JA] コミット後(なければ即座に)キャッシュを消す。 */
    private void evictAfterCommit() {
        if (cacheManager == null) {
            return;
        }
        Runnable evict = () -> {
            try {
                Cache cache = cacheManager.getCache(CACHE);
                if (cache != null) {
                    cache.evict(KEY);
                }
            } catch (RuntimeException e) {
                log.warn("배너 캐시 비우기 실패 — 수명 안에 풀린다 ({})", e.getClass().getSimpleName());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict.run();
                }
            });
        } else {
            evict.run();
        }
    }

    public List<BannerAdminView> all() {
        LocalDateTime now = LocalDateTime.now();
        return bannerRepository.findAllByOrderBySortOrderAscBannerIdAsc().stream()
                .map(b -> BannerAdminView.of(b, now))
                .toList();
    }

    @Transactional
    public BannerAdminView create(BannerRequest request) {
        Banner banner = Banner.builder()
                .title(request.title())
                .imageUrl(request.imageUrl())
                .linkUrl(com.project.catalog_service.util.SafeLinks.check(request.linkUrl()))
                .sortOrder(request.sortOrder() == null ? 0 : request.sortOrder())
                // 기본은 비공개다. 만들자마자 첫 화면에 뜨면 작업 중인 배너가 노출된다.
                // [JA] デフォルトは非公開。作った途端に最初の画面に出ると、作業中のバナーが露出する。
                .published(Boolean.TRUE.equals(request.published()))
                .startsAt(request.startsAt())
                .endsAt(request.endsAt())
                .build();

        Banner saved = bannerRepository.save(banner);
        evictAfterCommit();
        log.info("배너 생성: id={}, published={}", saved.getBannerId(), saved.isPublished());
        return BannerAdminView.of(saved, LocalDateTime.now());
    }

    @Transactional
    public BannerAdminView update(Long id, BannerRequest request) {
        Banner banner = bannerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("배너를 찾을 수 없습니다."));

        banner.setTitle(request.title());
        banner.setImageUrl(request.imageUrl());
        banner.setLinkUrl(com.project.catalog_service.util.SafeLinks.check(request.linkUrl()));
        if (request.sortOrder() != null) {
            banner.setSortOrder(request.sortOrder());
        }
        if (request.published() != null) {
            banner.setPublished(request.published());
        }
        // 기간은 null 을 "제한 없음"으로 되돌리는 의미가 있으므로 그대로 덮어쓴다.
        // [JA] 期間は null で「制限なし」に戻す意味があるので、そのまま上書きする。
        banner.setStartsAt(request.startsAt());
        banner.setEndsAt(request.endsAt());

        evictAfterCommit();
        log.info("배너 수정: id={}, published={}", id, banner.isPublished());
        return BannerAdminView.of(banner, LocalDateTime.now());
    }

    @Transactional
    public void delete(Long id) {
        if (!bannerRepository.existsById(id)) {
            throw new IllegalArgumentException("배너를 찾을 수 없습니다.");
        }
        bannerRepository.deleteById(id);
        evictAfterCommit();
        log.warn("배너 삭제: id={}", id);
    }
}
