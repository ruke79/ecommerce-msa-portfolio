package com.project.delivery_service.carrier;

/**
 * 택배사 연동. <b>확장 지점</b>이다(docs/25 §4).
 *
 * <p>이 인터페이스의 책임은 <b>하나뿐</b>이다: 송장번호 → 표준 이벤트 목록.
 * 상태 판정·중복 제거·주문 연동·알림 발송은 전부 도메인 쪽에 있다. 그래서 새 택배사를
 * 붙일 때 필요한 것은:
 *
 * <ol>
 *   <li>이 인터페이스를 구현한 클래스 하나 (HTTP 호출 + 응답 매핑만 안다)</li>
 *   <li>{@code carrier} 마스터 테이블의 행 하나</li>
 * </ol>
 *
 * <p>스케줄러·상태 전이·화면은 손대지 않는다. 그것이 이 추상화의 존재 이유다 —
 * 택배사가 늘어날 때마다 도메인 코드가 바뀌면 추상화한 의미가 없다.
 *
 * <p>구현체는 예외를 던지지 않고 {@link TrackingResult} 로 결과를 돌려준다. 배송 하나의
 * 조회 실패가 배치 전체를 멈출 이유가 없기 때문이다.
 * <p>[JA] 宅配業者連携。<b>拡張ポイント</b>だ(docs/25 §4)。
 * <p>このインターフェースの責任は<b>一つだけ</b>: 送り状番号 → 標準イベント一覧。状態判定・重複除去・注文連携・通知送信はすべてドメイン側にある。そのため新しい宅配業者を付けるときに必要なのは、このインターフェースを実装したクラス一つ(HTTP 呼び出し + 応答マッピングだけを知る)と {@code carrier} マスターテーブルの行一つだ。
 * <p>スケジューラー・状態遷移・画面には手を付けない。それがこの抽象化の存在理由だ — 宅配業者が増えるたびにドメインコードが変わるなら抽象化した意味がない。
 * <p>実装は例外を投げず {@link TrackingResult} で結果を返す。配送一つの照会失敗がバッチ全体を止める理由はないからだ。
 */
public interface CarrierAdapter {

    /** {@code carrier} 테이블의 코드와 일치해야 한다. 이 값으로 어댑터가 선택된다. */
    // [JA] {@code carrier} テーブルのコードと一致しなければならない。この値でアダプターが選ばれる。
    String carrierCode();

    /**
     * @param trackingNumber 송장번호
     * @param international  국제 배송인가. 택배사에 따라 국내/국제 조회 엔드포인트가 다르다
     * <p>[JA] @param trackingNumber 送り状番号。@param international 国際配送か。宅配業者によって国内/国際の照会エンドポイントが違う。
     */
    TrackingResult track(String trackingNumber, boolean international);

    /**
     * 한 번에 물을 수 있는 송장 수. 1 이면 폴러가 {@link #track} 을 하나씩 부른다(기본 — 대부분의 택배사 API).
     * 크면 {@link #trackAll} 로 그만큼 묶는다 — 초당 상한이 요청 단위인 곳(17TRACK)은 묶어야 처리량이 오른다(docs/108 §8-3-3).
     * [JA] 一度に問い合わせられる送り状の数。1 ならポーラーが {@link #track} を一件ずつ呼ぶ(デフォルト — ほとんどの宅配業者 API)。大きければ {@link #trackAll} でその数だけまとめる — 毎秒上限がリクエスト単位のところ(17TRACK)はまとめないとスループットが上がらない(docs/108 §8-3-3)。
     */
    default int maxBatch() {
        return 1;
    }

    /**
     * 송장 여럿 → 번호마다 결과. 돌려주는 표에는 받은 번호가 모두 있어야 한다. 기본은 하나씩 — 한 건의 예외가 나머지를 막지 않게 그 건만
     * 다시 시도할 일로 둔다.
     * [JA] 複数の送り状 → 番号ごとの結果。返す表には受け取った番号がすべてなければならない。デフォルトは一件ずつ — 一件の例外が残りを止めないよう、その件だけ再試行対象にする。
     */
    default java.util.Map<String, TrackingResult> trackAll(java.util.List<String> trackingNumbers, boolean international) {
        java.util.Map<String, TrackingResult> out = new java.util.LinkedHashMap<>();
        for (String n : trackingNumbers) {
            try {
                out.put(n, track(n, international));
            } catch (RuntimeException e) {
                out.put(n, TrackingResult.retryable(e.toString()));
            }
        }
        return out;
    }

    /**
     * 이 택배사의 데이터가 바뀌는 최소 주기. 비어 있으면 상태별 기본 주기({@code DeliveryStatus})만 쓴다.
     *
     * <p>기본 주기는 실제 택배사의 리듬(접수 뒤 6시간, 이동 중 3시간)에 맞춘 것이다. 그런데
     * 시뮬레이터는 1분마다 단계를 밟는데 폴러가 6시간 뒤에나 다시 물으면, 그때 이력 전체를
     * 받아 <b>곧장 배달 완료로 뛴다</b> — 중간 단계도 그 알림도 건너뛴다. 실제로 그래서
     * 배송 완료를 시험할 수 없었다(docs/25 §11.10). 택배사가 자기 리듬을 아는 것이 맞다.
     * 상자는 기본 주기와 이 값 중 <b>짧은 쪽</b>을 쓴다 — 늘리는 데는 쓰지 않는다.
     * <p>[JA] この宅配業者のデータが変わる最小周期。空なら状態別のデフォルト周期({@code DeliveryStatus})だけを使う。
     * <p>デフォルト周期は実際の宅配業者のリズム(受付後 6 時間、移動中 3 時間)に合わせたものだ。ところがシミュレーターは 1 分ごとに段階を進むのにポーラーが 6 時間後にしか問い合わせないと、そのとき履歴全体を受け取って<b>いきなり配達完了に飛ぶ</b> — 中間段階もその通知も飛ばす。実際にそのせいで配送完了を試験できなかった(docs/25 §11.10)。宅配業者が自分のリズムを知っているのが正しい。箱はデフォルト周期とこの値の<b>短い方</b>を使う — 延ばすのには使わない。
     */
    default java.util.Optional<java.time.Duration> pollIntervalCap() {
        return java.util.Optional.empty();
    }
}
