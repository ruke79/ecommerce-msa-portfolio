#!/usr/bin/env python3
"""毎日の合成顧客ジャーニーの計画 · 状態 · 結果 (docs/133 §2 · §3 · §6) — ops/80-daily-journey.sh が呼ぶ。

  journey_plan.py plan   --date 2026-12-25 --salt-file F --state state.json --products 3 [--cap 300] [--withdraw-age 7] [--only signups=1,purchases=1,reviews=0]
  journey_plan.py apply  --date 2026-12-25 --state state.json --plan plan.json --log k6.log [--k6-exit 0]
  journey_plan.py record --dir ~/loadtest/journey --textfile /var/lib/node_exporter --result ok --reason "" [--summary summary.json] --now <epoch> …

plan  — その日の数(登録 0 ~ 50 · 退会 0 ~ 10 · 検索 1 ~ 100 · 購入 1 ~ 20 · レビュー 0 ~ 20)をその日のシード(日付 + リポジトリ外のソルト)で引き、
        状態(合成アカウント · 日をまたぐ注文)に合わせて減らす。同じ日 · 同じソルト · 同じ状態なら同じ計画になる(再現)。
apply — k6 が残した結果行(JOURNEY {…})を計画と突き合わせて判定し、状態を直す。計画にあるのに結果がない段階は失敗だ。
record — その日のファイル(<日付>.json) · runs.jsonl · textfile 指標(synthetic_journey.prom)を書く。スキップはその日の実際の結果 · 最後の結果の指標を上書きしない。

乱数は random モジュールを使わない — SHA-256(シード · 名前 · 番号)で引き、Python の版が変わっても同じ計画が出る。
秘密: ソルトはファイルからだけ読み、どこにも出力しない(シードは SHA-256 の先頭 16 文字 — ソルトを逆算できない)。アカウントのパスワードはここにない(k6 が鍵で作る)。
"""
import argparse
import datetime
import hashlib
import json
import os
import re
import sys
import tempfile
import urllib.parse

# 1 日の範囲(docs/133 §2 — ユーザーが決めた値)。
RANGES = {"signups": (0, 50), "withdrawals": (0, 10), "searches": (1, 100), "purchases": (1, 20), "reviews": (0, 20)}
# 購入の結末と割合(§3 · §9 ⑥) — A 最後まで · B 決済前の取消 · C 発送前の返金 · D 配送取消 → 返金 · E 発送後の取消(拒否を期待)
ENDINGS = (("A", 40), ("B", 15), ("C", 20), ("D", 10), ("E", 15))
DOMAIN = "synthetic.invalid"
OUTCOMES = ("ok", "failed", "slow", "short")
# これ以上追わない注文の段階。
TERMINAL = ("canceled", "refunded", "completed", "failed")
STEPS = ("signup", "search", "purchase", "followup", "review", "withdrawal")


class Rng:
    """SHA-256(シード:名前:番号) — 名前ごとに別の流れ(登録数を変えても購入の引きは変わらない)。"""

    def __init__(self, seed):
        self.seed = seed
        self.counters = {}

    def below(self, name, n):
        i = self.counters.get(name, 0)
        self.counters[name] = i + 1
        h = hashlib.sha256(f"{self.seed}:{name}:{i}".encode()).hexdigest()
        return int(h[:12], 16) % n

    def between(self, name, lo, hi):
        return lo + self.below(name, hi - lo + 1)


def seed_for(date, salt):
    return hashlib.sha256(f"{date.replace('-', '')}:{salt}".encode()).hexdigest()[:16]


def empty_state():
    return {"version": 1, "accounts": [], "orders": []}


def load_state(path):
    if not os.path.isfile(path):
        return empty_state()
    with open(path, encoding="utf-8") as f:
        state = json.load(f)
    if state.get("version") != 1:
        raise SystemExit(f"ERROR: 状態ファイルの version が 1 でない: {path}")
    state.setdefault("accounts", [])
    state.setdefault("orders", [])
    return state


def days_between(a, b):
    return (datetime.date.fromisoformat(b) - datetime.date.fromisoformat(a)).days


def active_accounts(state):
    return [a for a in state["accounts"] if not a.get("withdrawn")]


def open_orders(state):
    return [o for o in state["orders"] if o.get("stage") not in TERMINAL]


