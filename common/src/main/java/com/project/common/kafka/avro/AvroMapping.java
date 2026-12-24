package com.project.common.kafka.avro;

import org.apache.avro.message.BinaryMessageDecoder;
import org.apache.avro.message.BinaryMessageEncoder;
import org.apache.avro.specific.SpecificRecord;

/**
 * DTO 하나와 Avro 레코드 하나 사이의 변환.
 *
 * <p><b>왜 리스너가 Avro 클래스가 아니라 DTO 를 계속 받는가.</b> 직렬화기·역직렬화기가 이 변환을
 * 품고 있어서, 리스너와 서비스는 DTO 만 다룬다. 전선(wire)만 Avro 다. Avro 생성 클래스를
 * 도메인 코드까지 끌고 들어가면 스키마를 바꿀 때마다 서비스 코드가 흔들리고, 생성 클래스의
 * {@code CharSequence}·{@code Instant} 같은 표현이 도메인에 새어 나온다.
 *
 * @param <D> 도메인 DTO
 * @param <R> 스키마에서 생성된 SpecificRecord
 *
 * <p>[JA] DTO 一つと Avro レコード一つの間の変換。
 * <b>なぜリスナーが Avro クラスではなく DTO を受け取り続けるのか。</b>シリアライザー · デシリアライザーがこの変換を抱えているので、リスナーとサービスは以前の DTO の
 * ままである。ワイヤーだけが Avro に変わる。Avro 生成クラスをドメインコードまで持ち込むと、スキーマを変えるたびにサービスコードが揺れ、生成クラスの
 * {@code CharSequence} · {@code Instant} のような表現がドメインに漏れ出す。D はドメイン DTO、R はスキーマから生成された SpecificRecord。
 */
public interface AvroMapping<D, R extends SpecificRecord> {

    Class<D> dtoType();

    R toRecord(D dto);

    D toDto(R record);

    /** 생성 클래스의 {@code getEncoder()} — 단일 객체 인코딩(마커 + 지문 + 본문). [JA] 生成クラスの {@code getEncoder()} — 単一オブジェクトエンコーディング(マーカー + フィンガープリント + 本文)。 */
    BinaryMessageEncoder<R> encoder();

    /**
     * 이 레코드를 쓸 인코더 — 기본은 {@link #encoder()}(지금 스키마).
     *
     * <p>스키마를 바꾸면 지문이 달라져, 배포 도중 <b>옛 소비자 파드</b>는 새 작성자가 쓴 레코드를 하나도 읽지 못한다(모르는 지문 →
     * 역직렬화 실패 → DLT). 그래서 새 스키마가 꼭 필요한 레코드(새 필드에 기본값 아닌 값 · 새 enum 값)만 새 스키마로 쓰고, 나머지는
     * 한 릴리스 동안 앞 스키마로 쓴다 — 옛 소비자가 읽는 바이트가 바뀌지 않는다. 다음 릴리스에서 이 갈래를 지운다.
     *
     * <p>[JA] このレコードを書くエンコーダー — 既定は今のスキーマ。スキーマを変えると指紋が変わり、デプロイ中の古い消費者は新しい
     * 書き手のレコードを一つも読めない(DLT)。新スキーマが必要なレコードだけ新スキーマで書き、残りは一リリースの間、前のスキーマで書く。
     */
    default BinaryMessageEncoder<R> encoderFor(R record) {
        return encoder();
    }

    /**
     * 생성 클래스의 {@code getDecoder()} 또는 {@code createDecoder(SchemaStore)}. 기본 디코더는 자기
     * 스키마의 지문만 안다. 옛 스키마로 쓰인 레코드를 읽으려면 {@code SchemaStore} 에 옛 스키마를
     * 등록한 디코더를 돌려주면 된다 — 진화의 핵심이다.
     *
     * <p>[JA] 生成クラスの {@code getDecoder()} または {@code createDecoder(SchemaStore)}。デフォルトのデコーダーは自分のスキーマのフィンガープリントしか知らない。
     * 古いスキーマで書かれたレコードを読むには、{@code SchemaStore} に古いスキーマを登録したデコーダーを返せばよい — 進化の核心である。
     */
    BinaryMessageDecoder<R> decoder();
}
