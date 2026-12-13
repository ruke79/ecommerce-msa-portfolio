#!/usr/bin/env bash
#
# 運用アクション ㊻ — キャッシュ層(docs/120)。今は C0 の棚卸しだけ: 共用 Redis でキャッシュが占める分を測る(読むだけ)。
#
# 使い方:
#   ./ops/76-cache-shards.sh inventory              # 名前(接頭辞)ごとのキー数 · メモリ推定 · 寿命なしキーの標本
#   SAMPLE=50 ./ops/76-cache-shards.sh inventory    # 接頭辞ごとに MEMORY USAGE · TTL を見るキー数(既定 30)
#
# 方法: ポッド内の redis-cli --scan(-i 0.01 — SCAN 一回ごとに休む、KEYS は使わない)でキー名だけを受けて接頭辞で数える。
#   接頭辞 = Spring キャッシュのキーなら '::' の前(キャッシュ名)、でなければ最初の ':' の前。接頭辞ごとに数キーだけ MEMORY USAGE · TTL を聞き
#   平均 × キー数で推定する。結果は docs/120 §8 に書く — キャッシュが共用メモリの半分を超えるかノードの上限に近づけば C1 を急ぐ。
# 🔒 キー名は出さない(ユーザー id を含むキーがある) — 接頭辞と数だけ。パスワードはポッド内の環境変数だけ(外に出ない)。
set -euo pipefail
REDIS_NS="${REDIS_NAMESPACE:-redis}"
REDIS_TARGET="${REDIS_TARGET:-deploy/redis}"
SAMPLE="${SAMPLE:-30}"

die()  { echo "ERROR: $*" >&2; exit 1; }
info() { echo ">>> $*"; }

# ポッド内の redis-cli — 引数はそのまま、コマンドは stdin でも受ける
rcli() { kubectl -n "$REDIS_NS" exec -i "$REDIS_TARGET" -- sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli "$@"' rcli "$@"; }

cmd_inventory() {
    command -v kubectl >/dev/null || die "kubectl がありません"
    command -v python3 >/dev/null || die "python3 がありません"
    [[ "$SAMPLE" =~ ^[0-9]+$ ]] && [ "$SAMPLE" -ge 1 ] || die "SAMPLE は 1 以上の整数"
    # グローバル — EXIT トラップは関数の終了後に走る(local だとその時変数がなく set -u で失敗する)
    tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
    info "メモリ"
    rcli INFO memory | tr -d '\r' | grep -E '^(used_memory|maxmemory|maxmemory_policy):' | sed 's/^/  /'
    rcli INFO memory | tr -d '\r' | sed -n 's/^used_memory:\([0-9]*\)$/\1/p' > "$tmp/used"
    info "キー名の走査(SCAN — キー名は出力しません)"
    rcli --scan --count 1000 -i 0.01 | tr -d '\r' > "$tmp/keys"
    echo "  キー $(grep -c . "$tmp/keys" || true) 個"
    # 接頭辞ごとに標本キーを選び MEMORY USAGE · TTL を一度に聞く(行ごとに二コマンド — 応答も二行)
    python3 - "$tmp" "$SAMPLE" <<'EOF'
import sys, json, collections, re
tmp, n = sys.argv[1], int(sys.argv[2])
# 🐛 2026-12-13 本番の初回実行: 接頭辞のないキー(リフレッシュセッション — キー = セッション id)が接頭辞として出力され、セッション id 1,000 個余りの先頭 28 文字が
#    出力された。接頭辞は名前の形(英字 · 数字 · _ . -、数字だけではない)のものだけそのまま — 残りは形でまとめる。
UUID = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
NAME = re.compile(r"^[A-Za-z_][A-Za-z0-9_.-]{0,39}$")
def shape(p):
    if UUID.match(p):
        return "<uuid>"
    if p.isdigit():
        return "<数字>"
    if NAME.match(p) and not re.search(r"[0-9a-fA-F]{16,}", p):
        return p
    return "<その他>"
groups = collections.OrderedDict()
for k in open(f"{tmp}/keys", encoding="utf-8", errors="replace").read().splitlines():
    if not k:
        continue
    p = shape(k.split("::", 1)[0] if "::" in k else k.split(":", 1)[0])
    groups.setdefault(p, []).append(k)
plan, cmds = [], []
for p, ks in groups.items():
    for k in ks[:n]:
        q = '"' + k.replace("\\", "\\\\").replace('"', '\\"') + '"'
        cmds.append(f"MEMORY USAGE {q} SAMPLES 0")
        cmds.append(f"TTL {q}")
        plan.append(p)
open(f"{tmp}/cmds", "w", encoding="utf-8").write("\n".join(cmds) + ("\n" if cmds else ""))
json.dump({"plan": plan, "count": {p: len(ks) for p, ks in groups.items()}}, open(f"{tmp}/plan.json", "w"))
EOF
    if [ -s "$tmp/cmds" ]; then rcli < "$tmp/cmds" | tr -d '\r' > "$tmp/answers"; else : > "$tmp/answers"; fi
    info "接頭辞ごと(メモリは標本平均 × キー数 — 推定)"
    python3 - "$tmp" <<'EOF'
import sys, json
tmp = sys.argv[1]
meta = json.load(open(f"{tmp}/plan.json"))
ans = open(f"{tmp}/answers").read().splitlines()
mem, ttl0, seen = {}, {}, {}
for i, p in enumerate(meta["plan"]):
    m, t = ans[2 * i] if 2 * i < len(ans) else "", ans[2 * i + 1] if 2 * i + 1 < len(ans) else ""
    seen[p] = seen.get(p, 0) + 1
    mem[p] = mem.get(p, 0) + (int(m) if m.strip().lstrip("-").isdigit() and int(m) > 0 else 0)
    if t.strip() == "-1":
        ttl0[p] = ttl0.get(p, 0) + 1
used = open(f"{tmp}/used").read().strip()
used = int(used) if used.isdigit() else 0
rows = []
for p, c in meta["count"].items():
    est = mem.get(p, 0) / seen[p] * c if seen.get(p) else 0
    rows.append((est, p, c, seen.get(p, 0), ttl0.get(p, 0)))
rows.sort(reverse=True)
total = sum(r[0] for r in rows)
print(f"  {'接頭辞':<28} {'キー':>8} {'推定 MB':>9} {'割合':>6}  寿命なし(標本)")
for est, p, c, s, z in rows:
    share = f"{est / used * 100:5.1f}%" if used else "    -"
    flag = f"{z}/{s}" + ("  ⚠️ 寿命なしキー" if z else "")
    print(f"  {p[:28]:<28} {c:>8} {est / 1048576:>9.2f} {share:>6}  {flag}")
print(f"  {'合計(キー値の推定)':<28} {sum(r[2] for r in rows):>8} {total / 1048576:>9.2f}"
      + (f" {total / used * 100:5.1f}%  (used_memory {used / 1048576:.1f} MB)" if used else ""))
EOF
    echo "  ※ キャッシュ層へ行くもの(docs/120 §1): Spring キャッシュ名(search_cache · products · *_cache …) · カートキャッシュ。残りは状態層。"
}

case "${1:-}" in
    inventory) shift; cmd_inventory "$@" ;;
    -h|--help|"") sed -n '2,16p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "不明なコマンド: $1 (inventory)" ;;
esac
