#!/usr/bin/env bash
# 運用アクション ㊷ — 親なしで保存されたサイズ(管理者登録のバグ)の発見 · 対の推定 · 再接続
#
# ── どんなバグだったか (docs/65 §5) ──────────────────────────────────────────
#
# 管理画面で商品(または色)を登録するとサイズが親(スタイル = product_sku)なしで保存された —
# product_size.skuproduct_id = NULL。その商品はサイズが一つもない商品になり、詳細画面に価格がなく
# カートに入れられない。コードは直したが(ProductService.sizesOf)、すでに保存された行はひとりでには戻らない。
#
# ── どうやって対を見つけるか ────────────────────────────────────────────────────
#
# DB には「このサイズはどのスタイルのものか」という情報がない。代わりに **時刻** が残る。バグがあった登録フローは
#   スタイルエンティティ作成(createdAt) → 画像アップロード(数秒) → サイズエンティティ作成(createdAt)
# の順なので、サイズの createdAt は自分のスタイルの createdAt の **直後** だ。そしてそのスタイルにはサイズが一つもない
# (バグですべて外れたので)。だから候補は:
#
#   「サイズが一つもないスタイル」のうち、サイズより先に作られ、WINDOW(既定 10 分)内で最も近いもの
#
# これは **推定** だ。二人の管理者が数秒間隔で登録していたら間違いうる。だからこのスクリプトは既定では
# 何も直さない — プレビューで候補と確信度を見せ、人が確認した対だけを apply で反映する。
#
# ── 使い方 ────────────────────────────────────────────────────────────────
#
#   ./ops/42-repair-orphan-sizes.sh status                     # 孤児サイズ · 空のスタイルの数 (既定)
#   ./ops/42-repair-orphan-sizes.sh preview                    # 対の推定表 — 直さない
#   ./ops/42-repair-orphan-sizes.sh apply 901:77 902:77 903:78 # <size_id>:<skuproduct_id> — 確認した対だけ
#
#   PG_NS=postgres PG_DEPLOY=postgres PG_USER=product PG_DB=productdb WINDOW='10 minutes'   # 既定値
#   PSQL='docker exec -i pg psql -U product -d productdb'   # Pod の代わりに別の psql を使うとき(リハーサル · ローカル)
#
# ── apply の後にやること ────────────────────────────────────────────────────
#
#   1. 管理画面 › 商品 › その商品 › 「保存」を一度 — 商品キャッシュ(products · product · search_cache …)を空にし
#      検索インデックスを書き直す(ProductService.updateProduct の @CacheEvict + productIndexService.index)。
#      これをしないと詳細画面はキャッシュされた「サイズなし」を、検索は価格のない商品を見せ続ける。
#   2. 在庫数量は登録時に入れた値のままだ。管理 › 在庫で確認する。
#
# ⚠️ まずバックアップ — このスクリプトは product_size の二つの列(skuproduct_id · sku_code)だけを UPDATE する。そのテーブル一つで十分だ。
#    (ops/08 はクラスター全体の物理バックアップ · PITR 用なのでここには過剰だ。)
#
#      kubectl -n postgres exec deploy/postgres -- \
#          pg_dump -U product -d productdb -t product.product_size -Fc > product_size-$(date +%Y%m%d-%H%M).dump
#
#    元に戻すのはたいていダンプまで行く必要はない — apply した size_id を再び NULL に:
#      UPDATE product.product_size SET skuproduct_id = NULL, sku_code = NULL WHERE size_id IN (901, 902);
set -uo pipefail

ACTION="${1:-status}"
shift || true

PG_NS="${PG_NS:-postgres}"
PG_DEPLOY="${PG_DEPLOY:-postgres}"
PG_USER="${PG_USER:-product}"
PG_DB="${PG_DB:-productdb}"
WINDOW="${WINDOW:-10 minutes}"

die()  { echo "ERROR: $1" >&2; exit 1; }

# psql を Pod の中で動かす。SQL は stdin で、値は -v で — 文字列に連結しない(ops/30 と同じ理由)。
psql_in() {
    if [ -n "${PSQL:-}" ]; then
        # shellcheck disable=SC2086
        $PSQL -v ON_ERROR_STOP=1 -v "window=$WINDOW" "$@"
    else
        command -v kubectl >/dev/null || die "kubectl が必要です(または PSQL を指定)"
        kubectl -n "$PG_NS" exec -i "deploy/$PG_DEPLOY" -- \
            psql -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 -v "window=$WINDOW" "$@"
    fi
}

status() {
    echo "════ 親のないサイズ ($PG_DB) ════"
    psql_in <<'SQL'
SELECT (SELECT count(*) FROM product.product_size WHERE skuproduct_id IS NULL) AS "孤児サイズ",
       (SELECT count(*) FROM product.product_sku k
         WHERE NOT EXISTS (SELECT 1 FROM product.product_size s WHERE s.skuproduct_id = k.skuproduct_id))
                                                                             AS "サイズのないスタイル";
SQL
    echo "  孤児サイズが 0 ならやることはありません。そうでなければ:  $0 preview"
}

