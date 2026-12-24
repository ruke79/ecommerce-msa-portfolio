package com.project.common.kafka.avro;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.avro.message.BinaryMessageDecoder;
import org.apache.avro.message.BinaryMessageEncoder;

/** UserCreatedRequest ↔ Avro. */
public class UserCreatedRequestAvroMapping implements AvroMapping<com.project.common.message.dto.request.UserCreatedRequest, com.project.common.avro.UserCreatedRequest> {

    @Override
    public Class<com.project.common.message.dto.request.UserCreatedRequest> dtoType() {
        return com.project.common.message.dto.request.UserCreatedRequest.class;
    }

    @Override
    public com.project.common.avro.UserCreatedRequest toRecord(com.project.common.message.dto.request.UserCreatedRequest d) {
        return com.project.common.avro.UserCreatedRequest.newBuilder()
                .setUserId(d.getUserId()).setImage(d.getImage()).setUsername(d.getUsername())
                .setNickname(d.getNickname()).setSynthetic(d.isSynthetic()).build();
    }

    @Override
    public com.project.common.message.dto.request.UserCreatedRequest toDto(com.project.common.avro.UserCreatedRequest r) {
        return com.project.common.message.dto.request.UserCreatedRequest.builder()
                .userId(r.getUserId()).image(r.getImage()).username(r.getUsername())
                .nickname(r.getNickname()).synthetic(r.getSynthetic()).build();
    }

    @Override
    public BinaryMessageEncoder<com.project.common.avro.UserCreatedRequest> encoder() {
        return com.project.common.avro.UserCreatedRequest.getEncoder();
    }

    private static final BinaryMessageEncoder<com.project.common.avro.UserCreatedRequest> PREVIOUS =
            AvroSchemaHistory.previousEncoder(com.project.common.avro.UserCreatedRequest.class, AvroSchemaHistory.USER_CREATED_PREVIOUS);

    /**
     * 합성 계정(v3 의 synthetic = true)만 v3 로 쓰고 나머지는 v2 로 쓴다 — 배포 도중 옛 소비자(coupon 등)가 진짜 가입을 읽지 못하면
     * 가입 쿠폰이 DLT 로 간다. 합성 가입은 스위치를 켠 뒤(배포가 끝난 뒤)에만 생긴다.
     * [JA] 合成アカウント(synthetic = true)だけ v3 で書き、残りは v2 で書く — デプロイ中の古い消費者が本物の登録を読めないと DLT へ行く。
     */
    @Override
    public BinaryMessageEncoder<com.project.common.avro.UserCreatedRequest> encoderFor(
            com.project.common.avro.UserCreatedRequest record) {
        return record.getSynthetic() ? encoder() : PREVIOUS;
    }

    @Override
    public BinaryMessageDecoder<com.project.common.avro.UserCreatedRequest> decoder() {
        // v1(email 있음) · v2(synthetic 없음 — false 로 읽힌다)로 쓴 레코드도 읽는다 — 배포 도중 옛 user-service 가 쓴 것(AvroSchemaHistory).
        // [JA] v1(email あり) · v2(synthetic なし — false として読む)で書かれたレコードも読む — 配備途中の古い user-service が書いたもの。
        return com.project.common.avro.UserCreatedRequest.createDecoder(
                AvroSchemaHistory.store(AvroSchemaHistory.USER_CREATED));
    }
}
