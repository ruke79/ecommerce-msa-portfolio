#!/usr/bin/env python3
"""検索の限界組み合わせ測定 · 二エンジン比較 — limit-set.tsv(ops/tools/limit-set.py)の行ごとに公開検索 API を客と同じ形で呼ぶ。


  run      行ごとに三回(順番に · 一度にひとつ — '見つからず' = 上限を超えた 200 searchTimedOut、以前の 503 と同じ失敗): ① db   ページサイズ PAGE_SIZE — その条件の最初のリクエスト(結果キャッシュは空)
                                                ② cache 同じページサイズ — Redis 検索結果キャッシュが答える
                                                ③ db2  ページサイズ PAGE_SIZE+1 — 別のキャッシュキーなので再びエンジン(バッファは温まった後)
           → OUT(既定 ~/loadtest/limit-set/run-<UTC>.jsonl) 行ごとに {id, class, pass, code, ms, n, total, ids, engine, retry_after}
           ⚠️ キャッシュキーにはページサイズまで入る(docs/111 §1-2) — 同じ日に測り直すなら PAGE_SIZE を変える(20 → 22 → 24 …、60分過ぎればまた空になる)。
  compare  二つの run ファイル(例: PostgreSQL · ES)を比べる — db 回の時間 · コード、same=yes 行は最初のページの商品 id が同じか(順序まで)、
           same=no 行(名前検索)は件数と最初のページの重なりだけ。

使い方(本番ノード — 客の少ない時間 · バックアップ窓の外、毎日試験 · デプロイと重ならないように):
  python3 -I ops/tools/limit-run.py run                         # ~/loadtest/limit-set/limit-set.tsv を PAGE_SIZE 20 で
  PAGE_SIZE=22 python3 -I ops/tools/limit-run.py run            # 同じ日の二回目
  python3 -I ops/tools/limit-run.py compare <pg.jsonl> <es.jsonl>
  EXTRA=ops/tools/limit-set-bigram.tsv python3 -I ops/tools/limit-run.py run   # v2b — 同じ 70行の後に二文字検索語の行(docs/111 §2-8 ③)
環境変数: BASE(https://www.ysyproject.com) · SET(~/loadtest/limit-set/limit-set.tsv) · PAGE_SIZE(20) · GAP_MS(500 — リクエスト間)
          EXTRA(SET の後に付け足す一覧 — ':' で複数、同じ見出し行 · id が重なれば拒否。正解件数が分からない行は expect を空にする — 件数違いから外れる)
          TIMEOUT_S(15) · OUT · UTC_HHMM(試験)
          CONCURRENCY(1) — 行を N の流れで同時に(流れごとに db · cache · db2 を順に)。12-08 の 70 秒のバーストのようにフィルター検索が二つ重なる時
            逐次の最悪(v2a 3.7 秒)が 5 秒上限の外へ押されるか — docs/93 §0-5 ⑥。行ごとに start · end(epoch 秒)を書き、要約に「重なり」を出す。
          ONLY(空 — すべて) — 選ぶ分類、例: ONLY=P0,P1
全リクエストに probe=limit-run(前段キャッシュを素通りする — no-store) · Accept: application/json(なければ CBOR)。
"""
import concurrent.futures
import datetime
import json
import os
import re
import sys
import threading
import time
import urllib.error
import urllib.request

ENV = os.environ
HOME_SET = os.path.expanduser("~/loadtest/limit-set")


def die(msg):
    print(f"⛔ {msg}", file=sys.stderr)
    sys.exit(1)


def int_env(name, default):
    v = ENV.get(name, str(default))
    if not re.fullmatch(r"[1-9][0-9]*", v):
        die(f"{name} は正の整数: [{v}]")
    return int(v)


def load_set(path):
    if not os.path.isfile(path):
        die(f"一覧がない: {path} — 先に ops/tools/limit-set.py")
    with open(path, encoding="utf-8") as fh:
        head = fh.readline().rstrip("\n").split("\t")
        if head[:6] != ["id", "class", "category", "expect", "same", "query"]:
            die(f"limit-set.tsv の見出し行が違う: {head}")
        return [dict(zip(head, line.rstrip("\n").split("\t"))) for line in fh if line.strip()]


