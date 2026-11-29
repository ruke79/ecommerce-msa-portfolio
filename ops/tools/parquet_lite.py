#!/usr/bin/env python3
"""표준 라이브러리만으로 읽는 작은 Parquet 리더 — Amazon ESCI(pyarrow 가 쓴 파일)를 읽으려고.

pip · venv 가 없는 작업 PC 에서도 돌게, 필요한 만큼만 구현했다:
  - 꼬리말: Thrift compact 프로토콜
  - 압축: UNCOMPRESSED · SNAPPY(순수 파이썬) · GZIP
  - 페이지: 사전 페이지 · 데이터 페이지 v1 (v2 는 거절)
  - 인코딩: PLAIN · PLAIN_DICTIONARY · RLE_DICTIONARY, 정의 수준은 RLE/비트 묶음
  - 형: BOOLEAN · INT32 · INT64 · DOUBLE · BYTE_ARRAY(UTF-8 문자열로)
  - 중첩(반복) 열은 지원하지 않는다 — 평평한 표만
[JA] 標準ライブラリだけで読む小さな Parquet リーダー — ESCI の平らな表(文字列 · 整数)に必要な分だけ。

사용: for row in read_rows(path, ["query", "product_id"]): ...
"""
import struct
import zlib

# ── Thrift compact ──────────────────────────────────────────────────────────


class _Thrift:
    def __init__(self, buf, pos=0):
        self.b = buf
        self.p = pos

    def byte(self):
        v = self.b[self.p]
        self.p += 1
        return v

    def varint(self):
        shift = result = 0
        while True:
            c = self.byte()
            result |= (c & 0x7F) << shift
            if not c & 0x80:
                return result
            shift += 7

    def zigzag(self):
        n = self.varint()
        return (n >> 1) ^ -(n & 1)

    def value(self, t):
        if t == 1:
            return True
        if t == 2:
            return False
        if t == 3:
            v = self.byte()
            return v - 256 if v > 127 else v
        if t in (4, 5, 6):
            return self.zigzag()
        if t == 7:
            v = struct.unpack_from("<d", self.b, self.p)[0]
            self.p += 8
            return v
        if t == 8:
            n = self.varint()
            v = bytes(self.b[self.p:self.p + n])
            self.p += n
            return v
        if t in (9, 10):
            h = self.byte()
            size, et = h >> 4, h & 0x0F
            if size == 15:
                size = self.varint()
            if et in (1, 2):   # 목록 안의 bool 은 한 바이트씩
            # [JA] リスト内の bool は 1 バイトずつ
                return [self.byte() == 1 for _ in range(size)]
            return [self.value(et) for _ in range(size)]
        if t == 11:
            size = self.varint()
            if size == 0:
                return {}
            kv = self.byte()
            return {self.value(kv >> 4): self.value(kv & 0x0F) for _ in range(size)}
        if t == 12:
            return self.struct()
        raise ValueError(f"thrift 형 {t}")

    def struct(self):
        out = {}
        last = 0
        while True:
            h = self.byte()
            if h == 0:
                return out
            delta, t = h >> 4, h & 0x0F
            fid = last + delta if delta else self.zigzag()
            out[fid] = self.value(t)
            last = fid


# ── Snappy(원시 블록) ────────────────────────────────────────────────────────
# [JA] ── Snappy(生ブロック)


def snappy_decompress(src):
    src = memoryview(src)
    p = 0
    shift = n = 0
    while True:
        c = src[p]
        p += 1
        n |= (c & 0x7F) << shift
        if not c & 0x80:
            break
        shift += 7
    out = bytearray()
    end = len(src)
    while p < end:
        tag = src[p]
        p += 1
        kind = tag & 3
        if kind == 0:
            ln = tag >> 2
            if ln >= 60:
                nb = ln - 59
                ln = int.from_bytes(src[p:p + nb], "little")
                p += nb
            ln += 1
            out += src[p:p + ln]
            p += ln
            continue
        if kind == 1:
            ln = ((tag >> 2) & 7) + 4
            off = ((tag >> 5) << 8) | src[p]
            p += 1
        elif kind == 2:
            ln = (tag >> 2) + 1
            off = src[p] | (src[p + 1] << 8)
            p += 2
        else:
            ln = (tag >> 2) + 1
            off = int.from_bytes(src[p:p + 4], "little")
            p += 4
        start = len(out) - off
        if off >= ln:
            out += out[start:start + ln]
        else:   # 겹치는 복사 — 무늬를 되풀이
        # [JA] 重なるコピー — 模様を繰り返す
            pat = out[start:]
            while ln > 0:
                take = pat[:ln]
                out += take
                ln -= len(take)
                pat = out[start:]
    if len(out) != n:
        raise ValueError(f"snappy 길이 {len(out)} != {n}")
    return bytes(out)


def _decompress(codec, data, size):
    if codec == 0:
        return data
    if codec == 1:
        return snappy_decompress(data)
    if codec == 2:
        return zlib.decompress(data, 31)
    raise ValueError(f"압축 {codec} 은 지원하지 않는다(UNCOMPRESSED · SNAPPY · GZIP 만)")


# ── RLE / 비트 묶음 혼합 ─────────────────────────────────────────────────────
# [JA] ── RLE / ビットパック混合


