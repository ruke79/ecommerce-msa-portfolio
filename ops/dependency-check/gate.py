#!/usr/bin/env python3
"""Dependency-Check のレポート(JSON)の CI ゲート — 基準一覧にない CVSS N 以上があれば失敗する(docs/137 P1)。


  gate.py <レポート.json> [--baseline ops/dependency-check/baseline.txt] [--min 7] [--write-baseline 日付]

- 抑制(suppression.xml)されたものはレポートの vulnerabilities にない — 誤検知 · 該当なしはそちらに置く。
- 基準一覧(baseline.txt)は「知っているが今は直せないもの」 — 行ごとに `パッケージ|CVE|期限|理由`。期限が過ぎると失敗する
  (黙って永遠に残らないように)。版番号はキーに入れない — 版を上げても同じ CVE が残れば同じことだ。
- 新しく出た CVSS N 以上 · 期限切れの基準 · もう出ない基準(消してよい行)を知らせる。最後のものは失敗ではない。
"""
import argparse, datetime, json, re, sys
from collections import defaultdict


def artifact(dep):
    for p in dep.get("packages") or []:
        m = re.match(r"pkg:([a-z]+)/(.+?)@", p.get("id", ""))
        if m:
            return f"{m.group(1)}:{m.group(2).replace('%40', '@').replace('%2F', '/')}"
    # Boot jar の内側の jar は packageUrl が空 — ファイル名から版番号を外す
    # 名前は 'service.jar: inner-1.2.jar' — 内側の jar がそのライブラリだ
    name = dep.get("fileName", "").split(": ")[-1]
    name = re.sub(r"\.jar$", "", name.split("/")[-1])
    return "jar:" + re.sub(r"-\d[\w.\-]*$", "", name)


def score(v):
    for k in ("cvssv4", "cvssv3"):
        s = (v.get(k) or {}).get("baseScore")
        if s is not None:
            return float(s)
    s = (v.get("cvssv2") or {}).get("score")
    return float(s) if s is not None else 0.0


def findings(report, minimum):
    out = defaultdict(lambda: [0.0, set()])
    for dep in report.get("dependencies", []):
        for v in dep.get("vulnerabilities") or []:
            s = score(v)
            if s >= minimum:
                key = f"{artifact(dep)}|{v['name']}"
                out[key][0] = max(out[key][0], s)
                out[key][1].add(dep.get("fileName", ""))
    return out


def read_baseline(path):
    base = {}
    try:
        lines = open(path, encoding="utf-8").read().splitlines()
    except FileNotFoundError:
        return base
    for n, line in enumerate(lines, 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split("|", 3)
        if len(parts) < 4:
            sys.exit(f"{path}:{n}: 形が違う — パッケージ|CVE|期限(YYYY-MM-DD)|理由")
        base[f"{parts[0]}|{parts[1]}"] = (datetime.date.fromisoformat(parts[2]), parts[3])
    return base


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("report")
    ap.add_argument("--baseline", default="ops/dependency-check/baseline.txt")
    ap.add_argument("--min", type=float, default=7.0)
    ap.add_argument("--write-baseline", metavar="UNTIL", help="今出ているものをすべて基準に書く(最初の一回)")
    ap.add_argument("--today", help=argparse.SUPPRESS)
    a = ap.parse_args()
    found = findings(json.load(open(a.report, encoding="utf-8")), a.min)
    if a.write_baseline:
        with open(a.baseline, "a", encoding="utf-8") as f:
            for k in sorted(found):
                f.write(f"{k}|{a.write_baseline}|TODO 理由\n")
        print(f"基準に {len(found)} 行を書いた — 理由を埋める")
        return 0
    today = datetime.date.fromisoformat(a.today) if a.today else datetime.date.today()
    base = read_baseline(a.baseline)
    new = sorted(k for k in found if k not in base)
    expired = sorted(k for k in found if k in base and base[k][0] < today)
    gone = sorted(k for k in base if k not in found)
    print(f"CVSS {a.min:g} 以上: {len(found)} 件 — 基準にある {len(found) - len(new)} · 新しいもの {len(new)} · 期限切れ {len(expired)}")
    for k in new:
        print(f"::error::新しい脆弱性 {k} (CVSS {found[k][0]:.1f}) — 修正 · 抑制(suppression.xml) · 基準(baseline.txt) のどれかに決める")
    for k in expired:
        print(f"::error::基準の期限({base[k][0]})が過ぎた {k} — 見直して期限を決め直すか直す")
    for k in gone:
        print(f"::notice::もう出ない — 基準から消してよい: {k}")
    return 1 if new or expired else 0


if __name__ == "__main__":
    sys.exit(main())
