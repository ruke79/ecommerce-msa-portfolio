-- 결제수단 CHECK 에 SYNTHETIC 을 더한다(docs/133 §5-2 합성 고객 여정의 결제, 가드 B-55).
--
-- V3 과 같은 까닭이다 — enum(PaymentType)에 값을 더했는데 제약이 그대로면, 그 값이 처음 저장되는 순간
-- "violates check constraint payment_payment_type_check" 로 죽고 결제 응답이 order 로 돌아가지 않는다.
-- [JA] 決済手段の CHECK に SYNTHETIC を足す。enum に値を足して制約がそのままだと、その値が初めて保存される瞬間に失敗する(V3 と同じ)。
--
-- ROLLBACK-SAFE: 허용 범위를 넓히기만 한다. 옛 이미지는 옛 값만 쓴다.

DO $$
DECLARE
    c record;
BEGIN
    FOR c IN
        SELECT conname
          FROM pg_constraint
         WHERE conrelid = 'pay.payment'::regclass
           AND contype = 'c'
           AND pg_get_constraintdef(oid) ILIKE '%payment_type%'
    LOOP
        EXECUTE format('ALTER TABLE pay.payment DROP CONSTRAINT %I', c.conname);
    END LOOP;
END $$;

ALTER TABLE pay.payment
    ADD CONSTRAINT payment_payment_type_check
    CHECK (payment_type IN ('PAYPAL', 'STRIPE', 'PORTONE', 'CREDIT_CARD', 'CASH', 'SYNTHETIC'));
