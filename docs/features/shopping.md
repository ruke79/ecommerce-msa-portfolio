# 商品を探す

[← 機能のまとめ](README.md)

ログインしていない人も使える機能です。担当は catalog、レビューは user、自動補完は autocomplete です。

| 機能 | 内容 | 画面 | API | 状態 | 詳しくは |
|---|---|---|---|---|---|
| **ホーム** | バナー · 商品のまとまり · 企画展。まとまりの見出しと対象カテゴリーは管理者が決める | `/` | `GET /catalog-service/api/content/home` · `/content/banners` | ✅ | [商品登録の手順](../39-product-registration.md) |
| **カテゴリーを見て回る** | カテゴリー → サブカテゴリーの階層で一覧を開く。無限スクロール | `/browse` | `GET /catalog-service/api/category/categories` · `/category/product/subcategories` | ✅ | [一覧画面の精密分析](../50-browse-analysis.md) |
| **商品検索** | 商品名で探す。二つのエンジン(PostgreSQL · Elasticsearch)が分担し、ES が答えられなければ PostgreSQL が答える。本番の比率は ES 50% | `/browse` | `GET /catalog-service/api/search` | 🔀 | [ES 商品検索の設計](../112-es-product-search-design.md) · [機能フラグ](../74-feature-flags.md) · [一覧画面の精密分析](../50-browse-analysis.md) |
| **絞り込み · 並べ替え** | 価格帯 · 色 · サイズ · ブランド · スタイル · 素材 · 性別。並べ替えはおすすめ · 人気 · 新着 · 売上 · レビュー · 価格の昇順/降順 | `/browse` | `GET /catalog-service/api/search` | ✅ | [一覧画面の精密分析](../50-browse-analysis.md) · [ES 商品検索の設計](../112-es-product-search-design.md) |
| **検索語の自動補完** | 入力中に検索語を提案する。今は Trie エンジンが 100% 答える(ES エンジンは比較用) | 検索欄 | `GET /autocomplete-service/api/suggest` | ✅ | [検索語の自動補完](../105-autocomplete.md) |
| **商品詳細** | 色 · サイズごとの価格 · 在庫 · 写真。在庫はサイズ単位で数える | `/product/:slug` | `GET /catalog-service/api/product/{slug}` | ✅ | [サイズ単位の SKU](../65-size-level-sku.md) |
| **レビュー · 評価** | 商品を受け取った人だけが、商品ごとに一つ。写真 · 編集 · 削除 · いいね。一覧は 1 ページ最大 50 件 | `/product/:slug` | `POST /user-service/api/review/add/{productId}` · `GET /user-service/api/review/reviews/{productId}/page` | ✅ | — |
| **再入荷通知の申し込み** | 品切れのサイズを申し込むと、再入荷したときに知らせる | `/product/:slug` | `POST /notification-service/api/notifications/restock-subscriptions` | ✅ | [品切れと再入荷](../53-restock-and-sold-out.md) |
| **企画展** | 期間になると自動で始まり、終わる。対象商品と受け取れるクーポンを見せる | `/event` · `/event/:slug` | `GET /catalog-service/api/content/events` | ✅ | [お知らせ · 通知 · イベント](../44-notice-notification-event-gap.md) |
| **ほしい物リストに入れる** | 商品を入れる。**入れた一覧を見る · 外す画面と API はまだない** | `/product/:slug` | `PUT /user-service/api/user/wishlist` | 🔀 | — |

## 知っておくこと

- 商品詳細の「似た商品」の枠は空 — コードに書かれた空の一覧(`similarProducts.jsx`)。おすすめは行動ログの次の段階。 → [行動ログの設計](../138-behavior-log-plan.md)
- 意味検索(AI)は計画だけ。 → [AI 検索の導入計画](../103-ai-search-plan.md)
