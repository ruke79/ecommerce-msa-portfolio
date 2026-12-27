package com.project.delivery_service.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 송장 등록 (판매자·물류).
 *
 * @param trackingNumber 송장번호. 테스트 택배사(SIMULATED)면 비워도 된다 — {@code SIM-<주문>-<상자>} 를 만든다(정상 진행 각본).
 *                       다른 각본을 보려면 SIMFAIL-·SIMEXC-·SIMINTL- 로 직접 적는다
 * @param sequenceNo 어느 상자인가. null 이면 송장이 없는 첫 상자에 붙이고, 그런 상자도 없으면
 *                   <b>새 상자를 만든다</b> — 분할 배송이 이 경로로 생긴다
 *
 * <p>[JA] 送り状登録(販売者・物流)。
 * trackingNumber: 送り状番号。テスト宅配業者(SIMULATED)なら空でもよい — {@code SIM-<注文>-<箱>} を作る(正常進行のシナリオ)。
 * 別のシナリオを見るには SIMFAIL-・SIMEXC-・SIMINTL- で直接書く。
 * sequenceNo: どの箱か。null なら送り状のない最初の箱に付け、そのような箱もなければ<b>新しい箱を作る</b> — 分割配送はこの経路で生じる。
 *
 * <p>🔒 통관번호(개인통관고유부호 · 신고번호)는 받지 않는다 — 읽는 곳이 없는 개인정보를 저장만 하고 있었다(보안 감사 D6). 옛 클라이언트가
 * 보내면 모르는 필드로 무시된다. 통관 대행을 붙이는 날에는 그때 넘기고 저장하지 않는 쪽부터 본다.
 * [JA] 通関番号(個人通関固有符号 · 申告番号)は受け取らない — 読む所のない個人情報を保存だけしていた。古いクライアントが送っても無視される。
 */
public record RegisterTrackingRequest(
        @NotBlank @Size(max = 30) String carrierCode,
        @Size(max = 60) String trackingNumber,
        Integer sequenceNo) {
}
