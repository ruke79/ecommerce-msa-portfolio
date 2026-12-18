package com.project.catalog_service.dto;

import java.time.LocalDateTime;
import java.util.List;

import com.project.catalog_service.model.Banner;
import com.project.catalog_service.model.Notice;

import com.project.catalog_service.validation.SafeLink;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 배너·공지의 입출력 형태.
 *
 * <p>한 파일에 모은 이유: 전부 필드 서너 개짜리 record 라 파일을 나누면 읽는 사람이
 * 여섯 번 점프해야 한다. 늘어나면 그때 나눈다.
 *
 * <p><b>공개 응답과 관리자 응답을 나눈다.</b> 공개 응답에 {@code published} 나
 * {@code startsAt} 을 실으면 아직 공개하지 않은 기획전의 존재와 시작 시각이 새어 나간다 —
 * 목록에서 걸러도 필드가 있으면 언젠가 누가 그 필드로 필터를 만든다.
 *
 * <p>[JA] バナー・お知らせの入出力の形。
 * 一ファイルにまとめた理由: どれもフィールド三、四個の record で、ファイルを分けると読む人が六回ジャンプしなければならない。増えたらそのとき分ける。
 * 公開レスポンスと管理者レスポンスを分ける。公開レスポンスに published や startsAt を載せると、まだ公開していない企画展の存在と開始時刻が漏れる —
 * 一覧で絞り込んでもフィールドがあれば、いつか誰かがそのフィールドでフィルタを作る。
 */
public final class ContentDtos {

    private ContentDtos() {
    }

    // ── 배너 ────────────────────────────────────────────────────────────
    // [JA] ── バナー ──

    /** 공개 응답. 화면이 그리는 데 필요한 것만. */
    // [JA] 公開レスポンス。画面の描画に必要なものだけ。
    public record BannerView(Long id, String title, String imageUrl, String linkUrl) {

        public static BannerView of(Banner b) {
            return new BannerView(b.getBannerId(), b.getTitle(), b.getImageUrl(), b.getLinkUrl());
        }
    }

    /**
     * 공개 배너 캐시에 담는 한 줄 — 노출 판정(기간)에 쓰는 값까지 담는다. 응답은 {@link BannerView} 로 바꿔 내보낸다(기간이 공개
     * 응답에 새지 않게 — 위). Redis 를 거쳐 같은 타입으로 돌아오는지는 {@code BannerCacheSerializationTest}.
     *
     * <p>[JA] 公開バナーのキャッシュに入れる一行。期間の判定に使う値まで持ち、応答は {@link BannerView} に変えて返す
     * (期間が公開応答に漏れないように)。
     */
    public record BannerSlot(Long id, String title, String imageUrl, String linkUrl,
                             LocalDateTime startsAt, LocalDateTime endsAt) {

        public static BannerSlot of(Banner b) {
            return new BannerSlot(b.getBannerId(), b.getTitle(), b.getImageUrl(), b.getLinkUrl(),
                    b.getStartsAt(), b.getEndsAt());
        }

        /** {@link Banner#isVisibleAt} 의 기간 판정 — 공개 여부는 담을 때 이미 걸렀다. ／ [JA] 期間の判定(公開は入れる時に済み)。 */
        public boolean inPeriod(LocalDateTime now) {
            if (startsAt != null && now.isBefore(startsAt)) {
                return false;
            }
            return endsAt == null || !now.isAfter(endsAt);
        }

        public BannerView view() {
            return new BannerView(id, title, imageUrl, linkUrl);
        }
    }

    /** 관리자 응답. 노출 판정에 쓰인 값까지 전부 보여 줘야 왜 안 보이는지 알 수 있다. */
    // [JA] 管理者レスポンス。表示判定に使った値まで全部見せないと、なぜ表示されないのかが分からない。
    public record BannerAdminView(Long id, String title, String imageUrl, String linkUrl,
                                  int sortOrder, boolean published,
                                  LocalDateTime startsAt, LocalDateTime endsAt,
                                  boolean visibleNow) {

        public static BannerAdminView of(Banner b, LocalDateTime now) {
            return new BannerAdminView(b.getBannerId(), b.getTitle(), b.getImageUrl(),
                    b.getLinkUrl(), b.getSortOrder(), b.isPublished(),
                    b.getStartsAt(), b.getEndsAt(), b.isVisibleAt(now));
        }
    }

