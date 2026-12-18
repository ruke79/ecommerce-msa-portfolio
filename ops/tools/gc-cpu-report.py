#!/usr/bin/env python3
"""GC 停止 × CPU 標本の判定(docs/92 X-16) — ops/tools/jvm-cpu-sampler.sh の出力フォルダを読む。

  python3 ops/tools/gc-cpu-report.py <出力フォルダ> [--min-ms 100] [--since 2026-12-18T10:00:00Z] [--until …]

停止ごとに一行(マークダウン表): 終わった時刻(UTC) · Pod · GC 番号 · 原因 · 停止 ms · User · Sys · Real · Real÷(User+Sys) ·
停止区間(前後 1 秒)のスロットル ms · そのノードの忙しさ % · steal % · 直前 2 秒以内のコードキャッシュ閾値の行 · 判定。

判定(事前に決めたもの — docs/92 X-16):
  CPU 飢餓   Real ≥ 2 × (User + Sys) かつ Real ≥ 50ms — GC スレッドが働く CPU をもらえなかった(スロットル · ノードの奪い合い)
  GC の仕事  それ以外 — 停止が長ければ GC のやることが多かったもの(別の仮説へ)
User · Sys · Real は JVM の gc,cpu 行(-Xlog:gc* — ops/53 jvm load … gclog=1)。
"""
import argparse
import bisect
import datetime as dt
import os
import re
import sys
from collections import Counter

# [2026-12-18T10:00:00.123+0000][123.456s][info][gc] GC(12) Pause Full (CodeCache GC Threshold) 100M->80M(371M) 1234.567ms
TS = r"^\[(?P<ts>\d{4}-\d\d-\d\dT[\d:.]+[+-]\d{4})\]"
PAUSE = re.compile(TS + r".*?\[gc\s*\] GC\((?P<id>\d+)\) (?P<kind>Pause [A-Za-z]+(?: [A-Za-z]+)*) \((?P<cause>[^)]*)\).* (?P<ms>[\d.]+)ms\s*$")
CPU = re.compile(TS + r".*?\[gc,cpu\s*\] GC\((?P<id>\d+)\) User=(?P<u>[\d.]+)s Sys=(?P<s>[\d.]+)s Real=(?P<r>[\d.]+)s")
TRIGGER = re.compile(TS + r".*?\[codecache\s*\] (?P<msg>Triggering (?:threshold|aggressive).*)$")

STARVED_RATIO = 2.0
STARVED_MIN_S = 0.05


def parse_ts(s):
    return dt.datetime.strptime(s, "%Y-%m-%dT%H:%M:%S.%f%z").timestamp()