def make_plan(date, salt, state, products, cap=300, withdraw_age=7, only=None):
    """その日の計画。only = {'signups': 1, …} ならその段階の数をその値に(範囲の中で — P4 の小さな手動実行)。"""
    seed = seed_for(date, salt)
    rng = Rng(seed)
    drawn, reduced = {}, []
    for step, (lo, hi) in RANGES.items():
        drawn[step] = rng.between("count-" + step, lo, hi)
    counts = dict(drawn)
    for step, value in (only or {}).items():
        if step not in RANGES:
            raise SystemExit(f"ERROR: --only の段階名: {step}(可能: {' '.join(RANGES)})")
        lo, hi = RANGES[step]
        if not 0 <= value <= hi:
            raise SystemExit(f"ERROR: --only {step}={value} — 0 ~ {hi} の中でなければならない(範囲を超える数は作らない)")
        if value != counts[step]:
            reduced.append({"step": step, "from": counts[step], "to": value, "why": "only"})
            counts[step] = value

    def reduce(step, to, why):
        if to < counts[step]:
            reduced.append({"step": step, "from": counts[step], "to": to, "why": why})
            counts[step] = to

    active = active_accounts(state)
    # 登録 — 合成アカウントの上限(§5-6)。
    reduce("signups", max(0, cap - len(active)), "cap")
    serial = date.replace("-", "")
    signups = [f"sj-{serial}-{i + 1:02d}-{seed[:6]}@{DOMAIN}" for i in range(counts["signups"])]

    # 退会 — N 日を過ぎたアカウントのうち、追う注文が残るアカウントは除く(その注文の配送 · レビュー段階で使うアカウントが消える)。
    busy = {o["email"] for o in open_orders(state)}
    unreviewed = {o["email"] for o in state["orders"] if o.get("stage") == "completed" and not o.get("reviewed")}
    candidates = [a["email"] for a in active
                  if days_between(a["created"], date) >= withdraw_age and a["email"] not in busy and a["email"] not in unreviewed]
    reduce("withdrawals", min(counts["withdrawals"], len(candidates)), "candidates")
    withdrawals = []
    pool = sorted(candidates)
    for _ in range(counts["withdrawals"]):
        withdrawals.append(pool.pop(rng.below("withdraw", len(pool))))

    # 購入 — 今日退会しないアカウント + 今日登録するアカウント。合成商品がなければ買うものがない。
    buyers = sorted(a["email"] for a in active if a["email"] not in withdrawals) + signups
    if products <= 0:
        reduce("purchases", 0, "no-products")
    elif not buyers:
        reduce("purchases", 0, "no-accounts")
    purchases = []
    total = sum(w for _, w in ENDINGS)
    for i in range(counts["purchases"]):
        r, acc, ending = rng.below("ending", total), 0, ENDINGS[-1][0]
        for name, weight in ENDINGS:
            acc += weight
            if r < acc:
                ending = name
                break
        purchases.append({"n": i + 1, "email": buyers[rng.below("buyer", len(buyers))],
                          "product": rng.below("product", products), "ending": ending})

    # 日をまたぐ注文 — 終わっていないものはすべて今日もう一度見る(§2)。
    followups = [{"orderId": o["orderId"], "email": o["email"], "ending": o["ending"], "stage": o.get("stage"),
                  "rejected": bool(o.get("rejected")), "created": o["created"]}
                 for o in open_orders(state) if o["created"] < date]

    # レビュー — 受け取った注文(購入確定まで進んだもの)だけが候補。今日追っていて確定する注文も候補に入る(k6 がそのとき見る)。
    review_candidates = [{"orderId": o["orderId"], "email": o["email"], "product": o.get("product"), "stage": o.get("stage")}
                         for o in state["orders"]
                         if not o.get("reviewed") and o["ending"] in ("A", "E") and o.get("stage") != "failed"
                         and o["created"] < date and o["email"] not in withdrawals]
    if not review_candidates:
        reduce("reviews", 0, "no-received-orders")

    return {"date": date, "seed": seed, "drawn": drawn, "counts": counts, "reduced": reduced,
            "signups": signups, "searches": [rng.below("term", 1 << 20) for _ in range(counts["searches"])],
            "purchases": purchases, "followups": followups,
            "reviews": {"count": counts["reviews"], "candidates": review_candidates,
                        "rating": [rng.between("rating", 3, 5) for _ in range(counts["reviews"])],
                        "text": [rng.below("text", 1 << 20) for _ in range(counts["reviews"])]},
            "withdrawals": withdrawals}


def expected_keys(plan):
    """計画が約束した結果行 — (段階, キー)。レビュー · 検索は数で数える。"""
    keys = [("signup", e) for e in plan["signups"]]
    keys += [("purchase", str(p["n"])) for p in plan["purchases"]]
    keys += [("followup", str(f["orderId"])) for f in plan["followups"]]
    keys += [("withdrawal", e) for e in plan["withdrawals"]]
    return keys