def call(base, query, page_size, timeout):
    url = f"{base}/catalog-service/api/search?{query}{'&' if query else ''}page=1&pageSize={page_size}&probe=limit-run"
    req = urllib.request.Request(url, headers={"Accept": "application/json", "User-Agent": "limit-run", "X-Synthetic": "limit-run"})  # 指標で客と分ける(docs/118)
    t0 = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            body, code, hdr = r.read(), r.status, r.headers
    except urllib.error.HTTPError as e:
        body, code, hdr = e.read(), e.code, e.headers
    except Exception as e:  # 接続 · タイムアウト
        return {"code": 0, "ms": round((time.monotonic() - t0) * 1000), "err": type(e).__name__}
    ms = round((time.monotonic() - t0) * 1000)
    out = {"code": code, "ms": ms, "engine": hdr.get("X-Search-Engine"), "retry_after": hdr.get("Retry-After")}
    if code == 200:
        try:
            d = json.loads(body)
            content = (d.get("product") or {}).get("content") or []
            out.update(n=len(content), total=d.get("totalProducts"), ids=[c.get("id") for c in content])
            if d.get("searchTimedOut") is True:   # 上限を超えて '見つからず' 200(2026-12-06 前は 503) — 失敗として数える
                out["timed_out"] = d.get("timeoutReason") or "yes"
        except ValueError:
            out["err"] = "json"
    return out


def run():
    hhmm = ENV.get("UTC_HHMM") or datetime.datetime.now(datetime.timezone.utc).strftime("%H%M")
    if not re.fullmatch(r"[0-9]{4}", hhmm):
        die(f"UTC_HHMM の形: [{hhmm}]")
    if 245 <= int(hhmm) <= 515:
        die("バックアップ · 整理の時間帯(02:45 ~ 05:15 UTC)だ — 避けてやり直す")
    base = ENV.get("BASE", "https://www.ysyproject.com").rstrip("/")
    rows = load_set(os.path.expanduser(ENV.get("SET", os.path.join(HOME_SET, "limit-set.tsv"))))
    for extra in filter(None, ENV.get("EXTRA", "").split(":")):   # v2b の二文字行のように固定一覧の後に付け足す行 — 一覧は抜き直さない
        more = load_set(os.path.expanduser(extra))
        dup = {r["id"] for r in rows} & {r["id"] for r in more}
        if dup:
            die(f"EXTRA {extra} の id が重なる: {sorted(dup)[:5]}")
        rows += more
    only = [c for c in ENV.get("ONLY", "").split(",") if c]
    if only:
        rows = [r for r in rows if r["class"] in only]
        if not rows:
            die(f"ONLY={','.join(only)} に合う行がない")
    ps, gap, timeout = int_env("PAGE_SIZE", 20), int_env("GAP_MS", 500) / 1000, int_env("TIMEOUT_S", 15)
    conc = int_env("CONCURRENCY", 1)
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = os.path.expanduser(ENV.get("OUT", os.path.join(HOME_SET, f"run-{stamp}.jsonl")))
    os.makedirs(os.path.dirname(out), exist_ok=True)
    print(f">>> {len(rows)}行 × 三回(db · cache · db2) · ページサイズ {ps}/{ps + 1} · リクエスト間 {gap}s · 同時 {conc} → {out}", flush=True)
    lock = threading.Lock()
    with open(out, "w", encoding="utf-8") as fh:
        def one(r):   # 行一つ — 三つの回は順に(同じ行のキャッシュの回が db の回の後に来るように)
            for name, size in (("db", ps), ("cache", ps), ("db2", ps + 1)):
                start = time.time()
                res = call(base, r["query"], size, timeout)
                rec = {"id": r["id"], "class": r["class"], "same": r["same"], "expect": r["expect"], "pass": name,
                       "page_size": size, "conc": conc, "start": round(start, 3), "end": round(time.time(), 3), **res}
                with lock:
                    fh.write(json.dumps(rec, ensure_ascii=False) + "\n")
                    fh.flush()
                time.sleep(gap)
            with lock:
                print(f"  {r['id']} {r['class']:3} {res.get('code')} {res.get('ms')}ms", flush=True)
        with concurrent.futures.ThreadPoolExecutor(max_workers=conc) as pool:
            for f in [pool.submit(one, r) for r in rows]:
                f.result()
    summary(out)


def read(path):
    with open(path, encoding="utf-8") as fh:
        return [json.loads(line) for line in fh if line.strip()]


def pct(xs, p):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(round(p / 100 * (len(xs) - 1))))] if xs else 0


