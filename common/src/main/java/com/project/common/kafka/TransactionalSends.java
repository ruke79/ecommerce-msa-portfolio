package com.project.common.kafka;

import java.util.function.Function;

import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * 트랜잭션 프로듀서로 <b>어디서 불려도</b> 보낼 수 있게 한다.
 *
 * <h3>트랜잭션 밖에서 보내는 경로</h3>
 *
 * <p>order-service 의 사가 보상 템플릿(재고·쿠폰 롤백·장바구니 롤백·장바구니 비우기)은
 * {@code transactional.id} 를 가진 <b>트랜잭션 프로듀서</b>다(docs/38 §1.17). 트랜잭션 프로듀서는
 * 트랜잭션 안에서만 보낼 수 있다.
 *
 * <ul>
 *   <li>결제 응답 리스너 안에서는 DB 트랜잭션이 열려 있어 Kafka 트랜잭션이 거기 붙는다 — 성공한다.</li>
 *   <li>환불·반품 입고·무통장 취소처럼 <b>HTTP 요청에서 DB 트랜잭션이 끝난 뒤</b> 보내는 경로에는
 *       트랜잭션이 없다 — 그대로 보내면 {@code IllegalStateException: No transaction is in process} 로
 *       실패해 재고도, 전액 환불의 쿠폰도 돌아가지 않는다.</li>
 * </ul>
 *
 * <p>여기서 가른다: 트랜잭션 프로듀서인데 진행 중인 트랜잭션이 없으면 <b>이 한 번의 발송만 감싼
 * 트랜잭션</b>({@code executeInTransaction})으로 보내고, 있으면 그 트랜잭션에 붙여 보낸다.
 * 트랜잭션이 아닌 템플릿은 그냥 보낸다.
 *
 * <p>[JA] トランザクショナルプロデューサーで<b>どこから呼ばれても</b>送信できるようにする。
 *
 * <h3>トランザクションの外から送る経路</h3>
 *
 * <p>order-service の Saga 補償テンプレート(在庫・クーポンのロールバック・カートのロールバック・カートを空にする)は
 * {@code transactional.id} を持つ<b>トランザクショナルプロデューサー</b>である(docs/38 §1.17)。トランザクショナルプロデューサーは
 * トランザクション内でしか送信できない。
 *
 * <ul>
 *   <li>決済レスポンスのリスナー内では DB トランザクションが開いており、Kafka トランザクションがそこに乗る — 成功する。</li>
 *   <li>返金・返品入庫・銀行振込キャンセルのように<b>HTTP リクエストで DB トランザクションが終わった後に</b>送る経路には
 *       トランザクションがない — そのまま送ると {@code IllegalStateException: No transaction is in process} で
 *       失敗し、在庫も、全額返金時のクーポンも戻らない。</li>
 * </ul>
 *
 * <p>ここで分岐する: トランザクショナルプロデューサーなのに進行中のトランザクションがなければ<b>この一回の送信だけを包む
 * トランザクション</b>({@code executeInTransaction})で送り、あればそのトランザクションに乗せて送る。
 * トランザクショナルでないテンプレートはそのまま送る。
 */
public final class TransactionalSends {

    private TransactionalSends() {
    }

    public static <K, V, R> R run(KafkaTemplate<K, V> template, Function<KafkaOperations<K, V>, R> send) {
        if (template.isTransactional() && !template.inTransaction()) {
            return template.executeInTransaction(send::apply);
        }
        return send.apply(template);
    }

    /**
     * 아웃박스 릴레이용 — 진행 중인 DB 트랜잭션에 <b>붙지 않고</b> 이 한 번의 발송을 자기 Kafka 트랜잭션으로 보내 <b>돌아오기 전에 커밋</b>한다.
     *
     * <p>{@link #run} 은 DB 트랜잭션이 열려 있으면 거기에 붙는다(Spring 이 DB 커밋 <b>뒤</b>에 Kafka 를 커밋한다). 사가 보상에는 그것이 맞다 —
     * DB 가 롤백되면 메시지도 나가지 않는다. 릴레이는 반대다: 발송 뒤 같은 DB 트랜잭션에 {@code COMPLETED} 를 적으므로, 붙어 있으면
     * 'DB 커밋 성공 → Kafka 커밋 실패' 에서 메시지는 버려지고 아웃박스는 끝난 것으로 남는다(다시 보낼 것이 없다 — 재고 차감 · 복원이 사라진다).
     * 먼저 커밋하면 그 반대의 실패(메시지는 나갔는데 DB 가 롤백)만 남고, 그것은 다음 폴링이 다시 보내 소비자의 멱등 키가 거른다(적어도 한 번).
     * 실제 Kafka 로는 order-service {@code KafkaTransactionRollbackTest}(컨테이너).
     *
     * <p>[JA] アウトボックスのリレー用 — 進行中の DB トランザクションに<b>乗らず</b>、この一回の送信を自分の Kafka トランザクションで送り、
     * <b>戻る前にコミット</b>する。{@link #run} は DB トランザクションに乗る(DB コミットの<b>後</b>に Kafka がコミットされる)ので、
     * 送信後に同じ DB トランザクションで COMPLETED を書くリレーでは「DB コミット成功 → Kafka コミット失敗」でメッセージだけが消える。
     */
    public static <K, V, R> R runCommitted(KafkaTemplate<K, V> template, Function<KafkaOperations<K, V>, R> send) {
        if (template.isTransactional()) {
            return template.executeInTransaction(send::apply);
        }
        return send.apply(template);
    }
}
