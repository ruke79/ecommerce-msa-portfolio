package com.project.common.kafka.avro;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.apache.avro.Schema;
import org.apache.avro.SchemaNormalization;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.message.BinaryMessageEncoder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.project.common.message.dto.request.UserCreatedRequest;

/**
 * user-created v3 — 합성 고객 표시 {@code synthetic}(docs/133 §5-3). 배포 도중 옛 user-service(v2)가 쓴 레코드도 읽혀야 한다.
 * [JA] user-created v3 — 合成顧客の印。配備の途中で古い user-service(v2)が書いたレコードも読めなければならない。
 */
@DisplayName("user-created v3 — synthetic 표시")
class UserCreatedSyntheticSchemaTest {

    private static Schema history(String resource) throws Exception {
        try (InputStream in = UserCreatedSyntheticSchemaTest.class.getClassLoader().getResourceAsStream(resource)) {
            return new Schema.Parser().parse(in);
        }
    }

    @Test
    @DisplayName("🔴 표시가 왕복한다 — 합성은 true, 보통 가입은 false")
    void flagRoundTrips() {
        UserCreatedRequestAvroMapping mapping = new UserCreatedRequestAvroMapping();
        AvroDtoSerializer<UserCreatedRequest> out = new AvroDtoSerializer<>(mapping);
        AvroDtoDeserializer<UserCreatedRequest> in = new AvroDtoDeserializer<>(mapping);

        UserCreatedRequest synthetic = UserCreatedRequest.builder().userId(9001L).nickname("j").synthetic(true).build();
        UserCreatedRequest regular = UserCreatedRequest.builder().userId(7L).nickname("n").build();

        assertThat(in.deserialize("user-created", out.serialize("user-created", synthetic)).isSynthetic()).isTrue();
        assertThat(in.deserialize("user-created", out.serialize("user-created", regular)).isSynthetic()).isFalse();
    }

    @Test
    @DisplayName("🔴 옛 v2 레코드(표시 없음) — 읽히고 false · v2 는 지금 스키마와 지문이 다르다(이력이 없으면 못 읽는다)")
    void v2RecordIsReadable() throws Exception {
        Schema v2 = history("avro-history/UserCreatedRequest-v2.avsc");
        assertThat(SchemaNormalization.parsingFingerprint64(v2))
                .isNotEqualTo(SchemaNormalization.parsingFingerprint64(com.project.common.avro.UserCreatedRequest.getClassSchema()));
        GenericRecord r = new GenericData.Record(v2);
        r.put("userId", 42L);
        r.put("nickname", "옛사람");
        ByteBuffer b = new BinaryMessageEncoder<GenericRecord>(GenericData.get(), v2).encode(r);
        byte[] data = new byte[b.remaining()];
        b.get(data);

        UserCreatedRequest dto = new AvroDtoDeserializer<>(new UserCreatedRequestAvroMapping()).deserialize("user-created", data);

        assertThat(dto.getUserId()).isEqualTo(42L);
        assertThat(dto.isSynthetic()).isFalse();
    }

    @Test
    @DisplayName("옛 JSON(표시 없음 · CDC · e2e)도 false 로 읽힌다")
    void legacyJsonIsNotSynthetic() {
        UserCreatedRequest dto = new AvroDtoDeserializer<>(new UserCreatedRequestAvroMapping())
                .deserialize("user-created", "{\"userId\":42,\"nickname\":\"n\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(dto.isSynthetic()).isFalse();
        UserCreatedRequest json = new AvroDtoDeserializer<>(new UserCreatedRequestAvroMapping())
                .deserialize("user-created", "{\"userId\":43,\"synthetic\":true}".getBytes(StandardCharsets.UTF_8));
        assertThat(json.isSynthetic()).isTrue();
    }
}