def summary(path):
    recs = read(path)
    print(f"{'区分':4} {'回':5} {'行':>3} {'200':>4} {'見つからず':>4} {'503':>4} {'その他':>4} {'中央ms':>7} {'p95ms':>7} {'最大ms':>7} {'件数違い':>6}")
    for cls in sorted({r["class"] for r in recs}):
        for p in ("db", "cache", "db2"):
            rs = [r for r in recs if r["class"] == cls and r["pass"] == p]
            if not rs:
                continue
            ok = [r for r in rs if r["code"] == 200 and not r.get("timed_out")]
            slow = [r for r in rs if r["code"] == 200 and r.get("timed_out")]
            bad = [r for r in ok if wrong_count(r)]
            print(f"{cls:4} {p:5} {len(rs):>3} {len(ok):>4} {len(slow):>4} {sum(r['code'] == 503 for r in rs):>4} "
                  f"{sum(r['code'] not in (200, 503) for r in rs):>4} {pct([r['ms'] for r in rs], 50):>7} "
                  f"{pct([r['ms'] for r in rs], 95):>7} {max(r['ms'] for r in rs):>7} {len(bad):>6}")
    db = [r for r in recs if r["pass"] in ("db", "db2") and "start" in r]
    if db and any(r.get("conc", 1) > 1 for r in db):   # エンジンまで行った回のうち他のエンジンの回と時間が重なった分 — 同時実行が実際に起きたか
        hit = sum(any(o is not r and o["start"] < r["end"] and r["start"] < o["end"] for o in db) for r in db)
        print(f">>> 同時 {max(r.get('conc', 1) for r in db)} — db · db2 の回 {len(db)} のうち他の db · db2 と重なったもの {hit}")
    print(f">>> 原文 {path}")


def wrong_count(r):
    """正解件数と受け取った件数が食い違うか — 正解がページより少なければ正確に同じ、多ければ一ページが満杯であるべき。"""
    e = r.get("expect", "")
    if not re.fullmatch(r"[0-9]+", e) or r.get("same") != "yes":
        return False
    e = int(e)
    return r.get("n") != min(e, r["page_size"])


def compare(a_path, b_path):
    a = {(r["id"], r["pass"]): r for r in read(a_path)}
    b = {(r["id"], r["pass"]): r for r in read(b_path)}
    ids = sorted({k[0] for k in a} & {k[0] for k in b})
    if not ids:
        die("二つのファイルに同じ id がない — 同じ limit-set.tsv で測ったものか")
    print(f"{'id':5} {'区分':4} {'Aコード':>5} {'Ams':>6} {'Bコード':>5} {'Bms':>6}  結果")
    diff = same = 0
    for i in ids:
        x, y = a.get((i, "db")), b.get((i, "db"))
        if not x or not y:
            continue
        if x["code"] != 200 or y["code"] != 200:
            verdict = "比較不可(200 でない)"
        elif x.get("timed_out") or y.get("timed_out"):
            verdict = f"比較不可(見つからず — A {'はい' if x.get('timed_out') else 'いいえ'} · B {'はい' if y.get('timed_out') else 'いいえ'})"
        elif x["same"] == "yes":
            ok = x.get("ids") == y.get("ids")
            same, diff = same + ok, diff + (not ok)
            verdict = "同じ" if ok else f"違う — A {len(x.get('ids') or [])}個 · B {len(y.get('ids') or [])}個"
        else:
            sa, sb = set(x.get("ids") or []), set(y.get("ids") or [])
            verdict = f"名前: 件数 A {len(sa)} · B {len(sb)} · 重なり {len(sa & sb)}"
        print(f"{i:5} {x['class']:4} {x['code']:>5} {x['ms']:>6} {y['code']:>5} {y['ms']:>6}  {verdict}")
    print(f">>> フィルター行の最初のページ: 同じ {same} · 違う {diff}  (A={a_path} · B={b_path})")
    return 1 if diff else 0


def main():
    if len(sys.argv) >= 2 and sys.argv[1] == "run":
        run()
    elif len(sys.argv) == 4 and sys.argv[1] == "compare":
        sys.exit(compare(sys.argv[2], sys.argv[3]))
    elif len(sys.argv) == 3 and sys.argv[1] == "summary":
        summary(sys.argv[2])
    else:
        die("使い方: limit-run.py run | summary <run.jsonl> | compare <A.jsonl> <B.jsonl>")


if __name__ == "__main__":
    main()