# 確信度
#   HIGH      — 窓内の候補が一つだけで、その候補スタイルでこのサイズが最初のサイズから 1 分以内
#   CHECK     — 窓内に候補が二つ以上(近い方を選んだ) — 管理画面の登録内容と照合すること
#   NONE      — 窓内に候補がない — 自動では対にできない(再登録を推奨)
preview() {
    echo "════ 組の推定 (窓: $WINDOW) — 何も直しません ════"
    psql_in <<'SQL'
WITH orphan AS (
    SELECT s.size_id, s.size, s.quantity, s.price, s.createdat
      FROM product.product_size s
     WHERE s.skuproduct_id IS NULL
), empty_style AS (
    SELECT k.skuproduct_id, k.sku, k.product_id, k.createdat
      FROM product.product_sku k
     WHERE NOT EXISTS (SELECT 1 FROM product.product_size s WHERE s.skuproduct_id = k.skuproduct_id)
), candidates AS (
    SELECT o.size_id, e.skuproduct_id, e.sku, e.product_id, o.createdat - e.createdat AS gap,
           row_number() OVER (PARTITION BY o.size_id ORDER BY o.createdat - e.createdat) AS rn,
           count(*)     OVER (PARTITION BY o.size_id) AS n
      FROM orphan o
      JOIN empty_style e
        ON e.createdat <= o.createdat
       AND o.createdat - e.createdat <= CAST(:'window' AS interval)
)
SELECT o.size_id,
       coalesce(nullif(o.size, ''), '(なし)')              AS size,
       o.quantity,
       o.price,
       c.skuproduct_id                                      AS "候補スタイル",
       c.sku                                                AS "スタイルコード",
       p.name                                               AS "商品",
       date_trunc('second', c.gap)                          AS "間隔",
       CASE WHEN c.skuproduct_id IS NULL THEN 'NONE'
            WHEN c.n = 1 AND c.gap <= interval '1 minute' THEN 'HIGH'
            ELSE 'CHECK' END                                AS "確信度",
       coalesce(c.size_id || ':' || c.skuproduct_id, '-')   AS "apply 引数"
  FROM orphan o
  LEFT JOIN candidates c ON c.size_id = o.size_id AND c.rn = 1
  LEFT JOIN product.product p ON p.product_id = c.product_id
 ORDER BY o.size_id;
SQL
    cat <<'EOF'
  · HIGH はたいてい正しいです。CHECK は管理者画面でその商品を開き、サイズ · 価格が登録時に入れたものと合っているか見て選んでください。
  · NONE は組にする根拠がありません — その商品を登録し直してください。残った孤児行はそのままにしても画面には出ません。
  · 確認した組だけ:  ./ops/42-repair-orphan-sizes.sh apply <size_id>:<skuproduct_id> ...
EOF
}

apply() {
    [ "$#" -gt 0 ] || die "組を指定してください:  $0 apply <size_id>:<skuproduct_id> ..."
    local values=""
    for pair in "$@"; do
        [[ "$pair" =~ ^([0-9]+):([0-9]+)$ ]] || die "形式が違います: '$pair' (例: 901:77)"
        values+="${values:+,}(${BASH_REMATCH[1]},${BASH_REMATCH[2]})"
    done
    echo "════ 再接続 — $# 行 (一つのトランザクション) ════"
    # 数字だけが通った値なので VALUES にそのまま入れる(正規表現がインジェクションを防ぐ)。
    # 1 行でも条件に合わなければ全部戻す — 半分直した状態を残さない。
    psql_in <<SQL
BEGIN;
CREATE TEMP TABLE repair_pairs(size_id bigint PRIMARY KEY, skuproduct_id bigint NOT NULL) ON COMMIT DROP;
INSERT INTO repair_pairs VALUES ${values};

DO \$\$
DECLARE bad text;
BEGIN
    SELECT string_agg(r.size_id::text, ', ') INTO bad
      FROM repair_pairs r
      LEFT JOIN product.product_size s ON s.size_id = r.size_id
     WHERE s.size_id IS NULL OR s.skuproduct_id IS NOT NULL;
    IF bad IS NOT NULL THEN
        RAISE EXCEPTION '孤児でないか存在しないサイズ: % — 何も変えていません', bad;
    END IF;
    SELECT string_agg(r.skuproduct_id::text, ', ') INTO bad
      FROM repair_pairs r
      LEFT JOIN product.product_sku k ON k.skuproduct_id = r.skuproduct_id
     WHERE k.skuproduct_id IS NULL;
    IF bad IS NOT NULL THEN
        RAISE EXCEPTION '存在しないスタイル: % — 何も変えていません', bad;
    END IF;
END \$\$;

UPDATE product.product_size s
   SET skuproduct_id = r.skuproduct_id
  FROM repair_pairs r
 WHERE s.size_id = r.size_id AND s.skuproduct_id IS NULL;

-- サイズの SKU コード(V17)。関数がなければ(V17 以前)飛ばす — デプロイ後のマイグレーションが埋める。
DO \$\$
BEGIN
    IF to_regprocedure('product.assign_size_sku_codes()') IS NOT NULL THEN
        PERFORM product.assign_size_sku_codes();
    END IF;
END \$\$;

SELECT s.size_id, s.size, s.skuproduct_id, k.sku AS "スタイルコード", s.sku_code AS "SKU"
  FROM product.product_size s
  JOIN repair_pairs r ON r.size_id = s.size_id
  JOIN product.product_sku k ON k.skuproduct_id = s.skuproduct_id
 ORDER BY s.size_id;
COMMIT;
SQL
    local rc=$?
    [ "$rc" -eq 0 ] || die "ロールバックしました(上のエラーを参照)"
    cat <<'EOF'
  ✅ 接続しました。管理者画面 › 商品 › その商品 › 「保存」を一度押して、商品キャッシュ · 検索インデックスを更新してください。
     (しないと詳細画面がキャッシュされた「サイズなし」を表示し続けます。)
EOF
}

case "$ACTION" in
    status)  status ;;
    preview) preview ;;
    apply)   apply "$@" ;;
    *) die "不明な動作: $ACTION (status | preview | apply)" ;;
esac
