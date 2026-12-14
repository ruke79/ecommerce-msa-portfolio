package com.project.catalog_service.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.project.catalog_service.repository.jpa.data.EventRepository;
import com.project.common.dto.ProductDto;
import com.project.common.dto.ProductSkuDto;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 진행 중인 기획전 할인을 상품 조회 결과에 <b>합성</b>한다.
 *
 * <p>[JA] 進行中の企画展の割引を商品の参照結果に<b>合成</b>する。
 *
 * <p><b>왜 합성인가.</b> 가장 쉬운 구현은 기획전이 시작될 때 {@code ProductSku.discount} 를
 * 덮어쓰고 끝날 때 되돌리는 것이다. 그러면 되돌릴 원래 값을 어딘가 적어 둬야 하는데,
 * 진행 중에 관리자가 그 상품의 상시 할인을 고치면 종료 시 복원이 그 수정을 덮는다.
 * 관리자는 자기가 방금 한 수정이 왜 사라졌는지 알 수 없다. 기획전 둘이 같은 상품을 겹쳐
 * 잡으면 먼저 끝나는 쪽이 다른 쪽의 할인까지 지운다.
 *
 * <p>그래서 DB 의 할인율은 언제나 "기획전과 무관한 상시 할인" 하나의 뜻만 갖고, 기획전
 * 할인은 <b>조회할 때</b> 얹는다.
 *
 * <p><b>왜 규칙을 들고 있나.</b> 상품 목록을 그릴 때마다 상품 수만큼 "이 상품에 걸린 기획전이
 * 있나"를 묻는 것은 정확히 N+1 이다. 그래서 진행 중인 기획전의 <b>규칙</b>(상품 지정 몇천 개 ·
 * 카테고리 몇 개)을 메모리에 두고 1분마다 통째로 갈아 끼운다({@code EventScheduler} 가 같은
 * 주기로 상태를 넘긴다).
 *
 * <p>1분의 지연이 허용되는 이유: 기획전의 경계는 사람이 정한 시각이고 초 단위 정확도를
 * 요구하지 않는다. 그리고 <b>양쪽 모두</b> 같은 규칙을 보므로 화면에 보이는 가격과 장바구니에
 * 담기는 가격이 어긋나지 않는다 — 그쪽이 정확도보다 중요하다.
 *
 * <p><b>🐛 2026-12-14 — 카테고리를 상품으로 펼치지 않는다.</b> 예전에는 규칙 말고도 펼친 맵
 * ({@code productId → 율})을 들고 있었다. 클래스 주석은 "대상은 많아야 수천 건" 이라고 적었지만
 * 그것은 가정이었고 코드 어디에도 상한이 없었다 — 관리자가 카테고리 하나를 기획전에 넣는 <b>한 번의
 * 저장</b>으로 맵이 그 카테고리의 상품 수가 됐다(운영 상품 2,000,250건). 재현해 재 보니, catalog
 * 파드와 같은 {@code -Xmx512m} 에서 대상 2,000,000건일 때 평상시 한 벌이 <b>78MB</b>, 갱신 한순간의
 * 최고점이 <b>334MB(힙의 65%)</b>였다(앞 벌 · 질의 행 목록 · 새 맵 · {@code Map.copyOf} 의 사본이
 * 동시에 산다). 거기에 바뀐 것이 하나도 없어도 맵 비교에 <b>52ms</b> 가 매분 · 파드마다 들었고,
 * DB 에서는 그 카테고리의 상품 전부가 매분 다시 왔다.
 *
 * <p>그래서 펼치기를 없앴다. 율은 {@link Rules#rateOf} 가 {@code (productId, categoryId)} 로 그때
 * 고른다 — 상품마다 맵을 찾는 대신 규칙 두 개를 본다. 조회 경로는 어차피 상품의 카테고리를 알고
 * 있다({@code Product.category} 는 {@code nullable=false}). 검색의 가격 필터는 <b>전부터</b> 이 규칙으로
 * SQL 에서 같은 할인을 계산했다({@code SearchService.skuFilter}) — 펼친 맵은 SQL 에 실을 수 없었기
 * 때문이다. 이제 화면 · 결제 · 색인 · 필터가 모두 같은 한 곳에서 율을 고른다.
 *
 * <p>펼치기가 남은 자리는 <b>검색 색인 대기열</b> 하나다. 카테고리 기획전이 시작 · 끝나면 그 카테고리
 * 상품의 화면 가격이 바뀌므로 다시 색인해야 한다. 그것도 앱 힙으로 끌어오지 않는다 — 바뀐
 * <b>카테고리 id</b> 를 이벤트에 실어 보내고, 대기열이 SQL 한 문장으로 넣는다
 * ({@code SearchIndexQueue.enqueueByCategories}).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EventPricing {

    private final EventRepository eventRepository;

    /** 기동 때 한 번(loadOnStartup) 쓰는 읽기 전용 트랜잭션. 세터 — 생성자를 쓰는 테스트가 많다. */
    // [JA] 起動時に一度(loadOnStartup)使う読み取り専用トランザクション。セッター — コンストラクタを使うテストが多い。
    private org.springframework.transaction.support.TransactionTemplate readOnlyTx;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        org.springframework.transaction.support.TransactionTemplate template =
                new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        this.readOnlyTx = template;
    }

    /**
     * 펼치기 전의 규칙 — 상품 지정 할인율 · 카테고리 지정 할인율. 검색의 가격 필터가 SQL 로 같은 할인을 계산하는 데 쓴다
     * ({@code SearchService.skuFilter}).
     *
     * <p>🐛 2026-10-19 데이터 규모 측정(docs/83 §5): 가격 필터는 예전에 후보 SKU 를 <b>전부</b> 앱으로 읽어 이 맵으로 할인가를 따진 뒤
     * 맞는 상품 id 를 {@code IN (…)} 으로 다시 보냈다 — 상품 100만에서 catalog 가 힙 부족으로 쓰러졌다. 펼친 맵(카테고리 대상이면
     * 그 카테고리의 상품 전부)은 SQL 에 실을 수 없지만, 펼치기 전의 규칙은 카테고리 몇 개와 상품 지정 몇천 개다.
     * <p>2026-12-14 부터 <b>이것이 유일한 상태</b>다 — 펼친 맵은 없앴다(클래스 주석). {@code volatile} 이고 통째로 교체한다:
     * 읽는 쪽(요청 스레드)이 갱신 도중의 반쪽짜리 규칙을 보지 않게 하려면 원소를 하나씩 고치면 안 된다. 두 맵을 한 record 로
     * 묶어 바꾸므로 상품 지정과 카테고리 지정을 엇갈려 보는 일도 없다 — 예전에는 {@code discounts} 와 이 필드를 따로 바꿔,
     * 갱신하는 순간 한 요청이 둘을 엇갈려 볼 수 있었다(필터만이었다).
     *
     * <p>[JA] 展開前の規則(商品指定 · カテゴリ指定の割引率)。価格フィルターが SQL で同じ割引を計算するのに使う。以前は候補を全部アプリに読み
     *      catalog がヒープ不足で倒れた。
     */
    private volatile Rules rules = Rules.NONE;

    /**
     * 할인이 바뀐 상품 — 검색 색인 대기열이 받는다(docs/112 §6-2, {@code SearchIndexQueue}). 화면 가격이 문서에 들어가므로
     * 기획전이 시작 · 끝나면 그 상품을 다시 색인한다. 기동 때의 첫 읽기는 알리지 않는다(이전 값이 없다 — 이미 색인된 문서와 비교할 수 없다).
     * [JA] 割引が変わった商品 — 検索索引キューが受ける。起動時の最初の読み込みは知らせない。
     */
    public record DiscountsChanged(java.util.Set<Long> productIds, java.util.Set<Long> categoryIds) {

        /**
         * 카테고리는 <b>id 만</b> 싣는다 — 그 카테고리의 상품을 여기서 펼치면 앱 힙에 200만 건이 올라온다(클래스 주석).
         * 받는 쪽이 SQL 한 문장으로 대기열에 넣는다({@code SearchIndexQueue.enqueueByCategories}).
         * [JA] カテゴリは id だけ載せる — ここで展開するとアプリのヒープに乗る。受け手が SQL 一文でキューに入れる。
         */
        public DiscountsChanged {
            productIds = productIds == null ? java.util.Set.of() : java.util.Set.copyOf(productIds);
            categoryIds = categoryIds == null ? java.util.Set.of() : java.util.Set.copyOf(categoryIds);
        }

        public boolean isEmpty() {
            return productIds.isEmpty() && categoryIds.isEmpty();
        }
    }

    private org.springframework.context.ApplicationEventPublisher events;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEventPublisher(org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
    }

    /** 첫 읽기를 마쳤는가 — 그 뒤의 변경만 알린다. */
    // [JA] 最初の読み込みを終えたか — その後の変更だけ知らせる。
    private volatile boolean loaded;

    /** 두 맵에서 율이 다른 키(한쪽에만 있는 것 포함) — 상품 지정에도 카테고리 지정에도 같은 규칙이다. */
    // [JA] 二つのマップで率が異なるキー(片方にしかないものも含む) — 商品指定にもカテゴリ指定にも同じ規則。
    static java.util.Set<Long> changedKeys(Map<Long, Integer> before, Map<Long, Integer> after) {
        java.util.Set<Long> out = new java.util.HashSet<>();
        before.forEach((id, rate) -> {
            if (!rate.equals(after.get(id))) {
                out.add(id);
            }
        });
        after.forEach((id, rate) -> {
            if (!rate.equals(before.get(id))) {
                out.add(id);
            }
        });
        return out;
    }

    /** 기획전 할인 규칙 — productId → 율, categoryId → 율(각각 겹치면 높은 쪽). */
    // [JA] 企画展の割引規則 — productId → 率、categoryId → 率(それぞれ重なれば高い方)。
    public record Rules(Map<Long, Integer> products, Map<Long, Integer> categories) {
        static final Rules NONE = new Rules(Map.of(), Map.of());

        public boolean isEmpty() {
            return products.isEmpty() && categories.isEmpty();
        }

        /**
         * 이 상품에 지금 걸린 기획전 할인율. 없으면 0.
         *
         * <p><b>율을 고르는 곳은 여기 하나다.</b> 화면 · 결제 · 검색 색인 · 가격 필터가 모두 이 규칙을 본다 — 한 곳이라도
         * 따로 고르면 상세에서 본 가격과 결제 금액이, 또는 색인된 가격과 화면 가격이 어긋난다. 상품 지정과 카테고리 지정이
         * 겹치면 <b>높은 쪽</b>이다("카테고리 전체 20%, 그중 이 상품만 40%" — 순서를 신경 쓸 필요가 없다).
         *
         * <p>[JA] 率を選ぶ場所はここ一つ。画面 · 決済 · 検索索引 · 価格フィルターが同じ規則を見る。重なれば高い方。
         */
        public int rateOf(Long productId, Long categoryId) {
            int rate = 0;
            Integer p = productId == null ? null : products.get(productId);
            if (p != null) {
                rate = Math.max(rate, p);
            }
            Integer c = categoryId == null ? null : categories.get(categoryId);
            if (c != null) {
                rate = Math.max(rate, c);
            }
            return rate;
        }
    }

    /** 진행 중인 기획전의 할인을 다시 읽는다. 스케줄러가 1분마다 부른다. */
    // [JA] 進行中の企画展の割引を読み直す。スケジューラが 1 分ごとに呼ぶ。
    /**
    /**
     * 기동하면서 한 번 읽는다 — 첫 스케줄 실행(10초 뒤)을 기다리지 않는다. ProductService 가 이 빈을 받기 전에 끝나므로 기동 워밍업
     * (ProductWarmUpService)도 할인이 얹힌 값으로 공유 캐시를 채운다.
     *
     * <p>🐛 예전에는 기동 뒤 10초 동안 맵이 비어 있었다 — 그 사이 워밍업 · 요청이 기획전 할인 없는 가격을 공유 Redis 에 넣었고, 다른
     * 인스턴스는 바뀐 것이 없으니 비우지 않아 캐시 만료(최대 60분)까지 정가가 나갔다. DB 를 못 읽어도 기동은 계속한다(스케줄이 다시 읽는다).
     * <p>[JA] 起動しながら一度読む — 最初のスケジュール実行(10 秒後)を待たない。ProductService がこの Bean を受け取る前に終わるので、
     * 起動ウォームアップ(ProductWarmUpService)も割引を載せた値で共有キャッシュを埋める。
     * 🐛 以前は起動後 10 秒間マップが空だった — その間のウォームアップ · 要求が企画展割引なしの価格を共有 Redis に入れ、他のインスタンスは
     * 変わったものがないので空けず、キャッシュ満了(最大 60 分)まで定価が出ていた。DB を読めなくても起動は続ける(スケジュールが読み直す)。
     *
     * <p>[JA] 起動時に一度読む — 以前は起動後 10 秒間マップが空で、その間のウォームアップ · 要求が割引なしの価格を共有キャッシュに入れた。
     */
    @jakarta.annotation.PostConstruct
    void loadOnStartup() {
        try {
            // @PostConstruct 는 프록시 밖이라 refresh() 의 @Transactional 이 적용되지 않는다(자기 호출, B-108) — 스케줄러와 같은
            // 읽기 전용 트랜잭션을 템플릿으로 연다(테스트처럼 관리자가 없으면 그대로).
            // [JA] @PostConstruct はプロキシの外 — refresh() の @Transactional が効かないのでテンプレートで開く。
            org.springframework.transaction.support.TransactionOperations tx = readOnlyTx != null ? readOnlyTx
                    : org.springframework.transaction.support.TransactionOperations.withoutTransaction();
            tx.execute(status -> refresh());
        } catch (RuntimeException e) {
            log.warn("기동 시 기획전 할인을 읽지 못했다 — 스케줄러가 다시 읽는다 ({})", e.getClass().getSimpleName());
        }
    }

    /**
     * @return 할인 맵이 바뀌었는가 — 바뀌었으면 호출자(EventScheduler)가 공유 캐시를 비운다.
     *         [JA] 割引マップが変わったか — 変わっていれば呼び出し側が共有キャッシュを消す。
     */
    @Transactional(readOnly = true)
    public boolean refresh() {
        Map<Long, Integer> productRates = new HashMap<>();

        // 같은 상품이 여러 곳에 걸려 있으면 **높은 쪽**을 쓴다. 더하면(혹은 곱하면)
        // 아무도 의도하지 않은 깊은 할인이 나온다 — 30% 기획전 둘이 겹쳐 51% 가 되는
        // 식이다. 관리자는 두 기획전을 각각 30% 로 만들었을 뿐이다.
        //
        // 카테고리와 상품 지정이 겹칠 때도 같은 규칙이다. "카테고리 전체 20%, 그중 이
        // 상품만 40%" 가 자연스럽게 표현된다 — 순서를 신경 쓸 필요가 없다.
        // [JA] 同じ商品が複数箇所にかかっていれば高い方を使う。足すと(あるいは掛けると)誰も意図しない深い割引が出る —
        //      30% の企画展二つが重なって 51% になる、といった具合だ。管理者は二つの企画展をそれぞれ 30% で作っただけだ。
        //      カテゴリと商品の指定が重なるときも同じ規則だ。「カテゴリ全体 20%、そのうちこの商品だけ 40%」が自然に表現できる — 順序を気にする必要がない。
        for (Object[] row : eventRepository.activeProductDiscounts()) {
            productRates.merge((Long) row[0], ((Number) row[1]).intValue(), Math::max);
        }
        Map<Long, Integer> categoryRates = categoryRates();

        // 규칙만 바꾼다 — 카테고리를 상품으로 펼치지 않는다(클래스 주석). 비교하는 것도 규칙이라
        // 바뀐 것이 없는 매분의 비용이 상품 수가 아니라 규칙 수에 비례한다.
        // [JA] 規則だけを入れ替える — カテゴリを商品に展開しない。比較の費用も規則数に比例する。
        Rules before = rules;
        Rules next = new Rules(Map.copyOf(productRates), Map.copyOf(categoryRates));
        rules = next;

        boolean changed = !before.equals(next);
        if (changed) {
            log.info("기획전 할인 갱신: 상품 지정 {}건 · 카테고리 {}건 (이전 {}건 · {}건)",
                    next.products().size(), next.categories().size(),
                    before.products().size(), before.categories().size());
            if (loaded && events != null) {
                // 카테고리는 id 만 — 그 카테고리의 상품은 받는 쪽이 SQL 로 센다.
                // [JA] カテゴリは id だけ — その商品は受け手が SQL で数える。
                events.publishEvent(new DiscountsChanged(
                        changedKeys(before.products(), next.products()),
                        changedKeys(before.categories(), next.categories())));
            }
        }
        loaded = true;
        return changed;
    }

    /** 진행 중인 기획전의 카테고리 → 할인율(같은 카테고리가 여러 곳이면 높은 쪽). */
    // [JA] 進行中の企画展のカテゴリ → 割引率(同じカテゴリが複数箇所にあれば高い方)。
    private Map<Long, Integer> categoryRates() {
        Map<Long, Integer> byCategory = new HashMap<>();
        for (Object[] row : eventRepository.activeCategoryDiscounts()) {
            byCategory.merge((Long) row[0], ((Number) row[1]).intValue(), Math::max);
        }
        return byCategory;
    }

    /** 펼치기 전의 규칙 — 검색의 가격 필터용. */
    // [JA] 展開前の規則 — 検索の価格フィルタ用。
    public Rules rules() {
        return rules;
    }

    /**
     * 실제로 적용할 할인율.
     *
     * <p><b>상시 할인과 기획전 할인 중 높은 쪽을 쓴다.</b> 두 가지 다른 선택지가 있었다:
     *
     * <ul>
     *   <li><b>기획전이 덮어쓴다</b> — 상시 40% 인 상품을 20% 기획전에 넣으면 <b>가격이
     *       오른다.</b> 관리자는 세일을 추가했는데 고객은 비싸진 것을 본다.</li>
     *   <li><b>누적</b> — 40% 와 20% 가 52% 가 된다. 아무도 그 숫자를 의도하지 않았고,
     *       기획전에 상품을 담는 것이 위험한 행동이 된다.</li>
     * </ul>
     *
     * <p>높은 쪽을 쓰면 "기획전에 넣으면 최소한 그만큼은 싸진다"가 되고, 그것이 관리자가
     * 기대하는 유일한 동작이다.
     * <p>[JA] 実際に適用する割引率。
     * 常設割引と企画展割引のうち高い方を使う。ほかに二つの選択肢があった:
     * ・企画展が上書きする — 常設 40% の商品を 20% の企画展に入れると価格が上がる。管理者はセールを追加したのに、顧客は高くなったのを見る。
     * ・累積 — 40% と 20% が 52% になる。誰もその数字を意図しておらず、企画展に商品を入れることが危険な行為になる。
     * 高い方を使えば「企画展に入れれば少なくともその分は安くなる」となり、それが管理者の期待する唯一の動作だ。
     */
    public int effectiveDiscount(Long productId, Long categoryId, int baseDiscount) {
        return Math.max(baseDiscount, eventDiscountOf(productId, categoryId));
    }

    /**
     * 이 상품에 지금 걸린 기획전 할인. 없으면 0.
     *
     * <p><b>{@code categoryId} 를 반드시 넘긴다.</b> 카테고리를 상품으로 펼치지 않으므로(클래스 주석) 상품 id 만으로는
     * 카테고리 기획전을 알 수 없다 — 넘기지 않으면 그 할인이 <b>조용히</b> 빠진다. 부르는 쪽은 어차피 카테고리를 알고 있다
     * ({@code Product.category} 는 {@code nullable=false}, {@code ProductDto.category} 도 매퍼가 늘 채운다). 그래서 상품 id
     * 하나만 받는 옛 시그니처는 남기지 않았다 — 남기면 누군가 그쪽을 불러 할인이 사라진다.
     *
     * <p>[JA] categoryId を必ず渡す — 渡さないとカテゴリ企画展の割引が黙って抜ける。商品 id だけの旧シグネチャは残していない。
     */
    public int eventDiscountOf(Long productId, Long categoryId) {
        return rules.rateOf(productId, categoryId);
    }

    /**
     * 상품 DTO 의 SKU 할인율을 합성된 값으로 바꾼다.
     *
     * <p>DTO 를 <b>고쳐서</b> 돌려주는 이유: 이 값은 화면이 "-30%" 배지를 그리고 가격을
     * 계산하는 데 쓰는 바로 그 숫자다. 별도 필드로 내려주면 화면마다 "둘 중 뭘 쓸지"를
     * 정해야 하고, 한 군데라도 옛 필드를 쓰면 그 화면만 정가를 보여 준다.
     * <p>[JA] 商品 DTO の SKU 割引率を合成した値に置き換える。
     * DTO を直して返す理由: この値は画面が「-30%」バッジを描き価格を計算するのに使う、まさにその数字だ。別フィールドで返すと画面ごとに「どちらを使うか」を
     * 決めなければならず、一か所でも古いフィールドを使えばその画面だけ定価を見せる。
     */
    public ProductDto apply(ProductDto dto) {
        if (dto == null || dto.getSkus() == null || dto.getId() == null) {
            return dto;
        }
        Long productId;
        try {
            productId = Long.valueOf(dto.getId());
        } catch (NumberFormatException e) {
            return dto;
        }

        int eventRate = eventDiscountOf(productId, categoryIdOf(dto));
        if (eventRate <= 0) {
            // 대상이 아니면 손대지 않는다. 캐시에서 온 DTO 를 공유할 수 있으므로 필요 없는
            // 쓰기를 하지 않는 편이 낫다.
            // [JA] 対象でなければ触れない。キャッシュから来た DTO を共有しうるので、不要な書き込みはしないほうがよい。
            return dto;
        }

        for (ProductSkuDto sku : dto.getSkus()) {
            if (sku != null) {
                sku.setDiscount(Math.max(sku.getDiscount(), eventRate));
            }
        }
        return dto;
    }

    /**
     * DTO 가 말하는 카테고리 id. 매퍼가 늘 채우지만({@code ProductMapper.toDto}) 부분적으로 만든 DTO 도 있으므로 없으면 {@code null}
     * 을 돌려주고, 그때는 상품 지정 할인만 걸린다. 그런 DTO 가 조회 경로에 섞이면 카테고리 기획전이 조용히 빠지므로
     * {@code EventPricingCategoryGuardTest} 가 {@code apply} 를 부르는 경로를 고정한다.
     * [JA] DTO が言うカテゴリ id。部分的に作られた DTO もあるのでなければ null を返す。
     */
    private static Long categoryIdOf(ProductDto dto) {
        if (dto.getCategory() == null || dto.getCategory().getId() == null) {
            return null;
        }
        try {
            return Long.valueOf(dto.getCategory().getId());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 목록 전체에 적용한다. */
    // [JA] 一覧全体に適用する。
    public List<ProductDto> apply(List<ProductDto> products) {
        if (products != null) {
            products.forEach(this::apply);
        }
        return products;
    }

    /**
     * 지금 들고 있는 규칙 수 — 운영 확인용. 상품 지정 + 카테고리 지정이다.
     *
     * <p>예전의 {@code activeProductCount()}(펼친 맵의 크기 = 할인이 걸린 상품 수)를 대신한다. 카테고리를 펼치지 않으므로
     * "걸린 상품 수" 는 이제 앱이 알 수 없다 — 알려면 그 카테고리의 상품을 세야 하고, 그것이 없앤 바로 그 비용이다.
     * 같은 이름으로 두면 뜻이 조용히 바뀌므로 이름을 바꿨다.
     *
     * <p>[JA] 今持っている規則数(商品指定 + カテゴリ指定)。「掛かった商品数」はもうアプリには分からない — 数えること自体が
     *      取り除いた費用そのものだ。
     */
    public int activeRuleCount() {
        Rules snapshot = rules;
        return snapshot.products().size() + snapshot.categories().size();
    }
}
