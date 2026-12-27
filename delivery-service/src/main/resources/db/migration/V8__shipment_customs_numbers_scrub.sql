-- 통관번호(개인통관고유부호 · 신고번호)를 비운다 — 저장만 하고 읽는 코드가 없던 개인정보(보안 감사 D6).
-- 열은 다음 릴리스에서 지운다(expand → contract): 롤링 배포 중의 옛 파드와 자동 복귀한 옛 이미지는 이 열을 매핑한다.
-- [JA] 通関番号を空にする — 保存だけして読むコードが無かった個人情報。列は次のリリースで落とす(ローリング中の旧 Pod が列をマップする)。
--
-- ROLLBACK-SAFE: 열은 그대로라 옛 이미지도 뜬다. 비운 값은 어느 판도 읽지 않는다.
UPDATE delivery.shipment
   SET customs_clearance_no = NULL,
       customs_declaration_no = NULL
 WHERE customs_clearance_no IS NOT NULL
    OR customs_declaration_no IS NOT NULL;