def _hybrid(buf, pos, end, bit_width, count):
    out = []
    width_bytes = (bit_width + 7) // 8
    mask = (1 << bit_width) - 1
    while len(out) < count and pos < end:
        shift = h = 0
        while True:
            c = buf[pos]
            pos += 1
            h |= (c & 0x7F) << shift
            if not c & 0x80:
                break
            shift += 7
        if h & 1:
            groups = h >> 1
            nbytes = groups * bit_width
            chunk = int.from_bytes(buf[pos:pos + nbytes], "little")
            pos += nbytes
            for i in range(groups * 8):
                out.append((chunk >> (i * bit_width)) & mask)
        else:
            run = h >> 1
            v = int.from_bytes(buf[pos:pos + width_bytes], "little")
            pos += width_bytes
            out.extend([v] * run)
    return out[:count]


def _plain(ptype, buf, pos, count):
    out = []
    if ptype == 6:
        for _ in range(count):
            ln = struct.unpack_from("<i", buf, pos)[0]
            pos += 4
            out.append(buf[pos:pos + ln].decode("utf-8", "replace"))
            pos += ln
    elif ptype == 2:
        out = list(struct.unpack_from(f"<{count}q", buf, pos))
    elif ptype == 1:
        out = list(struct.unpack_from(f"<{count}i", buf, pos))
    elif ptype == 5:
        out = list(struct.unpack_from(f"<{count}d", buf, pos))
    elif ptype == 0:
        out = [(buf[pos + i // 8] >> (i % 8)) & 1 == 1 for i in range(count)]
    else:
        raise ValueError(f"물리 형 {ptype}")
    return out


# ── 파일 ─────────────────────────────────────────────────────────────────────
# [JA] ── ファイル


def _footer(f):
    f.seek(-8, 2)
    n, magic = struct.unpack("<i4s", f.read(8))
    if magic != b"PAR1":
        raise ValueError("Parquet 파일이 아니다(git-lfs 포인터인가?)")
    f.seek(-8 - n, 2)
    return _Thrift(f.read(n)).struct()


def schema(path):
    """평평한 열 이름 → (물리 형, optional 인가)."""
    with open(path, "rb") as f:
        meta = _footer(f)
    cols = {}
    for el in meta[2][1:]:
        if 5 in el and el[5]:   # 자식이 있는 그룹 — 평평한 표가 아니다
        # [JA] 子を持つグループ — 平らな表ではない
            raise ValueError("중첩 열은 지원하지 않는다")
        cols[el[4].decode()] = (el.get(1), el.get(3, 0) == 1)
    return cols


def _column(f, chunk, ptype, optional):
    md = chunk[3]
    codec, total = md[4], md[5]
    pos = md.get(11) or md[9]
    f.seek(pos)
    raw = f.read(md[7] + 1024)
    p = 0
    dictionary = None
    values = []
    seen = 0
    while seen < total:
        t = _Thrift(raw, p)
        ph = t.struct()
        p = t.p
        csize, usize = ph[3], ph[2]
        if p + csize > len(raw):   # 머리말을 읽고 나니 모자라다 — 더 읽는다
        # [JA] ヘッダーを読んだら足りない — さらに読む
            f.seek(pos + p)
            raw = raw[:p] + f.read(csize + 1024)
        page = _decompress(codec, raw[p:p + csize], usize)
        p += csize
        if ph[1] == 2:
            dictionary = _plain(ptype, page, 0, ph[7][1])
            continue
        if ph[1] != 0:
            raise ValueError(f"페이지 형 {ph[1]}(데이터 페이지 v2 는 지원하지 않는다)")
        dh = ph[5]
        n = dh[1]
        q = 0
        if optional:
            ln = struct.unpack_from("<i", page, 0)[0]
            defs = _hybrid(page, 4, 4 + ln, 1, n)
            q = 4 + ln
        else:
            defs = [1] * n
        present = sum(defs)
        if dh[2] in (2, 8):
            bw = page[q]
            idx = _hybrid(page, q + 1, len(page), bw, present)
            vals = [dictionary[i] for i in idx]
        elif dh[2] == 0:
            vals = _plain(ptype, page, q, present)
        else:
            raise ValueError(f"인코딩 {dh[2]}")
        it = iter(vals)
        values.extend(next(it) if d else None for d in defs)
        seen += n
    return values


def read_rows(path, columns):
    """행 그룹마다 고른 열을 읽어 dict 를 하나씩 낸다."""
    cols = schema(path)
    for c in columns:
        if c not in cols:
            raise KeyError(f"열 {c} 가 없다 — 있는 열: {sorted(cols)}")
    with open(path, "rb") as f:
        meta = _footer(f)
        for rg in meta[4]:
            data = {}
            for chunk in rg[1]:
                name = b".".join(chunk[3][3]).decode()
                if name in columns:
                    ptype, optional = cols[name]
                    data[name] = _column(f, chunk, ptype, optional)
            n = rg[3]
            for i in range(n):
                yield {c: data[c][i] for c in columns}


if __name__ == "__main__":
    import sys
    print(schema(sys.argv[1]))
    for i, r in enumerate(read_rows(sys.argv[1], sys.argv[2].split(","))):
        print(r)
        if i >= int(sys.argv[3] if len(sys.argv) > 3 else 5):
            break
