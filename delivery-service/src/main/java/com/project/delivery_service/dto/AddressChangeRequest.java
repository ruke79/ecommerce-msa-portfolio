package com.project.delivery_service.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 배송지 변경. 발송 전에만 받아들여진다. */
// [JA] 配送先の変更。発送前にだけ受け付ける。
public record AddressChangeRequest(
        @Size(max = 80) String recipientName,
        @Size(max = 20) String recipientPhone,
        @Size(max = 12) String postalCode,
        @NotBlank @Size(max = 200) String addressLine1,
        @Size(max = 200) String addressLine2,
        @Size(max = 80) String city,
        @Size(max = 80) String state,
        // 코드("KR")도 이름("Korea, Republic of")도 온다 — 두 글자 코드로 바꾸는 일은 Delivery.changeAddress(CountryCodes)가 한다.
        // 여기서 2 로 자르면 이름은 변환에 닿기 전에 400 이다. 상한은 주문 주소(OrderAddressDto)와 같다.
        // [JA] コードも名前も来る — alpha-2 への変換は Delivery.changeAddress が行う。ここで 2 に絞ると名前は変換の前に 400 になる。
        @Size(max = 255) String country,
        @Size(max = 200) String deliveryMemo,
        /** 변경 사유. 분쟁 때 이력과 함께 읽힌다. */
        // [JA] 変更理由。紛争時に履歴と一緒に読まれる。
        @Size(max = 200) String reason) {
}
