package com.project.common.ops;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * docs/120 §12-5 — 파이썬 {@code ops/tools/cache_shard_ring.py} 가 자바 {@code CacheShardRing} 과 같은 주인을 낸다(같은 시험 벡터 파일).
 * 다르면 {@code ops/76 retire-previous} 가 주인인 키를 지운다.
 * [JA] Python のリング計算が Java と同じ主を出す(共通の試験ベクトル)。違うと retire-previous が主のキーを消す。
 */
@DisplayName("ops/tools/cache_shard_ring.py — 자바와 같은 주인(시험 벡터)")
class CacheShardRingScriptTest {

    private static Path repoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        return cwd.getFileName().toString().equals("common") ? cwd.getParent() : cwd;
    }

    @Test
    @DisplayName("고리마다 모든 키 — 파이썬 주인 = 벡터(= 자바, CacheShardRingTest.sharedVectors)")
    void pythonMatchesVectors() throws Exception {
        JsonNode v;
        try (InputStream in = getClass().getResourceAsStream("/cache-shard-vectors.json")) {
            v = new ObjectMapper().readTree(in);
        }
        List<String> keys = new ArrayList<>();
        for (JsonNode c : v.get("cases")) {
            String k = c.get("key").asText();
            if (!k.isEmpty()) keys.add(k);    // 빈 키는 줄 나눔으로 보낼 수 없다 — 자바 쪽 시험이 본다
            // [JA] 空のキーは改行区切りで送れない — Java 側の試験が見る
        }
        int checked = 0;
        for (var ring : (Iterable<java.util.Map.Entry<String, JsonNode>>) v.get("rings")::fields) {
            Process p = new ProcessBuilder("python3", "-I", repoRoot().resolve("ops/tools/cache_shard_ring.py").toString(),
                    "owner", ring.getValue().asText()).redirectErrorStream(true).start();
            p.getOutputStream().write(String.join("\n", keys).getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().close();
            List<String> out = List.of(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim().split("\n"));
            assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as(String.join("\n", out)).isZero();
            int i = 0;
            for (JsonNode c : v.get("cases")) {
                if (c.get("key").asText().isEmpty()) continue;
                assertThat(out.get(i++)).as("%s / %s", ring.getKey(), c.get("key").asText())
                        .isEqualTo(c.get("owners").get(ring.getKey()).asText());
                checked++;
            }
        }
        assertThat(checked).isGreaterThanOrEqualTo(400);
    }
}
