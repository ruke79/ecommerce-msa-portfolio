package com.project.common.message.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AccessLevel;
import java.io.Serializable;

@Data
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Builder
// 이메일 필드는 없다(docs/48 §6-⑥) — 소비자(coupon·chat) 누구도 쓰지 않는다. 옛 프로듀서·CDC·e2e 의 JSON 에
// email 이 있어도 무시한다.
// [JA] メールアドレスのフィールドはない(docs/48 §6-⑥) — コンシューマー(coupon · chat)の誰も使わない。古いプロデューサー · CDC · e2e の JSON に
//      email があっても無視する。
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
public class UserCreatedRequest implements Serializable{

    
    private Long userId;
    private String image;
    private String username; 
    private String nickname; 

    /**
     * 합성 고객(매일 여정 — docs/133)인가. 받는 쪽은 가입 쿠폰을 발급하지 않는다. 옛 레코드 · JSON 에는 없다 — false.
     * [JA] 合成顧客か。受け側は加入クーポンを発行しない。古いレコード · JSON にはない — false。
     */
    private boolean synthetic;
}
