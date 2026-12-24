#!/usr/bin/env bash
#
# 履歴の JSON に残った password の値が**今も通用するか**を確認する。**値は決して出力しない。**
#
# なぜ必要か: ops/20 は「履歴に password がある」までしか言わない(値を出さないので)。その値がすでに死んだ値か、
# 今の本番に配線された値かは分からない — 2026-09-25 にコネクタ JSON 四つの値は死んだ値だと確認したが(docs/30 §6)、
# その後フルクローンの再検査で**別のパス**(kafka_2.12-3.7.2/*-outbox-connector.json)がさらに見つかった。
# 同じ値か、別の値なら生きているかを、人が値を見ずに見分ける。
#
# 何をするか(値ごとに — 画面には A·B·C のような名前だけが出る):
#   ① 履歴のすべての *.json blob から password キーの値を集める(ops/20 と同じ基準: 6 文字以上、${…}·**** を除く)
#   ② クラスタの**すべての Secret**(接続文字列の中を含む)とローカルの k8s/20-secret.yaml*·k8s-overlays/ に同じ値があるか
#   ③ 本番 PostgreSQL に product·postgres で、Redis にログインしてみる
#      — 値は kubectl exec の **stdin** でだけ渡す(引数·ファイル·ログに残らない)
#      — 対照群(ランダム値 → 拒否)と陽性対照(ポッドの現在のパスワード → 成功)で、検査自体が有効かを先に見る。
#        対照が食い違えば結論を出さない。
#
# 使い方(サーバーの**フルクローン**で — 浅いクローンは履歴がないので拒否する):
#   ops/34-verify-leaked-passwords.sh
#
# 終了コード: 0 = すべての値が死んでいる · 2 = 生きているか Secret にある値がある(ローテーションが必要) · 1 = 検査が有効でない
#
# SECRET-SCANNER-SELF-EXCLUDE — このファイルは password のパターンを含むので ops/20 に引っかかる。
set -euo pipefail

if [ "$(git rev-parse --is-shallow-repository)" = "true" ]; then
    echo "❌ 浅いクローンです — 履歴がないので結論を出せません。完全なクローンで実行してください。" >&2
    exit 1
fi
command -v kubectl >/dev/null || { echo "❌ kubectl がありません。" >&2; exit 1; }
command -v python3 >/dev/null || { echo "❌ python3 がありません。" >&2; exit 1; }

exec python3 - "$@" <<'PY'
import base64, glob, json, os, re, secrets, subprocess, sys
from collections import defaultdict

PG_NS, PG_DEPLOY = "postgres", "deploy/postgres"
REDIS_NS = "redis"

PAIR = re.compile(r'"([^"]*password[^"]*)"\s*:\s*"([^"]*)"', re.IGNORECASE)

def ignorable(v):
    return len(v) < 6 or "${" in v or set(v) <= {"*"} or "REPLACE_ME" in v

# ── ① 履歴の JSON から値を集める ───────────────────────────────────────────────
objects = subprocess.run(["git", "rev-list", "--all", "--objects"], capture_output=True, text=True, check=True).stdout
paths_by_blob = defaultdict(set)
for line in objects.splitlines():
    sha, _, path = line.partition(" ")
    if path.lower().endswith(".json"):
        paths_by_blob[sha].add(path)

where = defaultdict(set)          # 値 → パス群(値はこのプロセスのメモリにだけある)
for sha, paths in paths_by_blob.items():
    body = subprocess.run(["git", "cat-file", "-p", sha], capture_output=True).stdout.decode("utf-8", "replace")
    for _, value in PAIR.findall(body):
        if not ignorable(value):
            where[value].update(paths)

if not where:
    print("履歴の JSON に password の値がありません。")
    sys.exit(0)

values = sorted(where, key=lambda v: sorted(where[v]))
labels = {v: chr(ord("A") + i) if i < 26 else f"V{i}" for i, v in enumerate(values)}
print(f"履歴の JSON にある互いに異なる password の値 {len(values)} 個\n")
for v in values:
    print(f"  値 {labels[v]} — {len(where[v])} 個のパス")
    for p in sorted(where[v]):
        print(f"      {p}")
print()

# ── ② Secret·ローカルファイルに同じ値があるか ────────────────────────────────────────
def kubectl(args, stdin=None):
    return subprocess.run(["kubectl", *args], input=stdin, capture_output=True, text=True)

# 共用 Redis の今の主 — Sentinel 三つに順に聞く。誰も答えなければ(切り替え前 · 実習 fresh)旧 redis(docs/136 §3 ③ —
# 旧 redis は 2026-12-24 に 0 レプリカ)。認証の確認は複製でもできるが、パスワード交換(ops/36)が先に届く主を見る。
def redis_target():
    for s in ("redis-sentinel-a-0", "redis-sentinel-a-1", "redis-sentinel-s-0"):
        out = kubectl(["-n", REDIS_NS, "exec", s, "-c", "sentinel", "--", "sh", "-c",
                       'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli -p 26379 SENTINEL get-master-addr-by-name ecommerce'], stdin="")
        host = (out.stdout.splitlines() or [""])[0].strip() if out.returncode == 0 else ""
        if re.match(r"^redis-ha-[a-z]-0\.", host):
            return ["pod/" + host.split(".")[0], "-c", "redis"]
    return ["deploy/redis"]

REDIS_TARGET = None

res = kubectl(["get", "secrets", "-A", "-o", "json"])
if res.returncode != 0:
    print("❌ Secret の一覧を読めませんでした — 検査は有効ではありません。", file=sys.stderr)
    sys.exit(1)
