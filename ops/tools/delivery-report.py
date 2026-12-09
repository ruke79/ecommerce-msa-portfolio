#!/usr/bin/env python3
"""配送トラフィック試験レポート(docs/108 §1) — ops/53 delivery-report が DB から抜いた TSV 三つで遅延 · 止まった注文を数える。

入力(結果フォルダ内):
  delivery-orders.tsv      order_id · order_status · PAID 時刻 · DISPATCHED 時刻 · DELIVERED 時刻(order-status アウトボックス行、epoch 秒、なければ空欄)
  delivery-deliveries.tsv  order_id · 配送作成時刻 · 最初の送り状時刻 · 最後の配達完了時刻 · 滞ったポーリング数
  delivery-outbox.tsv      名前 · まだ STARTED のアウトボックス行数
出力: delivery-report.md(同じフォルダ) + 画面。終了コード 1 = 止まった注文がある(決済済みなのに配送がない · 配達済みなのに注文が DELIVERED でない)。
"""
import os
import sys


def num(text):
    text = (text or "").strip()
    return float(text) if text else None


def read_tsv(path, width):
    rows = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line:
                continue
            cols = line.split("\t")
            if len(cols) != width:
                raise SystemExit(f"{os.path.basename(path)}: 列が {len(cols)}個(期待 {width}) — {line[:80]}")
            rows.append(cols)
    return rows


def pct(values, q):
    if not values:
        return None
    s = sorted(values)
    k = max(0, min(len(s) - 1, int(round(q * (len(s) - 1)))))
    return s[k]


def fmt(v):
    return "-" if v is None else f"{v:.1f}"


def main(d):
    orders = {r[0]: {"status": r[1], "paid": num(r[2]), "dispatched": num(r[3]), "delivered": num(r[4])}
              for r in read_tsv(os.path.join(d, "delivery-orders.tsv"), 5)}
    deliveries = {r[0]: {"created": num(r[1]), "tracking": num(r[2]), "carrier_delivered": num(r[3]), "overdue": int(r[4] or 0)}
                  for r in read_tsv(os.path.join(d, "delivery-deliveries.tsv"), 5)}
    outbox = {r[0]: int(r[1]) for r in read_tsv(os.path.join(d, "delivery-outbox.tsv"), 2)}

    legs = {"入金確認 → 配送作成": [], "送り状 → 注文 DISPATCHED": [], "宅配完了 → 注文 DELIVERED": []}
    stuck = []
    by_status = {}
    overdue = 0
    for oid, o in orders.items():
        by_status[o["status"]] = by_status.get(o["status"], 0) + 1
        dl = deliveries.get(oid)
        if o["paid"] is not None and dl is None:
            stuck.append(f"{oid}: 決済済みなのに配送がない")
            continue
        if dl is None:
            continue
        overdue += dl["overdue"]
        if o["paid"] is not None and dl["created"] is not None:
            legs["入金確認 → 配送作成"].append(dl["created"] - o["paid"])
        if dl["tracking"] is not None:
            if o["dispatched"] is None and o["delivered"] is None:
                stuck.append(f"{oid}: 送り状があるのに注文が DISPATCHED でない")
            elif o["dispatched"] is not None:
                legs["送り状 → 注文 DISPATCHED"].append(o["dispatched"] - dl["tracking"])
        if dl["carrier_delivered"] is not None:
            if o["delivered"] is None:
                stuck.append(f"{oid}: 宅配は配達完了なのに注文が DELIVERED でない")
            else:
                legs["宅配完了 → 注文 DELIVERED"].append(o["delivered"] - dl["carrier_delivered"])

    out = [f"# 配送トラフィック試験レポート — {os.path.basename(os.path.normpath(d))}", "",
           f"- 試験注文 {len(orders)}件 · 状態 " + " · ".join(f"{k} {v}" for k, v in sorted(by_status.items())),
           f"- 滞ったポーリング(配達前 · 次の照会時刻を 2分以上過ぎた) {overdue}",
           "- まだ STARTED のアウトボックス行 " + " · ".join(f"{k} {v}" for k, v in sorted(outbox.items())), "",
           "| 区間 | 件数 | p50 秒 | p95 秒 | 最大 秒 |", "|---|---:|---:|---:|---:|"]
    for name, v in legs.items():
        out.append(f"| {name} | {len(v)} | {fmt(pct(v, 0.5))} | {fmt(pct(v, 0.95))} | {fmt(max(v) if v else None)} |")
    out += ["", f"## 止まった注文 {len(stuck)}"] + [f"- {x}" for x in stuck[:50]]
    if len(stuck) > 50:
        out.append(f"- … 他 {len(stuck) - 50}")
    out += ["", "> 実習クラスター基準。基準(案): 入金確認 → 配送作成 p95 < 10秒 · 送り状 → 注文 p95 < ポーリング周期 + 20秒 · 止まった注文 0 (docs/108 §1)."]
    text = "\n".join(out) + "\n"
    with open(os.path.join(d, "delivery-report.md"), "w", encoding="utf-8") as f:
        f.write(text)
    print(text, end="")
    return 1 if stuck else 0


if __name__ == "__main__":
    if len(sys.argv) != 2 or not os.path.isdir(sys.argv[1]):
        raise SystemExit("使い方: delivery-report.py <結果フォルダ>")
    sys.exit(main(sys.argv[1]))
