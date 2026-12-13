package com.project.common.redis.shard;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 캐시층 샤드 배정 — 가중 HRW(rendezvous hashing, docs/120 §3 · DDIA 2판 7장 '콘시스턴트 해싱').
 *
 * <p>키마다 모든 샤드에 점수 {@code murmur3(키 · 0x00 · 샤드id#i)} 를 매겨 가장 큰 샤드가 주인이다. 두 성질(책의 정의):
 * <ul>
 *   <li>고르게 — 해시가 고르니 각 샤드가 1/N(무게 비례).
 *   <li>적게 옮김 — 샤드 하나를 더하면 <b>새 샤드가 이긴 키만</b> 옮긴다(약 1/(N+1)). {@code hash % N} 은 N 이 3 → 4 에서 약 75% 가 옮는다(책 그림 7-3).
 * </ul>
 *
 * <p>무게 w 는 가상 항목 w 개({@code id#0 … id#w-1})로 — 그 가운데 최댓값을 쓰므로 이길 확률이 정확히 w / Σw 이고, 부동소수(로그)가 없어
 * 자바와 파이썬({@code ops/76})이 비트까지 같은 주인을 낸다(시험 벡터 {@code cache-shard-vectors.json}).
 * 해시는 murmur3 x64_128 의 앞 64비트(부호 없는 비교) — 자바 {@code Object.hashCode()} 는 프로세스마다 다를 수 있어 쓰지 않는다(책).
 *
 * <p>[JA] キャッシュ層のシャード割り当て — 重み付き HRW。重みは仮想項目の数で表し、浮動小数を使わないので Java と Python が同じ主を出す。
 * ハッシュは murmur3 x64_128 の先頭 64 ビット(符号なし比較)。
 */
public final class CacheShardRing {

    /** 샤드 하나 — id 는 해시의 정체(주소를 바꿔도 키가 옮지 않는다), 주소는 이름(IP 금지 — 가드 B-124 ④). */
    // [JA] シャード一つ — id はハッシュの正体(アドレスを変えてもキーは移らない)、アドレスは名前(IP 禁止 — ガード B-124 ④)。
    public record Shard(String id, String host, int port, int weight) {
        public Shard {
            Objects.requireNonNull(id);
            Objects.requireNonNull(host);
            if (weight < 1 || weight > 16) throw new IllegalArgumentException("무게는 1 ~ 16: " + id);
        }
    }

    // id@host:port 또는 id@host:port*무게 — 예: cache-redis-0@cache-redis-0.redis.svc.cluster.local:6379*2
    // [JA] id@host:port または id@host:port*重み
    private static final Pattern ENTRY = Pattern.compile("^([a-z0-9][a-z0-9-]{0,62})@([A-Za-z0-9.-]+):(\\d{1,5})(?:\\*(\\d{1,2}))?$");

    private final List<Shard> shards;
    private final byte[][][] labels;   // [샤드][가상 i] = "id#i" UTF-8
    // [JA] [シャード][仮想 i] = "id#i" UTF-8

    public CacheShardRing(List<Shard> shards) {
        if (shards.isEmpty()) throw new IllegalArgumentException("샤드가 없다");
        Set<String> ids = new LinkedHashSet<>();
        for (Shard s : shards) {
            if (!ids.add(s.id())) throw new IllegalArgumentException("샤드 id 가 겹친다: " + s.id());
        }
        this.shards = List.copyOf(shards);
        this.labels = new byte[shards.size()][][];
        for (int s = 0; s < shards.size(); s++) {
            Shard sh = shards.get(s);
            labels[s] = new byte[sh.weight()][];
            for (int i = 0; i < sh.weight(); i++) {
                labels[s][i] = (sh.id() + "#" + i).getBytes(StandardCharsets.UTF_8);
            }
        }
    }

    /** {@code CACHE_REDIS_SHARDS} 꼴을 읽는다 — 빈 값이면 빈 목록(스위치 꺼짐). */
    // [JA] CACHE_REDIS_SHARDS の形を読む — 空なら空の一覧(スイッチ オフ)。
    public static List<Shard> parse(String spec) {
        if (spec == null || spec.isBlank()) return List.of();
        List<Shard> out = new ArrayList<>();
        for (String raw : spec.split(",")) {
            String e = raw.trim();
            if (e.isEmpty()) continue;
            Matcher m = ENTRY.matcher(e);
            if (!m.matches()) throw new IllegalArgumentException("샤드 꼴이 아니다(id@host:port[*무게]): " + e);
            int port = Integer.parseInt(m.group(3));
            if (port < 1 || port > 65535) throw new IllegalArgumentException("포트: " + e);
            int weight = m.group(4) == null ? 1 : Integer.parseInt(m.group(4));
            out.add(new Shard(m.group(1), m.group(2), port, weight));
        }
        return Collections.unmodifiableList(out);
    }

    public List<Shard> shards() {
        return shards;
    }

    /** 주인 샤드 — 키는 직렬화된 바이트 전체(캐시 이름 접두사 포함). */
    // [JA] 主のシャード — キーはシリアライズされたバイト全体(キャッシュ名の接頭辞を含む)。
    public Shard ownerOf(byte[] key) {
        int best = 0;
        long bestScore = 0;
        boolean first = true;
        byte[] buf = null;
        for (int s = 0; s < labels.length; s++) {
            for (byte[] label : labels[s]) {
                int len = key.length + 1 + label.length;
                if (buf == null || buf.length != len) buf = new byte[len];
                System.arraycopy(key, 0, buf, 0, key.length);
                buf[key.length] = 0;
                System.arraycopy(label, 0, buf, key.length + 1, label.length);
                long score = Murmur3.hash64(buf);
                // 부호 없는 비교 — 같으면 앞의 샤드(목록 순서가 아니라 id 순서여야 두 언어가 같다 → 같은 점수는 사실상 없다, 그래도 id 로)
                // [JA] 符号なし比較 — 同点なら id の小さい方(両言語で同じになるように)
                if (first || Long.compareUnsigned(score, bestScore) > 0
                        || (score == bestScore && shards.get(s).id().compareTo(shards.get(best).id()) < 0)) {
                    best = s;
                    bestScore = score;
                    first = false;
                }
            }
        }
        return shards.get(best);
    }

    public Shard ownerOf(String key) {
        return ownerOf(key.getBytes(StandardCharsets.UTF_8));
    }

    /** murmur3 x64_128 의 앞 64비트(h1) · 씨앗 0 — Guava {@code murmur3_128().hashBytes(b).asLong()} 와 같은 값. */
    // [JA] murmur3 x64_128 の先頭 64 ビット(h1) · シード 0 — Guava murmur3_128().asLong() と同じ値。
    static final class Murmur3 {
        private static final long C1 = 0x87c37b91114253d5L;
        private static final long C2 = 0x4cf5ad432745937fL;

        private Murmur3() {
        }

        static long hash64(byte[] data) {
            long h1 = 0, h2 = 0;
            int len = data.length;
            int blocks = len / 16;
            for (int i = 0; i < blocks; i++) {
                long k1 = getLong(data, i * 16);
                long k2 = getLong(data, i * 16 + 8);
                k1 *= C1; k1 = Long.rotateLeft(k1, 31); k1 *= C2; h1 ^= k1;
                h1 = Long.rotateLeft(h1, 27); h1 += h2; h1 = h1 * 5 + 0x52dce729;
                k2 *= C2; k2 = Long.rotateLeft(k2, 33); k2 *= C1; h2 ^= k2;
                h2 = Long.rotateLeft(h2, 31); h2 += h1; h2 = h2 * 5 + 0x38495ab5;
            }
            int tail = blocks * 16;
            long k1 = 0, k2 = 0;
            switch (len & 15) {
                case 15: k2 ^= (long) (data[tail + 14] & 0xff) << 48;
                case 14: k2 ^= (long) (data[tail + 13] & 0xff) << 40;
                case 13: k2 ^= (long) (data[tail + 12] & 0xff) << 32;
                case 12: k2 ^= (long) (data[tail + 11] & 0xff) << 24;
                case 11: k2 ^= (long) (data[tail + 10] & 0xff) << 16;
                case 10: k2 ^= (long) (data[tail + 9] & 0xff) << 8;
                case 9:
                    k2 ^= (data[tail + 8] & 0xff);
                    k2 *= C2; k2 = Long.rotateLeft(k2, 33); k2 *= C1; h2 ^= k2;
                case 8: k1 ^= (long) (data[tail + 7] & 0xff) << 56;
                case 7: k1 ^= (long) (data[tail + 6] & 0xff) << 48;
                case 6: k1 ^= (long) (data[tail + 5] & 0xff) << 40;
                case 5: k1 ^= (long) (data[tail + 4] & 0xff) << 32;
                case 4: k1 ^= (long) (data[tail + 3] & 0xff) << 24;
                case 3: k1 ^= (long) (data[tail + 2] & 0xff) << 16;
                case 2: k1 ^= (long) (data[tail + 1] & 0xff) << 8;
                case 1:
                    k1 ^= (data[tail] & 0xff);
                    k1 *= C1; k1 = Long.rotateLeft(k1, 31); k1 *= C2; h1 ^= k1;
                default:
            }
            h1 ^= len; h2 ^= len;
            h1 += h2; h2 += h1;
            h1 = fmix(h1); h2 = fmix(h2);
            h1 += h2;
            return h1;
        }

        private static long getLong(byte[] b, int i) {
            return (b[i] & 0xffL) | (b[i + 1] & 0xffL) << 8 | (b[i + 2] & 0xffL) << 16 | (b[i + 3] & 0xffL) << 24
                    | (b[i + 4] & 0xffL) << 32 | (b[i + 5] & 0xffL) << 40 | (b[i + 6] & 0xffL) << 48 | (b[i + 7] & 0xffL) << 56;
        }

        private static long fmix(long k) {
            k ^= k >>> 33; k *= 0xff51afd7ed558ccdL; k ^= k >>> 33; k *= 0xc4ceb9fe1a85ec53L; k ^= k >>> 33;
            return k;
        }
    }
}