    public record BannerRequest(
            @NotBlank @Size(max = 200) String title,
            @NotBlank @Size(max = 1000) String imageUrl,
            // @SafeLink — 모양이 틀린 링크를 컨트롤러 앞에서 400 으로. 서비스의 SafeLinks.check 는 그대로 둔다(정규화 · 마지막 방어선).
            // [JA] @SafeLink — 形の誤ったリンクをコントローラーの前で 400 に。サービスの SafeLinks.check はそのまま残す(正規化・最後の防衛線)。
            @SafeLink @Size(max = 1000) String linkUrl,
            Integer sortOrder,
            Boolean published,
            LocalDateTime startsAt,
            LocalDateTime endsAt) {
    }

    // ── 공지 ────────────────────────────────────────────────────────────
    // [JA] ── お知らせ ──

    /** 목록용. 본문은 싣지 않는다 — 20건짜리 목록이 본문 20개를 끌고 오면 안 된다. */
    // [JA] 一覧用。本文は載せない — 20 件の一覧が本文 20 個を引きずってきてはいけない。
    public record NoticeSummary(Long id, String title, boolean pinned, LocalDateTime publishedAt) {

        public static NoticeSummary of(Notice n) {
            return new NoticeSummary(n.getNoticeId(), n.getTitle(), n.isPinned(), n.getPublishedAt());
        }
    }

    public record NoticeView(Long id, String title, String body, boolean pinned,
                             LocalDateTime publishedAt) {

        public static NoticeView of(Notice n) {
            return new NoticeView(n.getNoticeId(), n.getTitle(), n.getBody(), n.isPinned(),
                    n.getPublishedAt());
        }
    }

    public record NoticeAdminView(Long id, String title, String body, boolean pinned,
                                  boolean published, LocalDateTime publishedAt,
                                  LocalDateTime updatedAt) {

        public static NoticeAdminView of(Notice n) {
            return new NoticeAdminView(n.getNoticeId(), n.getTitle(), n.getBody(), n.isPinned(),
                    n.isPublished(), n.getPublishedAt(), n.getUpdatedAt());
        }
    }

    public record NoticeRequest(
            @NotBlank @Size(max = 200) String title,
            @NotBlank @Size(max = 20000) String body,
            Boolean pinned,
            Boolean published) {
    }

    /**
     * 관리자 목록용 요약.
     *
     * <p>{@link NoticeSummary} 와 나눈 이유: 관리자는 <b>공개 여부</b>를 봐야 한다(초안이
     * 목록에 섞여 있다). 그렇다고 공개 응답에 그 필드를 실을 수는 없다 — 공개 목록에는
     * 공개된 것만 있으므로 항상 true 인 필드가 되고, 언젠가 누가 그걸로 필터를 만든다.
     *
     * <p>{@code publishedAt} 만으로 판정할 수 없다는 점이 핵심이다. 공개했다가 내린 글은
     * 공개 시각이 남아 있어서, 그 값만 보면 공개 중인 것처럼 보인다.
     *
     * <p>[JA] 管理者一覧用の要約。
     * NoticeSummary と分けた理由: 管理者は公開状態を見る必要がある(下書きが一覧に混ざっている)。かといって公開レスポンスにそのフィールドは載せられない —
     * 公開一覧には公開済みのものしかないので常に true のフィールドになり、いつか誰かがそれでフィルタを作る。
     * publishedAt だけでは判定できない点が肝心だ。公開してから下げた記事は公開時刻が残っているので、その値だけ見ると公開中のように見える。
     */
    public record NoticeAdminSummary(Long id, String title, boolean pinned, boolean published,
                                     LocalDateTime publishedAt) {

        public static NoticeAdminSummary of(Notice n) {
            return new NoticeAdminSummary(n.getNoticeId(), n.getTitle(), n.isPinned(),
                    n.isPublished(), n.getPublishedAt());
        }
    }

    /** 목록 응답. 페이지 정보를 함께 준다 — 프론트가 총 페이지 수를 직접 계산하지 않도록. */
    // [JA] 一覧レスポンス。ページ情報も一緒に返す — フロントが総ページ数を自分で計算しないように。
    public record PagedNotices(List<NoticeSummary> items, int page, int size, long total,
                               int totalPages) {
    }

    public record PagedAdminNotices(List<NoticeAdminSummary> items, int page, int size, long total,
                                    int totalPages) {
    }
}