def apply_results(date, state, plan, results, k6_exit=0):
    """結果行で状態を直し、要約を作る。戻り値: (新しい状態, 要約)。"""
    counts = {s: {o: 0 for o in OUTCOMES} for s in STEPS}
    problems, aborted = [], None
    accounts = {a["email"]: a for a in state["accounts"]}
    orders = {str(o["orderId"]): o for o in state["orders"]}
    seen = set()
    for r in results:
        step, outcome, key, data = r.get("step"), r.get("outcome"), str(r.get("key", "")), r.get("data") or {}
        if step == "abort":
            aborted = r.get("detail") or "k6 が途中で止まった"
            continue
        if step not in counts or outcome not in OUTCOMES:
            problems.append(f"知らない結果行: {step}/{outcome}")
            continue
        counts[step][outcome] += 1
        seen.add((step, key))
        if outcome == "failed":
            problems.append(f"{step} {key}: {r.get('detail') or '期待した結果ではない'}")
        if step == "signup" and outcome in ("ok", "slow"):
            accounts.setdefault(key, {"email": key, "created": date, "withdrawn": None})
        elif step == "purchase" and data.get("orderId") is not None:
            # 失敗しても作られた注文は残す — 明日もう一度見る(終わった段階なら追わない)
            oid = str(data["orderId"])
            orders[oid] = {"orderId": data["orderId"], "email": data.get("email"), "ending": data.get("ending"),
                           "product": data.get("product"), "created": date, "stage": data.get("stage") or "created",
                           "rejected": False, "reviewed": False}
        elif step == "followup" and key in orders:
            if data.get("stage"):
                orders[key]["stage"] = data["stage"]
            if data.get("rejected"):
                orders[key]["rejected"] = True
        elif step == "review" and outcome in ("ok", "slow") and key in orders:
            orders[key]["reviewed"] = True
        elif step == "withdrawal" and outcome in ("ok", "slow") and key in accounts:
            accounts[key]["withdrawn"] = date
    # 計画にあるのに結果がない段階 — 黙って抜けたものは失敗だ。
    for step, key in expected_keys(plan):
        if (step, key) not in seen:
            counts[step]["failed"] += 1
            problems.append(f"{step} {key}: 結果がない(実行されなかった)")
    for step, want in (("search", len(plan["searches"])), ("review", plan["reviews"]["count"])):
        got = sum(counts[step].values())
        if got < want:
            counts[step]["failed"] += want - got
            problems.append(f"{step}: 結果 {got} / 計画 {want}")
    failed = sum(c["failed"] for c in counts.values())
    if aborted:
        result, reason = "aborted", aborted
    elif failed or k6_exit != 0:
        result = "failed"
        reason = "; ".join(problems[:5]) + (f" ほか {len(problems) - 5}" if len(problems) > 5 else "")
        if not problems:
            reason = f"k6 が {k6_exit} で終わった"
    else:
        result, reason = "ok", ""
    new_state = {"version": 1, "accounts": sorted(accounts.values(), key=lambda a: a["email"]),
                 "orders": sorted(orders.values(), key=lambda o: (o["created"], str(o["orderId"])))}
    summary = {"date": date, "result": result, "reason": reason, "seed": plan["seed"], "drawn": plan["drawn"],
               "counts": plan["counts"], "reduced": plan["reduced"], "steps": counts, "problems": problems,
               "accounts": len(active_accounts(new_state)), "open_orders": len(open_orders(new_state))}
    return new_state, summary


def results_from_log(text):
    """k6 のログから結果行(JOURNEY <パーセントエンコードした JSON>)を取り出す — ログ形式(raw · logfmt)に関係なく。読めない行は「知らない行」として残す。"""
    out = []
    for m in re.finditer(r"JOURNEY (%7B[0-9A-Za-z%._~!*'()-]*)", text):
        try:
            out.append(json.loads(urllib.parse.unquote(m.group(1))))
        except ValueError:
            out.append({"step": "?", "outcome": "?"})
    return out


PROM_NAME = "synthetic_journey.prom"