def read_lines(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as f:
            return f.read().splitlines()
    except FileNotFoundError:
        return []


def samples(path):
    """'T <epoch>' の後の 'key value' 行 → [(epoch, {key: int})] 時刻順。"""
    out, cur = [], None
    for line in read_lines(path):
        parts = line.split()
        if len(parts) == 2 and parts[0] == "T":
            try:
                cur = (float(parts[1]), {})
            except ValueError:
                cur = None
                continue
            out.append(cur)
        elif cur is not None and parts:
            if parts[0] == "cpu" and len(parts) >= 5:  # /proc/stat の最初の行
                vals = [int(x) for x in parts[1:]]
                cur[1]["total"] = sum(vals)
                cur[1]["idle"] = vals[3] + (vals[4] if len(vals) > 4 else 0)
                cur[1]["steal"] = vals[7] if len(vals) > 7 else 0
            elif len(parts) == 2 and parts[1].isdigit():
                cur[1][parts[0]] = int(parts[1])
    out = [x for x in out if x[1]]
    out.sort(key=lambda x: x[0])
    return out


def window(series, t0, t1):
    """t0 より前の最後の標本と t1 より後の最初の標本 — 両方あって初めて区間を覆う。"""
    if not series:
        return None
    times = [x[0] for x in series]
    i = bisect.bisect_right(times, t0) - 1
    j = bisect.bisect_left(times, t1)
    if i < 0 or j >= len(series):
        return None
    return series[i][1], series[j][1]


def throttled_ms(series, t0, t1):
    w = window(series, t0, t1)
    if not w:
        return None
    a, b = w
    if "throttled_usec" in a and "throttled_usec" in b:
        return (b["throttled_usec"] - a["throttled_usec"]) / 1000.0
    if "throttled_time" in a and "throttled_time" in b:  # cgroup v1 — ns
        return (b["throttled_time"] - a["throttled_time"]) / 1e6
    return None


def node_busy(series, t0, t1):
    w = window(series, t0, t1)
    if not w or "total" not in w[0]:
        return None
    a, b = w
    total = b["total"] - a["total"]
    if total <= 0:
        return None
    busy = 100.0 * (1 - (b["idle"] - a["idle"]) / total)
    steal = 100.0 * (b["steal"] - a["steal"]) / total
    return busy, steal


def pods_tsv(folder):
    nodes = {}
    for line in read_lines(os.path.join(folder, "pods.tsv")):
        f = line.split("\t")
        if len(f) >= 3:
            nodes[f[0]] = f[2]
    return nodes


def pauses(gc_lines):
    cpu = {}
    found = []
    for line in gc_lines:
        m = CPU.match(line)
        if m:
            cpu[m["id"]] = (float(m["u"]), float(m["s"]), float(m["r"]))
            continue
        m = PAUSE.match(line)
        if m:
            found.append((parse_ts(m["ts"]), m["id"], f'{m["kind"]} ({m["cause"]})', float(m["ms"])))
    return [(end, gid, what, ms, cpu.get(gid)) for end, gid, what, ms in found]


def triggers(lines):
    return [(parse_ts(m["ts"]), m["msg"]) for m in (TRIGGER.match(l) for l in lines) if m]


def fmt(v, spec):
    return "-" if v is None else format(v, spec)


def main():
    ap = argparse.ArgumentParser(description="GC 停止 × CPU 標本の判定(docs/92 X-16)")
    ap.add_argument("folder")
    ap.add_argument("--min-ms", type=float, default=100.0, help="これより短い停止は除く(既定 100)")
    ap.add_argument("--since", help="UTC ISO 時刻 — これより後の停止だけ")
    ap.add_argument("--until", help="UTC ISO 時刻 — これより前の停止だけ")
    a = ap.parse_args()
    if not os.path.isdir(a.folder):
        sys.exit(f"❌ フォルダがない: {a.folder}")

    def iso(s):
        return dt.datetime.fromisoformat(s.replace("Z", "+00:00")).timestamp() if s else None

    since, until = iso(a.since), iso(a.until)
    nodes = pods_tsv(a.folder)
    node_series = {}
    rows = []
    for name in sorted(os.listdir(a.folder)):
        if not name.endswith(".gc.log"):
            continue
        pod = name[: -len(".gc.log")]
        cpu_series = samples(os.path.join(a.folder, pod + ".cpu.log"))
        trig = triggers(read_lines(os.path.join(a.folder, pod + ".codecache.log")))
        node = nodes.get(pod)
        if node and node not in node_series:
            node_series[node] = samples(os.path.join(a.folder, f"node-{node}.cpu.log"))
        for end, gid, what, ms, uc in pauses(read_lines(os.path.join(a.folder, name))):
            if ms < a.min_ms or (since and end < since) or (until and end > until):
                continue
            start = end - ms / 1000.0
            thr = throttled_ms(cpu_series, start - 1, end + 1)
            nb = node_busy(node_series.get(node, []), start - 1, end + 1)
            near = [msg for t, msg in trig if start - 2 <= t <= end]
            ratio = verdict = None
            if uc:
                u, s, r = uc
                ratio = r / (u + s) if u + s > 0 else float("inf")
                verdict = "CPU 飢餓" if r >= STARVED_RATIO * (u + s) and r >= STARVED_MIN_S else "GC の仕事"
            rows.append((end, pod, gid, what, ms, uc, ratio, thr, nb, node, near[-1] if near else None, verdict or "gc,cpu なし"))

    rows.sort()
    print(f"# GC 停止 × CPU — {a.folder} (停止 ≥ {a.min_ms:g}ms)\n")
    print("| 終わり(UTC) | Pod | GC | 原因 | 停止 ms | User s | Sys s | Real s | Real÷(U+S) | スロットル ms | ノードの忙しさ % · steal % | コードキャッシュ閾値 | 判定 |")
    print("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    for end, pod, gid, what, ms, uc, ratio, thr, nb, node, near, verdict in rows:
        u, s, r = uc if uc else (None, None, None)
        nbs = "-" if nb is None else f"{node} {nb[0]:.0f} · {nb[1]:.0f}"
        when = dt.datetime.fromtimestamp(end, dt.timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
        print(f"| {when} | {pod} | {gid} | {what} | {ms:.1f} | {fmt(u, '.2f')} | {fmt(s, '.2f')} | {fmt(r, '.2f')} | "
              f"{fmt(ratio, '.1f')} | {fmt(thr, '.0f')} | {nbs} | {near or '-'} | {verdict} |")
    c = Counter(r[-1] for r in rows)
    print(f"\n停止 {len(rows)} 件 — " + (" · ".join(f"{k} {v}" for k, v in sorted(c.items())) or "なし"))
    print("判定: Real ≥ 2 × (User + Sys) かつ Real ≥ 50ms なら CPU 飢餓(docs/92 X-16 — 事前に決めた基準)")


if __name__ == "__main__":
    main()