decoded = []                       # (ns/name, key, 値) — 値は出力しない
for item in json.loads(res.stdout)["items"]:
    ref = f'{item["metadata"]["namespace"]}/{item["metadata"]["name"]}'
    for key, b64 in (item.get("data") or {}).items():
        try:
            decoded.append((ref, key, base64.b64decode(b64).decode("utf-8", "replace")))
        except Exception:
            pass
local_files = [f for pattern in ("k8s/20-secret.yaml*", "k8s-overlays/**/*") for f in glob.glob(pattern, recursive=True)
               if os.path.isfile(f)]
local = []
for f in local_files:
    try:
        local.append((f, open(f, encoding="utf-8", errors="replace").read()))
    except OSError:
        pass

# ── ③ ログイン — 値は stdin でだけ ────────────────────────────────────────────────
PG_TRY = ('PGPASSWORD="$(cat)" PGCONNECT_TIMEOUT=5 psql -h "$(hostname -i | cut -d" " -f1)" '
          '-U "$1" -d postgres -tAc "select 1" 2>&1')
PG_POSITIVE = {"postgres": 'PGPASSWORD="$POSTGRES_PASSWORD"', "product": 'PGPASSWORD="$PRODUCT_PASSWORD"'}

def pg_login(user, value=None):
    """True=成功 · False=パスワード拒否 · None=判断不可。ループバックは trust の可能性があるのでポッド IP で接続する。"""
    if value is None:   # 陽性対照 — ポッド内の現在のパスワード、値はポッドの外に出ない
        script = (f'{PG_POSITIVE[user]} PGCONNECT_TIMEOUT=5 psql -h "$(hostname -i | cut -d" " -f1)" '
                  f'-U "$1" -d postgres -tAc "select 1" 2>&1')
        out = kubectl(["-n", PG_NS, "exec", "-i", PG_DEPLOY, "--", "sh", "-c", script, "_", user], stdin="")
    else:
        out = kubectl(["-n", PG_NS, "exec", "-i", PG_DEPLOY, "--", "sh", "-c", PG_TRY, "_", user], stdin=value)
    text = out.stdout + out.stderr
    if out.returncode == 0 and text.strip().endswith("1"):
        return True
    if "password authentication failed" in text or "no password supplied" in text:
        return False
    return None

def redis_login(value=None):
    script = ('REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli ping 2>&1' if value is None
              else 'REDISCLI_AUTH="$(cat)" redis-cli ping 2>&1')
    global REDIS_TARGET
    if REDIS_TARGET is None:
        REDIS_TARGET = redis_target()
    out = kubectl(["-n", REDIS_NS, "exec", "-i", *REDIS_TARGET, "--", "sh", "-c", script], stdin="" if value is None else value)
    text = (out.stdout + out.stderr).upper()
    if "PONG" in text:
        return True
    if "WRONGPASS" in text or "NOAUTH" in text or "INVALID PASSWORD" in text or "AUTH FAILED" in text:
        return False
    return None

print("対照 — 検査そのものが有効か")
bogus = secrets.token_urlsafe(24)
controls = {
    "PostgreSQL postgres": (pg_login("postgres"), pg_login("postgres", bogus)),
    "PostgreSQL product":  (pg_login("product"),  pg_login("product", bogus)),
    "Redis":               (redis_login(),        redis_login(bogus)),
}
valid = {}
for name, (positive, negative) in controls.items():
    ok = positive is True and negative is False
    valid[name] = ok
    print(f"  {'✅' if ok else '⚠️ '} {name}: 現在のパスワード {'成功' if positive else '失敗/不明'} · ランダム値 {'拒否' if negative is False else '拒否されない/不明'}"
          + ("" if ok else "  → この対象の結果は結論に使わない"))
print()

alive = False
invalid = not any(valid.values())
for v in values:
    label = labels[v]
    hits = [f"Secret {ref} ({key})" for ref, key, s in decoded if v == s or v in s]
    hits += [f"ローカル {f}" for f, body in local if v in body]
    logins = []
    for name, fn in (("PostgreSQL postgres", lambda: pg_login("postgres", v)),
                     ("PostgreSQL product", lambda: pg_login("product", v)),
                     ("Redis", lambda: redis_login(v))):
        if not valid[name]:
            continue
        r = fn()
        logins.append((name, r))
    live = [n for n, r in logins if r is True]
    unknown = [n for n, r in logins if r is None]
    verdict = "🔴 生きている — ローテーション必要" if (live or hits) else ("⚠️  判断不可" if unknown else "✅ 死んだ値")
    alive |= bool(live or hits)
    print(f"  値 {label}: {verdict}")
    for n, r in logins:
        print(f"      {n}: {'成功' if r else '拒否' if r is False else '不明'}")
    for h in hits:
        print(f"      同じ値を発見: {h}")
    if not hits:
        print(f"      Secret {len(decoded)} 個のキー·ローカルファイル {len(local)} 個: 同じ値なし")

print()
if invalid:
    print("❌ 対照がすべて食い違いました — 結論を出しません。")
    sys.exit(1)
if alive:
    print("🔴 生きている値があります。docs/30 §3 の順に先にローテーションし、その後 ops/21 で履歴を整理してください。")
    sys.exit(2)
print("✅ 履歴の JSON の password の値はすべてどこにも通用しません。docs/30 §6 に結果を書いてください。")
PY