def record(directory, textfile, result, reason, summary, now, git="?", prod=False, keep=90):
    """その日のファイル · runs.jsonl · 指標。戻り値: 記録した行。"""
    stamp = datetime.datetime.fromtimestamp(now, datetime.timezone.utc)
    day = (summary or {}).get("date") or stamp.strftime("%Y-%m-%d")
    rec = {"date": day, "at": stamp.strftime("%Y-%m-%dT%H:%M:%SZ"), "result": result, "reason": reason, "git": git, "prod": prod}
    if summary:
        rec.update({k: summary[k] for k in ("seed", "drawn", "counts", "reduced", "steps", "problems", "accounts", "open_orders")
                    if k in summary})
        rec["result"], rec["reason"] = summary["result"], summary["reason"] or reason
        if result != "ok" and summary["result"] == "ok":   # ツールが回れなかった(k6 の終了コードなど) — 要約だけで成功とは言わない
            rec["result"], rec["reason"] = result, reason
    os.makedirs(directory, exist_ok=True)
    with open(os.path.join(directory, "runs.jsonl"), "a", encoding="utf-8") as f:
        f.write(json.dumps({k: rec[k] for k in ("date", "at", "result", "reason", "git", "prod")}, ensure_ascii=False) + "\n")
    path = os.path.join(directory, f"{day}.json")
    prev = None
    if os.path.isfile(path):
        try:
            with open(path, encoding="utf-8") as f:
                prev = json.load(f)
        except ValueError:
            prev = None
    if not (rec["result"] == "skipped" and prev and prev.get("result") != "skipped"):
        write_json(path, rec)
    cut = now - keep * 86400
    for name in os.listdir(directory):
        full = os.path.join(directory, name)
        if re.fullmatch(r"\d{4}-\d{2}-\d{2}\.json", name) and os.path.getmtime(full) < cut:
            os.remove(full)
    if textfile and textfile != "-":
        write_prom(os.path.join(textfile, PROM_NAME), rec, now)
    return rec


def write_prom(target, rec, now):
    """指標 — 前のファイルの値を引き継ぐ。段階カウンターは積み上がり(すべての段階 × 結果の行を常に 0 から置く)、スキップは「最後の結果」を変えない。"""
    totals = {(s, o): 0 for s in STEPS for o in OUTCOMES}
    stamps, last, failed_steps, success = {}, None, 0, None
    if os.path.isfile(target):
        with open(target, encoding="utf-8") as f:
            for line in f:
                g = re.fullmatch(r'synthetic_journey_step_total\{step="([a-z]+)",outcome="([a-z]+)"\} (\d+)\n?', line)
                if g and (g.group(1), g.group(2)) in totals:
                    totals[(g.group(1), g.group(2))] = int(g.group(3))
                g = re.fullmatch(r'synthetic_journey_last_run_timestamp_seconds\{result="([a-z]+)"\} (\d+)\n?', line)
                if g:
                    stamps[g.group(1)] = int(g.group(2))
                g = re.fullmatch(r'synthetic_journey_last_outcome\{result="([a-z]+)"\} 1\n?', line)
                if g:
                    last = g.group(1)
                g = re.fullmatch(r"synthetic_journey_last_run_failed_steps (\d+)\n?", line)
                if g:
                    failed_steps = int(g.group(1))
                g = re.fullmatch(r"synthetic_journey_last_success_timestamp (\d+)\n?", line)
                if g:
                    success = int(g.group(1))
    stamps[rec["result"]] = now
    if rec["result"] != "skipped":
        last = rec["result"]
        failed_steps = 0
        for step, by in (rec.get("steps") or {}).items():
            for outcome, n in by.items():
                if (step, outcome) in totals:
                    totals[(step, outcome)] += n
            failed_steps += by.get("failed", 0)
        if rec["result"] == "ok":
            success = now
    out = ["# HELP synthetic_journey_step_total 毎日の合成顧客ジャーニー(ops/80)の段階結果 — ok · failed · slow · short(累計)",
           "# TYPE synthetic_journey_step_total counter"]
    out += [f'synthetic_journey_step_total{{step="{s}",outcome="{o}"}} {totals[(s, o)]}' for s in STEPS for o in OUTCOMES]
    out += ["# HELP synthetic_journey_last_run_timestamp_seconds ジャーニーがその結果で終わった最後の時刻",
            "# TYPE synthetic_journey_last_run_timestamp_seconds gauge"]
    out += [f'synthetic_journey_last_run_timestamp_seconds{{result="{k}"}} {v}' for k, v in sorted(stamps.items())]
    out += ["# HELP synthetic_journey_last_outcome 最後に実際に回ったジャーニーの結果(その結果の行だけ 1 — スキップは変えない)",
            "# TYPE synthetic_journey_last_outcome gauge"]
    if last:
        out.append(f'synthetic_journey_last_outcome{{result="{last}"}} 1')
    out += ["# HELP synthetic_journey_last_run_failed_steps 最後に実際に回ったジャーニーで期待と違った段階の数",
            "# TYPE synthetic_journey_last_run_failed_steps gauge", f"synthetic_journey_last_run_failed_steps {failed_steps}",
            "# HELP synthetic_journey_last_success_timestamp すべての段階が期待どおりに終わった最後の時刻",
            "# TYPE synthetic_journey_last_success_timestamp gauge"]
    if success is not None:
        out.append(f"synthetic_journey_last_success_timestamp {success}")
    body = "\n".join(out) + "\n"
    directory = os.path.dirname(target)
    if os.access(directory, os.W_OK):
        fd, tmp = tempfile.mkstemp(dir=directory, prefix=".synthetic_journey.")
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(body)
        os.chmod(tmp, 0o644)
        os.replace(tmp, target)      # アトミックに — node-exporter が半分書いたファイルを読まないように
    elif os.access(target, os.W_OK):
        with open(target, "w", encoding="utf-8") as f:
            f.write(body)
    else:
        print(f"  ⚠️  {target} に書けない — sudo install -o $(id -un) -m 644 /dev/null {target}", file=sys.stderr)


