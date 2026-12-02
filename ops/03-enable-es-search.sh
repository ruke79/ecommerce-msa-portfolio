#!/usr/bin/env bash
# 運用アクション ③ — 検索の ES 切り替え(docs/13 §3 手順の実行版)
#
# 手順: 再インデックスのトリガー → alias 確認 → 文書数確認 → アナライザー確認 → 切り替え案内
#
# ⚠️ 再インデックスは**ゲートウェイを経由して管理者トークンで**呼ぶ。
#
# 🐛 2026-11-20: このスクリプトは catalog に直接 `POST /api/products/sync` していた。その間に catalog に
#    `AdminWriteInterceptor` ができ、すべての書き込みは `User-Id` · `User-Role: ROLE_ADMIN` ヘッダーを要求し、
#    そのヘッダーは `internal-auth.identity-mode=enforce`(k8s/10 の既定値、2026-10-26 から)の下で
#    **ゲートウェイが mTLS で送ったものだけ**が信頼される — 手でヘッダーを付けても拒否される(それが enforce の目的である)。
#    そのため直接呼び出しは 401 で終わり、スクリプトはその後の段階(alias 待ち)で 5 分待ってから失敗していた。
#
# 使い方:
#   GATEWAY=https://shop.lab ADMIN_TOKEN=<管理者アクセストークン> ES_URL=http://localhost:9200 \
#   ./ops/03-enable-es-search.sh
#   INSECURE=1        # 自己署名 TLS 環境(-k)。本番では CA 信頼を推奨
#   SYNC_URL=...      # 再インデックスのアドレスを直接指定(既定 $GATEWAY/catalog-service/api/products/sync)
#   ES_USER · ES_PASSWORD  # ES に認証がかかった環境
#   DRY_RUN=1         # コマンドだけ出力
set -euo pipefail

GATEWAY="${GATEWAY:-}"
SYNC_URL="${SYNC_URL:-${GATEWAY:+$GATEWAY/catalog-service/api/products/sync}}"
ES_URL="${ES_URL:-https://localhost:9200}"
ALIAS="${ALIAS:-product-alias}"
TIMEOUT="${TIMEOUT:-7200}"   # 1,000 万商品 · バッチ全体 1 時間 51 分(2026-11-23 実習、docs/13) — エイリアスは最後に付く
DRY_RUN="${DRY_RUN:-0}"

die() { echo "🔴 $*" >&2; exit 2; }

[ -n "$SYNC_URL" ] || die "GATEWAY を指定する(例: GATEWAY=https://shop.lab) — または SYNC_URL で直接"
# トークンがなければどのみち 401 である。5 分待ってから失敗する代わりに今止める。
[ -n "${ADMIN_TOKEN:-}" ] || die "ADMIN_TOKEN が必要(管理者アカウントのアクセストークン) — 再インデックスは管理者の書き込みだ"

CURL=(curl -sS --fail-with-body)
[ "${INSECURE:-0}" = "1" ] && CURL+=(-k)
ES_AUTH=()
[ -n "${ES_USER:-}" ] && ES_AUTH=(-u "$ES_USER:${ES_PASSWORD:?ES_USER 指定時は ES_PASSWORD が必要}")

run() { if [ "$DRY_RUN" = "1" ]; then echo "[DRY_RUN] $*"; else "$@"; fi }

echo ">>> 1) 再インデックスのトリガー (ゲートウェイ経由 · 管理者トークン — 202 ですぐ戻り、インデックス作成は裏で回る)"
# トークンは Authorization ヘッダーでだけ — コマンドラインに出さない(シェル履歴 · ps)。
run "${CURL[@]}" -X POST -H "Authorization: Bearer $ADMIN_TOKEN" "$SYNC_URL"
echo

