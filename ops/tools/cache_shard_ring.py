#!/usr/bin/env python3
# キャッシュ層のシャード割り当て — Java の CacheShardRing と同じ重み付き HRW(docs/120 §3 · §12-5)。
# Java とビットまで同じ主を出さなければならない — 違うと ops/76 retire-previous が主のキーを消す。
# 期待値は両方が共に読む common/src/test/resources/cache-shard-vectors.json(試験 CacheShardRingTest · CacheShardRingScriptTest)。
# 使い方: cache_shard_ring.py owner '<CACHE_REDIS_SHARDS>' < キー(行ごと) → 'シャードid' を行ごとに
import re
import sys

M64 = (1 << 64) - 1
C1 = 0x87C37B91114253D5
C2 = 0x4CF5AD432745937F
ENTRY = re.compile(r"^([a-z0-9][a-z0-9-]{0,62})@([A-Za-z0-9.-]+):(\d{1,5})(?:\*(\d{1,2}))?$")


def _rotl(x, r):
    return ((x << r) | (x >> (64 - r))) & M64


def _fmix(k):
    k ^= k >> 33
    k = (k * 0xFF51AFD7ED558CCD) & M64
    k ^= k >> 33
    k = (k * 0xC4CEB9FE1A85EC53) & M64
    k ^= k >> 33
    return k


def murmur3_64(data: bytes) -> int:
    """murmur3 x64_128 の先頭 64 ビット(h1)、シード 0 — 符号なし整数。"""
    h1 = h2 = 0
    n = len(data)
    nblocks = n // 16
    for i in range(nblocks):
        k1 = int.from_bytes(data[i * 16:i * 16 + 8], "little")
        k2 = int.from_bytes(data[i * 16 + 8:i * 16 + 16], "little")
        k1 = (k1 * C1) & M64; k1 = _rotl(k1, 31); k1 = (k1 * C2) & M64; h1 ^= k1
        h1 = _rotl(h1, 27); h1 = (h1 + h2) & M64; h1 = (h1 * 5 + 0x52DCE729) & M64
        k2 = (k2 * C2) & M64; k2 = _rotl(k2, 33); k2 = (k2 * C1) & M64; h2 ^= k2
        h2 = _rotl(h2, 31); h2 = (h2 + h1) & M64; h2 = (h2 * 5 + 0x38495AB5) & M64
    tail = data[nblocks * 16:]
    t = len(tail)
    if t > 8:
        k2 = int.from_bytes(tail[8:], "little")
        k2 = (k2 * C2) & M64; k2 = _rotl(k2, 33); k2 = (k2 * C1) & M64; h2 ^= k2
    if t > 0:
        k1 = int.from_bytes(tail[:8], "little")
        k1 = (k1 * C1) & M64; k1 = _rotl(k1, 31); k1 = (k1 * C2) & M64; h1 ^= k1
    h1 ^= n; h2 ^= n
    h1 = (h1 + h2) & M64; h2 = (h2 + h1) & M64
    h1 = _fmix(h1); h2 = _fmix(h2)
    return (h1 + h2) & M64


def parse(spec):
    out = []
    for raw in (spec or "").split(","):
        e = raw.strip()
        if not e:
            continue
        m = ENTRY.match(e)
        if not m:
            raise ValueError("シャードの形ではない(id@host:port[*重み]): " + e)
        out.append((m.group(1), int(m.group(4) or 1)))
    return out


def owner(key: bytes, shards):
    """shards = [(id, 重み)] — 仮想項目 id#i のスコアが最大のシャード(同じなら id が小さい方)。"""
    best = None
    for sid, w in shards:
        for i in range(w):
            score = murmur3_64(key + b"\x00" + ("%s#%d" % (sid, i)).encode("utf-8"))
            if best is None or score > best[0] or (score == best[0] and sid < best[1]):
                best = (score, sid)
    return best[1]


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[1] != "owner":
        sys.exit("使い方: cache_shard_ring.py owner '<CACHE_REDIS_SHARDS>' < キーの行")
    ring = parse(sys.argv[2])
    if not ring:
        sys.exit("シャードがありません")
    for line in sys.stdin.buffer.read().split(b"\n"):
        if line:
            print(owner(line, ring))