def parse_only(text):
    out = {}
    for part in filter(None, (text or "").split(",")):
        name, _, value = part.partition("=")
        if not value.isdigit():
            raise SystemExit(f"ERROR: --only は 名前=数(カンマ区切り): {part}")
        out[name.strip()] = int(value)
    return out


def read_salt(path):
    with open(path, encoding="utf-8") as f:
        salt = f.read().strip()
    if len(salt) < 16:
        raise SystemExit(f"ERROR: ソルトが短すぎる(16 文字以上) — {path}")
    return salt


def write_json(path, value):
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(value, f, ensure_ascii=False, indent=1)
    os.replace(tmp, path)


def main(argv):
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("plan")
    p.add_argument("--date", required=True)
    p.add_argument("--salt-file", required=True)
    p.add_argument("--state", required=True)
    p.add_argument("--products", type=int, required=True)
    p.add_argument("--cap", type=int, default=300)
    p.add_argument("--withdraw-age", type=int, default=7)
    p.add_argument("--only", default="")
    a = sub.add_parser("apply")
    a.add_argument("--date", required=True)
    a.add_argument("--state", required=True)
    a.add_argument("--plan", required=True)
    a.add_argument("--log", required=True)
    a.add_argument("--k6-exit", type=int, default=0)
    r = sub.add_parser("record")
    r.add_argument("--dir", required=True)
    r.add_argument("--textfile", default="-")
    r.add_argument("--result", required=True, choices=("ok", "failed", "aborted", "skipped"))
    r.add_argument("--reason", default="")
    r.add_argument("--summary", default="")
    r.add_argument("--now", type=int, required=True)
    r.add_argument("--git", default="?")
    r.add_argument("--prod", default="0")
    r.add_argument("--keep", type=int, default=90)
    args = ap.parse_args(argv)
    if args.cmd == "record":
        summary = None
        if args.summary and os.path.isfile(args.summary):
            with open(args.summary, encoding="utf-8") as f:
                summary = json.load(f)
        rec = record(args.dir, args.textfile, args.result, args.reason, summary, args.now, git=args.git, prod=args.prod == "1", keep=args.keep)
        steps = rec.get("steps") or {}
        line = " · ".join(f"{s} {sum(by.values())}" + (f"(失敗 {by['failed']})" if by.get("failed") else "") for s, by in steps.items() if sum(by.values()))
        print(f"  · {rec['result']} — {rec.get('reason') or '-'}" + (f" · {line}" if line else ""))
        return 0 if rec["result"] in ("ok", "skipped") else 3
    datetime.date.fromisoformat(args.date)
    if args.cmd == "plan":
        plan = make_plan(args.date, read_salt(args.salt_file), load_state(args.state), args.products,
                         cap=args.cap, withdraw_age=args.withdraw_age, only=parse_only(args.only))
        json.dump(plan, sys.stdout, ensure_ascii=False)
        print()
        return 0
    with open(args.plan, encoding="utf-8") as f:
        plan = json.load(f)
    with open(args.log, encoding="utf-8", errors="replace") as f:
        results = results_from_log(f.read())
    new_state, summary = apply_results(args.date, load_state(args.state), plan, results, k6_exit=args.k6_exit)
    write_json(args.state, new_state)
    json.dump(summary, sys.stdout, ensure_ascii=False)
    print()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
