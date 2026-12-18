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
}
