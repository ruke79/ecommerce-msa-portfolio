#!/usr/bin/env python3
# キャッシュ層のシャード割り当て — Java の CacheShardRing と同じ重み付き HRW(docs/120 §3 · §12-5)。
# Java とビットまで同じ主を出さなければならない — 違うと ops/76 retire-previous が主のキーを消す。
# 期待値は両方が共に読む common/src/test/resources/cache-shard-vectors.json(試験 CacheShardRingTest · CacheShardRingScriptTest)。
# 使い方: cache_shard_ring.py owner '<CACHE_REDIS_SHARDS>' < キー(行ごと) → 'シャードid' を行ごとに
#   ids '<一覧>'                    → シャード id を行ごとに(形が違えば止まる)
#   strays '<一覧>' <シャードid> < キー → そのシャードにあるが一覧の主がそのシャードでないキー(ops/76 retire-previous)
#   plan '<今>' '<新>' <ディレクトリ> → ディレクトリの keys.<シャードid> を読み、移る取り分だけ出す(キー名なし — ops/76 plan)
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


def ring_or_exit(spec):
    try:
        ring = parse(spec)
    except ValueError as e:
        sys.exit(str(e))
    if not ring:
        sys.exit("シャードがありません")
    return ring


def keys_of(stream):
    return [k for k in stream.read().split(b"\n") if k]


def plan(cur, new, folder):
    """今のリングのシャードごとにキーを新しいリングへ割り当て、移る分を数える — 出力は数とシャード id だけ。"""
    moved, total, flows = 0, 0, {}
    for sid, _ in cur:
        try:
            with open("%s/keys.%s" % (folder, sid), "rb") as f:
                keys = keys_of(f)
        except FileNotFoundError:
            keys = []
        for k in keys:
            total += 1
            to = owner(k, new)
            if to != sid:
                moved += 1
                flows[(sid, to)] = flows.get((sid, to), 0) + 1
    share = moved / total * 100 if total else 0.0
    print("  キー %d 件中 移動 %d 件(%.1f%%) — 理想的な最小は新しいシャードの取り分だけ" % (total, moved, share))
    for (a, b), c in sorted(flows.items()):
        print("    %s → %s  %d" % (a, b, c))
    gone = sorted({s for s, _ in cur} - {s for s, _ in new})
    if gone:
        print("  ⚠️ 新しい一覧から抜けるシャード: %s — その分はすべて移る(② の後 retire-previous が空にする)" % " ".join(gone))


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else ""
    if cmd == "owner" and len(sys.argv) == 3:
        ring = ring_or_exit(sys.argv[2])
        for line in keys_of(sys.stdin.buffer):
            print(owner(line, ring))
    elif cmd == "ids" and len(sys.argv) == 3:
        for sid, _ in ring_or_exit(sys.argv[2]):
            print(sid)
    elif cmd == "strays" and len(sys.argv) == 4:
        ring = ring_or_exit(sys.argv[2])
        out = sys.stdout.buffer
        for line in keys_of(sys.stdin.buffer):
            if owner(line, ring) != sys.argv[3]:
                out.write(line + b"\n")
    elif cmd == "plan" and len(sys.argv) == 5:
        plan(ring_or_exit(sys.argv[2]), ring_or_exit(sys.argv[3]), sys.argv[4])
    else:
        sys.exit("使い方: cache_shard_ring.py owner|ids|strays|plan … (冒頭を参照)")
