package com.project.catalog_service.controller;

import com.project.common.audit.AdminAudited;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.project.catalog_service.document.CategoryDocument;
import com.project.catalog_service.dto.SearchResultDto;
import com.project.common.dto.catalog.request.SearchParamsRequest;
import com.project.catalog_service.repository.elasticsearch.CategoryDocumentRepository;
import com.project.catalog_service.service.ProductService;
import com.project.catalog_service.service.SearchService;
import com.project.common.response.GenericResponse;

import lombok.RequiredArgsConstructor;

@lombok.extern.slf4j.Slf4j
@RequiredArgsConstructor
@RestController
@RequestMapping("api/")
public class SearchController {

    private final SearchService searchService;
    /** 카드의 재고 표시 — 지금 수량 − 결제 전 예약(docs/59 §5). 결과는 캐시(search_cache)에서 오므로 응답 직전에. */
    // [JA] カードの在庫表示 — 現在数量 − 決済前の予約(docs/59 §5)。結果はキャッシュ(search_cache)から来るので応答直前に反映する。
    private final com.project.catalog_service.service.StockAvailability stockAvailability;
    private final CategoryDocumentRepository categoryDocumentRepository;

    /** 전체 재색인 — 새 세대 + 별칭 바꾸기(docs/112 §6-3). search.engine=es 일 때만 있다. */
    // [JA] 全体再インデックス — 新しい世代 + エイリアス切り替え(docs/112 §6-3)。search.engine=es のときだけ存在する。
    private final org.springframework.beans.factory.ObjectProvider<com.project.catalog_service.search.SearchIndexRebuilder> searchIndexRebuilder;

    /** 첫 쪽의 필터 메뉴 — 결과 캐시 밖에서 붙인다(계산은 요청 밖, 기다림은 짧게 — SearchFilterFacets). */
    // [JA] 最初のページのフィルタメニュー — 結果キャッシュの外で付ける(計算はリクエスト外、待ちは短く — SearchFilterFacets)。
    private final com.project.catalog_service.service.SearchFilterFacets filterFacets;

    /** 이 검색을 ES 로 할지 — 기능 플래그(docs/74). 캐시 밖에서 정해 캐시 키에 넣는다. */
    // [JA] この検索を ES で行うか — 機能フラグ(docs/74)。キャッシュの外で決めてキャッシュキーに入れる。
    private final com.project.catalog_service.service.SearchEngineSelector searchEngineSelector;

    /** 0건 검색의 재시도 — 단위 시험은 package-private 로 넣는다. [JA] 0 件検索の再試行。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.project.catalog_service.understanding.ZeroHitRescue zeroHitRescue;

    /**
     * 재색인 중복 실행 방지 — <b>클러스터 전체</b>(Redis, {@link com.project.catalog_service.service.ReindexLock}).
     *
     * <p>파드 안의 {@code AtomicBoolean} 이면 레플리카가 여럿일 때 게이트웨이가 다른 파드로 보낸 요청이 그냥 통과해
     * 재색인 잡 둘이 함께 돌고, 아래 문단의 "리더를 나눠 읽는다" 가 난다.
     * [JA] AtomicBoolean だけだとレプリカが複数のとき別ポッドの要求が通ってしまう。
     */
    private final com.project.catalog_service.service.ReindexLock reindexLock;