if [ "$DRY_RUN" != "1" ]; then
    echo ">>> 2) alias '$ALIAS' 待ち (最大 ${TIMEOUT}s) — 30秒ごとにインデックス中の文書数も書く"
    # 🐛 2026-11-20: 以前は点(.)だけを打っていた。実習の 1,000 万商品では既定の 300 秒では終わらず
    #    「alias 未作成 — バッチジョブのログを確認してください」で終わったが、そのメッセージでは**遅いのか死んでいるのかを
    #    区別できない**(そのときインデックスは毎秒 5.7 万件で問題なく回っていた)。今は進行中のインデックスの
    #    文書数を書き、時間切れでもその数が増えていれば「遅い」と言ってくれる。
    #    既定の待ちも 30 分に — 1,000 万件で約 3 分、余裕を持たせる。
    # 🐛 2026-11-25: 「約 3 分」は商品文書だけを測った値だった — バッチは SKU 1,700 万 · サイズ 2,951 万まで回り、1,000 万商品で 1 時間 51 分
    #    (2026-11-23 実習)。30 分の上限ではインデックスは問題なく回っているのにスクリプトが「タイムアウト」で終わった → 既定 2 時間(7200)。
    #    上限が長くても失うものはない — エイリアスができればすぐ終わり、待つ間は 30 秒ごとに文書数を書く。
    docs_now() {   # インデックス中の products-*-products の文書数(なければ空値)
        "${CURL[@]}" "${ES_AUTH[@]}" "$ES_URL/_cat/indices/products-*-products?h=docs.count" 2>/dev/null \
            | tr -d ' ' | tr '\n' '+' | sed 's/+$//'
    }
    deadline=$(( $(date +%s) + TIMEOUT ))
    first_docs="$(docs_now)"; last_docs="$first_docs"; ticks=0
    until "${CURL[@]}" "${ES_AUTH[@]}" "$ES_URL/_alias/$ALIAS" >/dev/null 2>&1; do
        if [ "$(date +%s)" -ge "$deadline" ]; then
            echo
            last_docs="$(docs_now)"
            if [ -n "$last_docs" ] && [ "$last_docs" != "$first_docs" ]; then
                echo "ERROR: alias はまだないが、インデックス作成は **回っている**(文書 ${first_docs} → ${last_docs})。"
                echo "       遅いだけだ — TIMEOUT を延ばして(例: TIMEOUT=10800) 再び待つか、"
                echo "       alias ができるまで様子を見てください。今 sync を再び呼ぶと 409(重複実行の防止)です。"
            else
                echo "ERROR: alias 未作成 · 文書数も増えていません(${last_docs:-なし}) — バッチジョブが死にました。"
                echo "       kubectl -n ecommerce logs deploy/catalog-service --tail=-1 | grep -v otel-collector | tail -40"
            fi
            exit 1
        fi
        ticks=$(( ticks + 1 ))
        if [ $(( ticks % 6 )) = 0 ]; then
            last_docs="$(docs_now)"
            printf ' [文書 %s] ' "${last_docs:-0}"
        else
            printf '.'
        fi
        sleep 5
    done
    echo " OK"
    echo ">>> alias が指すインデックス:"
    "${CURL[@]}" "${ES_AUTH[@]}" "$ES_URL/_alias/$ALIAS"

    echo ">>> 3) 文書数の確認:"
    "${CURL[@]}" "${ES_AUTH[@]}" "$ES_URL/$ALIAS/_count"
    echo
    echo ">>> 4) アナライザーのサンプル検証(nori):"
    "${CURL[@]}" "${ES_AUTH[@]}" -H 'Content-Type: application/json' \
        "$ES_URL/$ALIAS/_analyze" -d '{"analyzer":"korean_analyzer","text":"운동화"}' || \
        echo "WARN: korean_analyzer 失敗 — ES に nori プラグインがインストールされているか確認 — kubectl -n elasticsearch logs deploy/elasticsearch -c install-analysis-plugins (k8s/90, docs/19 §5.2)"
fi

echo
# 🐛 2026-11-20: 以前はここで `kubectl patch configmap` を回していた(RUN_K8S_PATCH=1)。それはこのリポジトリの規則が
#    禁じていることである — ConfigMap はリポジトリが原本で、`ops/28 --config-only` でだけ上げる。patch で直すと
#    次のデプロイがリポジトリの値に黙って戻し、その間に何が違ったのかがどこにも残らない(ops/27 が事後に探す)。
#    そのため自動パッチをなくし、リポジトリを直す二つの手順を案内するだけにした。
cat <<'GUIDE'
>>> 5) 切り替えは二段階だ(リポジトリを直して ops/28 で上げる — kubectl patch 禁止):

  ① ES を使うデプロイにする — SEARCH_ENGINE=es
     k8s/10-configmap.yaml(またはその環境のオーバーレイ patch-*-config.yaml)の SEARCH_ENGINE を "es" に
     ./ops/28-deploy.sh <環境> --config-only --restart catalog-service
     (この値は "ES Bean · インデックスがある" だけを決める — これだけでは検索は ES へ行かない)

  ② 検索を ES へ送る比率を上げる — 機能フラグ catalog.search-engine(docs/74)
     k8s/15-feature-flags.yaml の fractional を [["es", 10], ["postgres", 90]] のように
     ./ops/28-deploy.sh <環境> --config-only        # 再起動なしで 1 分前後で反映される

  戻し方: ② の比率を 0 に(いちばん速い · 再起動なし) → その次に ① を postgres に.
  ES が死んでも EsProductSearchService が警告を出して LIKE 経路にフォールバックする — 比率を 0 にしておけばより確実だ.
GUIDE