    // 데몬 스레드 하나 — 파드가 내려갈 때 종료를 붙잡지 않는다(잡 상태는 메타 테이블에 남는다).
    // [JA] デーモンスレッド一つ — Pod が落ちるときに終了を引き止めない(ジョブの状態はメタテーブルに残る)。
    private final java.util.concurrent.ExecutorService indexingExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "es-indexing");
                t.setDaemon(true);
                return t;
            });

    @jakarta.annotation.PreDestroy
    void shutdownIndexingExecutor() {
        indexingExecutor.shutdownNow();
    }

    @Operation(summary = "商品検索",
            description = "キーワード · カテゴリー · 価格帯 · 属性で絞り込む。1 ページ目だけ includeFilters=true(既定)でフィルターメニューを受け取り、続きは false にする。実際に使った検索エンジンは応答ヘッダー X-Search-Engine。")
    @ApiResponse(responseCode = "200", description = "OK", content = @Content(schema = @Schema(implementation = com.project.catalog_service.dto.SearchResultDto.class)))
    @ApiResponse(responseCode = "503", description = "検索が時間内に終わらない、または混雑(Retry-After 付き)", content = @Content(mediaType = "text/plain", schema = @Schema(type = "string")))
    @GetMapping("/search")
    // 503(격벽 · 질의 시간 초과)의 손님 시리즈를 기동 때 0 으로 — 사고 안에서 처음 생긴 시리즈는 첫 값이 SLI 에서 빠진다(docs/118 §2-5).
    // [JA] 503 の顧客系列を起動時に 0 で — 事故の中で生まれた系列は最初の値が SLI から抜ける。
    @com.project.common.observability.PrecreateErrorSeries(statuses = 503)
    public ResponseEntity<?> searchProducts(SearchParamsRequest params) {

        // 엔진은 캐시(@Cacheable) 밖에서 정한다 — 여기서 평가해야 이 요청의 서버 스팬에 변형이 남고(docs/74),
        // 캐시가 맞아도 매 요청 기록된다. [JA] エンジンはキャッシュの外で決める — ここで評価すればこのリクエストの
        // サーバースパンに変形が残り、キャッシュヒットでも毎回記録される。
        SearchResultDto dto = null;
        String served = "postgres";
        try {
            // ES 로 고른 검색은 ES 경로 — 맡지 못하면(색인 없음 · 시간 초과 · 서킷 열림 · 깊은 쪽) null 이고 같은 요청을 PostgreSQL 로(docs/112 §7).
            // [JA] ES を選んだ検索は ES 経路 — 担えなければ null で、同じ要求を PostgreSQL へ。
            if (searchEngineSelector.select(params) == com.project.catalog_service.service.SearchEngine.ES) {
                dto = searchService.searchViaEs(params);
                served = dto != null ? "es" : "postgres-fallback";
                if (dto != null && zeroHitRescue != null) {
                    // 0건이면 검색어를 해석해 한 번 더(플래그 catalog.query-understanding, docs/103 단계 1). 결과가 있던 검색은 그대로 지나간다.
                    // [JA] 0 件なら検索語を解釈してもう一度。結果のあった検索はそのまま通る。
                    SearchResultDto rescued = zeroHitRescue.rescue(dto, params);
                    served = rescued != dto ? "es-understood" : served;
                    dto = rescued;
                }
            }
            if (dto == null) {
                dto = searchService.searchProducts(params, com.project.catalog_service.service.SearchEngine.POSTGRES);
            }
        } catch (com.project.catalog_service.service.SearchService.ShortTermTimeout e) {
            // 짧은 이름 검색어(1 ~ 2 글자)가 짧은 상한(기본 1초)을 넘었다 — 503 대신 200 · 빈 결과 · searchTimedOut, 화면은 '더 길게'.
            // 5초 상한까지 기다려 503 이 되지 않게(SearchBulkhead.runShortTerm).
            // [JA] 短い名前検索語が短い上限を超えた — 503 ではなく 200 · 空 · searchTimedOut、画面は「もっと長く」。
            log.info("짧은 이름 검색어 시간 초과 — 빈 결과로 답한다");
            dto = searchService.shortTermTimedOut(params);
        } catch (RuntimeException e) {
            // 검색 상한(5초)을 넘었다 — 503 오류 화면 대신 200 · 빈 결과 · searchTimedOut(too_slow), 화면은 '조건을 바꿔 보세요'.
            // 좁은 가격 띠 · 이름 0건 같은 무거운 조건이 여기 온다(docs/111 §3). 질의는 DB 에서 취소돼
            //    커넥션은 이미 돌아갔다. 실패는 계수기 · 경보로 본다(SearchService.timedOut). 다른 예외는 그대로(아래 처리기 · 500).
            //    소켓 읽기 상한(죽은 연결 — 취소의 답도 오지 않았다)은 '조건이 무겁다' 가 아니라 인프라 장애라 그대로 503(아래 처리기).
            // [JA] 検索上限(5 秒)を超えた — 503 のエラー画面ではなく 200 · 空 · too_slow、画面は「条件を変えて」。
            //      ソケット読み取り上限(死んだ接続)は条件の重さではなくインフラ障害なので 503 のまま。
            if (!isQueryTimeout(e) || hasCause(e, java.net.SocketTimeoutException.class)) {
                throw e;
            }
            log.warn("검색 질의 시간 초과 — 200 · 빈 결과(too_slow) ({})", e.getClass().getSimpleName());
            dto = searchService.timedOut(params);
        }
        dto = filterFacets.attach(dto, params);

        // 어느 엔진이 답했는가(es · postgres · postgres-fallback) — 앞단 캐시 키에는 넣지 않는다(헤더는 응답만). 확인 · 측정용.
        // [JA] どのエンジンが答えたか(es · postgres · postgres-fallback) — 前段キャッシュのキーには入れない(ヘッダーは応答だけ)。確認 · 計測用。
        return ResponseEntity.ok().header("X-Search-Engine", served).body(withStock(dto));

    }

    /**
     * 검색 질의가 시간 상한({@code catalog.search.query-timeout-seconds}, 기본 5초)에 걸렸다 — 503. 질의는 DB 에서 취소돼 커넥션이 바로 돌아간다.
     *
     * <p>상한이 없으면 큰 카탈로그에서 필터 검색 하나가 몇 분씩 커넥션을 쥔다(docs/83 §2.8). 게이트웨이는 10초에
     * 포기하지만 catalog 의 스레드와 커넥션은 질의가 끝날 때까지 묶여, 풀이 차면 home · banners 까지 5xx 가 된다.
     * 상한이 있으면 비싼 검색만 실패하고 나머지는 산다.
     *
     * <p>[JA] 検索照会が時間上限に掛かった — 503。照会は DB で取り消され、接続はすぐ戻る。上限がないと一件が接続を数分握って全体が 5xx になる。
     */
    @org.springframework.web.bind.annotation.ExceptionHandler({
            org.springframework.dao.DataAccessException.class, jakarta.persistence.PersistenceException.class,
            org.springframework.transaction.TransactionException.class, org.hibernate.HibernateException.class })
    public ResponseEntity<String> searchTimedOut(RuntimeException e) {
        if (!isQueryTimeout(e)) {
            throw e;
        }
        if (hasCause(e, java.net.SocketTimeoutException.class)) {
            // 질의 상한의 취소에도 답이 오지 않았다 — 연결의 상대가 사라졌다(PgJDBC 가 연결을 버리고 Hikari 가 풀에서 뺀다, SearchBulkhead)
            // [JA] クエリ上限によるキャンセルにも応答がなかった — 接続の相手が消えた(PgJDBC が接続を捨て、Hikari がプールから外す、SearchBulkhead)
            log.warn("검색 연결 소켓 읽기 시간 초과 — 연결을 버리고 503 ({})", e.getClass().getSimpleName());
        } else {
            log.warn("검색 질의 시간 초과 — 503 ({})", e.getClass().getSimpleName());
        }
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body("검색이 오래 걸려 중단했습니다. 잠시 뒤 다시 시도해 주세요.");
    }

    /**
     * 검색 격벽이 찼다 — 커넥션을 잡기 전에 503 · {@code Retry-After: 2}. 비싼 검색이 몰려도 풀의 나머지는 home · 상품 쪽 몫으로 남는다
     * ({@link com.project.catalog_service.service.SearchBulkhead}, docs/83 §2.8).
     *
     * <p>[JA] 検索の隔壁が満杯 — 接続を取る前に 503。高い検索が集中してもプールの残りは home・商品側に残る。
     */
    @org.springframework.web.bind.annotation.ExceptionHandler(com.project.catalog_service.service.SearchBulkhead.Busy.class)
    public ResponseEntity<String> searchBusy(com.project.catalog_service.service.SearchBulkhead.Busy e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(org.springframework.http.HttpHeaders.RETRY_AFTER, "2")
                .body("검색 요청이 몰려 잠시 받지 못했습니다. 잠시 뒤 다시 시도해 주세요.");
    }

    /**
     * 시간 상한으로 끝난 질의인가 — 번역 계층마다 예외 종류가 달라 원인 사슬을 본다(PostgreSQL 은 SQLSTATE 57014). 소켓 읽기 상한
     * ({@link java.net.SocketTimeoutException} — 취소의 답도 오지 않은 죽은 연결)도 같다.
     * <p>[JA] 時間上限で終わったクエリか — 変換レイヤーごとに例外の種類が違うので原因チェーンを見る(PostgreSQL は SQLSTATE 57014)。ソケット読み取り上限
     * ({@link java.net.SocketTimeoutException} — キャンセルの応答も来ないデッド接続)も同じ扱い。
     */
    public static boolean isQueryTimeout(Throwable e) {
        if (hasCause(e, java.net.SocketTimeoutException.class)) {
            return true;
        }
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof org.springframework.dao.QueryTimeoutException
                    || t instanceof jakarta.persistence.QueryTimeoutException
                    || t instanceof org.hibernate.QueryTimeoutException
                    || t instanceof org.springframework.transaction.TransactionTimedOutException
                    || (t instanceof java.sql.SQLException sql && "57014".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }


    /** 결과 페이지의 상품에 지금 재고를 반영한 복사본 — 캐시된 결과는 그대로 둔다. */
    // [JA] 結果ページの商品に現在の在庫を反映したコピー — キャッシュされた結果はそのままにする。
    private SearchResultDto withStock(SearchResultDto dto) {
        if (dto == null || dto.getProduct() == null || dto.getProduct().getContent().isEmpty()) {
            return dto;
        }
        org.springframework.data.domain.Page<com.project.common.dto.ProductDto> page = dto.getProduct();
        return dto.toBuilder()
                .product(new org.springframework.data.domain.PageImpl<>(
                        stockAvailability.apply(page.getContent()), page.getPageable(), page.getTotalElements()))
                .build();
    }

    /**
     * 전체 재색인 기동.
     *
     * <p>두 가지를 지킨다.
     *
     * <p><b>1. 요청 스레드에서 동기로 돌리지 않는다.</b> 부트의 기본 런처는 {@code SyncTaskExecutor}
     * 라 {@code jobLauncher.run} 이 잡이 끝날 때까지 돌아오지 않는다. 상품 전량을 ES 로
     * 색인하는 동안 응답이 나가지 않으면 게이트웨이 타임아웃(10초)·프론트 타임아웃(15초)에
     * 먼저 걸린다. 관리자는 실패로 보지만 잡은 계속 돈다 — 그래서 다시 누른다.
     *
     * <p><b>2. 중복 실행을 막는다.</b> 리더 빈들이 {@code @StepScope} 없는 싱글턴이라
     * (ElasticsearchBatchConfig) 같은 잡이 동시에 둘 돌면 <b>같은 리더 인스턴스</b>를 나눠
     * 읽는다. 읽기 위치가 뒤엉켜 색인이 중간부터 비거나 {@code ReaderNotOpenException} 이
     * 난다. ProductImportService 와 같은 이유·같은 방식으로 한 번에 하나만 돌린다.
     *
     * <p>그 "한 번에 하나" 는 Redis 잠금({@link com.project.catalog_service.service.ReindexLock})이라 파드 수와 무관하다
     * (파드 안의 {@code AtomicBoolean} 이면 다른 파드로 간 두 번째 요청이 그냥 통과한다).
     * Redis 에 닿지 못하면 <b>거절한다</b>(503) — 막지 못한 채 두 번째 잡을 띄우는 것이 더 나쁘다.
     *
     * <p>202 로 즉시 돌아온다. 새 세대에 쓴 뒤 별칭을 바꾸는 방식이라 실패해도 지금 검색은 그대로다 — 재실행이 안전하다.
     *
     * <p>재색인은 {@link com.project.catalog_service.search.SearchIndexRebuilder}(명시 매핑 · 세대 · 외부 버전 — 재색인 중 바뀐 상품도
     * 잃지 않는다, docs/112 §6-3)가 한다.
     * ES 가 없는 배포(SEARCH_ENGINE=postgres)는 409.
     * [JA] 全体再インデックスの起動。直したのは 2 点。
     *      1. リクエストスレッドで同期実行していた — ブートの既定ランチャーは {@code SyncTaskExecutor} で {@code jobLauncher.run} がジョブ終了まで戻らない。
     *      全商品を ES に索引する間応答が出ず、ゲートウェイ(10 秒)・フロント(15 秒)のタイムアウトに先にかかる。管理者は失敗と見るがジョブは回り続ける — だからもう一度押す。
     *      2. 重複実行を防いでいなかった — リーダー Bean が {@code @StepScope} なしのシングルトン(ElasticsearchBatchConfig)なので、同じジョブが同時に 2 つ回ると
     *      同じリーダーインスタンスを分け合って読む。読み位置が絡まり索引が途中から空になるか {@code ReaderNotOpenException} が出る。ProductImportService と同じ理由・同じ方式で一度に一つだけ回す。
     *      🐛 ところがその「一度に一つ」がポッド内の {@code AtomicBoolean} だった — レプリカ 2 個では別ポッドへ行った 2 回目のリクエストがそのまま通り、
     *      2026-11-20 実習でジョブ 2 つが 21 時間一緒に回った。今は Redis ロック({@link com.project.catalog_service.service.ReindexLock})なのでポッド数と無関係。
     *      Redis に届かなければ拒否する(503) — 防げないまま 2 つ目のジョブを起動するほうが悪い。
     *      202 ですぐ戻る。新しい世代に書いてからエイリアスを切り替える方式なので、失敗しても今の検索はそのまま — 再実行は安全。
     *      2026-12-04(docs/112 §6-3): 以前のバッチジョブ({@code indexingJob} — 8 ステップ · 動的マッピング索引 · 名前検索候補だけ)ではなく
     *      {@link com.project.catalog_service.search.SearchIndexRebuilder}(明示マッピング · 世代 · 外部バージョン — 再インデックス中に変わった商品も失わない)。
     *      ES がないデプロイ(SEARCH_ENGINE=postgres)は 409。
     */
    @PostMapping("/products/sync")
    @AdminAudited(action = "SEARCH_REINDEX")
    public ResponseEntity<String> syncProducts() {
        com.project.catalog_service.search.SearchIndexRebuilder rebuilder = searchIndexRebuilder.getIfAvailable();
        if (rebuilder == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body("이 배포에는 ES 가 없습니다(SEARCH_ENGINE=postgres) — 재색인할 것이 없습니다.");
        }

        boolean acquired;
        try {
            acquired = reindexLock.tryAcquire();
        } catch (RuntimeException e) {
            log.error("재색인 잠금을 확인하지 못했다 — 시작하지 않는다({})", e.getClass().getSimpleName(), e);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body("재색인 중복 실행을 확인할 수 없어 시작하지 않았습니다(Redis).");
        }
        if (!acquired) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body("색인 작업이 이미 진행 중입니다(클러스터 전체).");
        }

        // 재색인을 시작한 요청의 traceId 를 색인 스레드로 넘긴다(docs/51 §3).
        // [JA] 再インデックスを開始したリクエストの traceId をインデックス用スレッドへ渡す(docs/51 §3)。
        indexingExecutor.submit(com.project.common.logging.MdcTaskDecorator.wrap(() -> {
            try {
                rebuilder.rebuild();
            } catch (Exception e) {
                log.error("ES 재색인 실패 — 검색은 옛 세대(또는 PostgreSQL) 그대로: {}", e.getMessage(), e);
            } finally {
                reindexLock.release();
            }
        }));

        return ResponseEntity.accepted().body("Search reindex started — 진행은 catalog 로그 '재색인'");
    }

}
