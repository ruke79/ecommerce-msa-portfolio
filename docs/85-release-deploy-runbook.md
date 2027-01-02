# 85. まとめリリースのデプロイ・ランブック — 10-10 以降に溜まった修正を本番へ一度に

> **状態(2026-10-24)** — **デプロイ完了: 本番は `4415e498565c`** です(1 回目は §7-1)。同じ日の続くデプロイ(`6501d3fd8e60`)と 2026-10-25 · 26 の続くデプロイ四つ(`dc25b0f8a920` · `61f546a8b125` · `d837605d7902` · `d68f0307e979`)に続き、2026-11-03 の contract リリース(`7ef62043a98f` — §8-2)で、今の本番は **`7ef62043a98f`** です(§0「続くデプロイ」·「contract リリース」)。残りは §8。以前の本番は `b7c5053a45e8`(2026-10-10、[docs/72](72-model-refactor-deploy-runbook.md))でした。その後 improve にコミットが 260 件ほど溜まりました。決済 · クーポン · アウトボックスの欠陥修正、セキュリティ(身元ヘッダー · Eureka 書き込み · セキュリティヘッダー)、注文の進行タイムライン(docs/76)、機能フラグ(docs/74)、負荷測定の CPU 修正(docs/83)、カート画面のエラー修正が入っています。
> 📝 §9 は**適用済み**(2026-11-19 `64b7c7a38cb2`)· その後の待ち分も 2026-11-20 `d8922fc53e0c` で入りました(§0)。**次のリリースの点検表は §10** です — ⚠️ 本番バージョンの記録が食い違っているので §10-0 から始めます。
>
> **対象バージョン**はこの文書が入ったコミット以降の improve 最新コミットです(パイプライン緑、12 桁 SHA)。デプロイ前に §0 の表に書きます。
> 戻せないマイグレーション(ROLLBACK-UNSAFE)はありません。そのため **自動復帰が有効なデプロイ**です。ただし user V18 は重複行を消すので、バックアップは必須です(§3)。

## 0. 記録

| 項目 | 値 |
|---|---|
| 対象バージョン(12 桁) | `4415e498565c`(1 回目 `eeecf0344023` は復帰 — §7-1) |
| リハーサルの日付 · 結果 | 2026-10-24 06:42 UTC · 本番バックアップのコピー 03:00 UTC(783MB) · マイグレーション `c22cd7bb5990` — **九つのサービスが通過**(下記) |
| 事前点検(§2)の日付 | 2026-10-24 本番 — 出発バージョンのまま、カート · バナー · 企画展 0、`pg_trgm` なし(V21 が作る) |
| バックアップのフォルダー(§3) | `~/backups/pre-eeecf0344023-20261024T070609Z` — 5.0G(物理 · 論理 · Mongo `chat` 7 · `migration_marker` 1 · `auto_sequence` 1) |
| デプロイ開始 · 終了 · 所要時間 | 1 回目 2026-10-24 `eeecf0344023` — スモーク 3 番(429 が出ない)で自動復帰(§7-1) · 2 回目 ~08:25 UTC `4415e498565c` — 完了(自動復帰なし) |
| スモーク | 2 回目通過 — ゲートウェイの流入制限の温め 941ms |
| デプロイ直後 · 確認(§5 · §6) | アウトボックス FAILED 0 · coupon-rollback · cart-empty DLT 0 · Redis 整理。スキーマ cart 7 · coupon 9 · order 28 · user 18 · catalog 22、Pod 再起動 0 · メモリ 4 〜 501Mi、ゲートウェイ ClusterIP 8000、セキュリティヘッダー · font-awesome 0 · 一覧応答に description 0 · LazyInitializationException 0、ops/05 すべて通過。payment.DLT · order.DLT の notification グループ 6 組はデプロイ前(10-16 〜 10-22)— 再送しない |
| 続くデプロイ(2026-10-24 UTC 夕方) | `6501d3fd8e60` — 通知 NPE(§7-2) · NFKC(catalog V23、[docs/60 §14](60-i18n-audit.md)) · PortOne 日本決済(リダイレクトの戻り · 購入者名 · 店舗情報 · 文言、[docs/49 §6](49-payment-providers.md)) · 商品一覧フィルター。frontend イメージ · バンドルのチャネルキー · 店舗情報を確認、`/browse` 正常、payment.DLT · order.DLT は 8 件のまま(最新 10:32 UTC — デプロイ前) · coupon-rollback · cart-empty 0。デプロイ後の Stripe の新しい注文 → 「注文受付」メールが届き、payment.DLT は 8 件のまま(通知 NPE の修正を確認)。PortOne カード決済は決済画面がイニシスのテストサーバー(`devcbt.inicis.com/cbtauth`)へ移った後に接続タイムアウト — PC · 本番インスタンスとも `curl` 15 秒超過なのでイニシス側(PortOne に問い合わせ) |
| 続くデプロイ 2(2026-10-25 UTC 朝) | `dc25b0f8a920` — PortOne `customData` の二重包み(order · frontend) · チェックアウトで PortOne を隠す(`HIDDEN_METHODS`、イニシスの回答まで) · 色を変えてもサイズを保つ · PortOne の電話番号は数字のみ([docs/49 §6](49-payment-providers.md))。マイグレーションなし、253 秒。スモーク通過(429 11 回)、order-service · frontend イメージ `dc25b0f8a920`、チェックアウトに PortOne なし · 色を変えてもサイズそのまま、payment.DLT · order.DLT は 8 件のまま(最新 2026-10-24 10:32 UTC — デプロイ前)。戻し先 `6501d3fd8e60` |
| 続くデプロイ 3(2026-10-25 UTC 昼) | `61f546a8b125` — フィルター検索は件数を最後まで数えない(catalog、[docs/83 §2.8](83-load-test.md)) · chat の続き(プロデューサーのブロック上限 5 秒 · 相談通知の非同期失敗 · `user-created` earliest) · CSP の強制(frontend、[docs/57 §19](57-remaining-priorities.md))。マイグレーションなし、252 秒。スモーク通過(429 15 回)。`/browse?category=16&price=4_` も価格の下限を 1 ずつ変えても遅れなく一覧(デプロイ前はすべて 503 — 件数で 42 秒)、応答ヘッダー `content-security-policy` が強制(Report-Only なし)。戻し先 `dc25b0f8a920` |
| 続くデプロイ 4(2026-10-26) | `d837605d7902` — 価格の下限 > 上限(「4 ~ 0」)は DB に聞かず 0 件 · どの検索も件数を数えない(サブカテゴリ lab equipment が常に 503 — 一覧 16ms · 件数が 5 秒超、[docs/83 §2.8](83-load-test.md))。マイグレーションなし、252 秒。スモーク通過(429 19 回)。`subCategory=102` 200 · 0.35 秒(デプロイ前 503 · 5.7 秒)、`category=16&lowPrice=4&highPrice=0` 200 · 0.99 秒。デプロイ前に `VACUUM (PARALLEL 0, ANALYZE) product.product` · `product_subcategory`(並列 VACUUM は `/dev/shm` 64MB で失敗 — Pod に shm のマウントなし)、可視ページ 97,679 / 97,715。戻し先 `61f546a8b125` |
| 続くデプロイ 5(2026-10-26) | `d68f0307e979` — 別カテゴリのサブカテゴリを選んだ組み合わせは 0 件確定(画面は親も変え、サーバーは DB に聞かない — [docs/83 §2.8](83-load-test.md)) · 身元ヘッダー enforce(ConfigMap) · Eureka `eureka.server.my-url`(自己複製をなくす)。マイグレーションなし。スモーク通過。`ops/37`: モード · ルール · 身元ヘッダーすべて enforce、① · ①-2 · ①-3 0、② 403/200、証明書なしの `User-Role: ROLE_ADMIN` は 403(②-2)。戻し先 `d837605d7902` |
| contract リリース(2026-11-03) | `7ef62043a98f` — order V29 · user V19 の列削除(ROLLBACK-UNSAFE — `ops/28` の自動復帰はオフ)· catalog V24 `DROP INDEX CONCURRENTLY` + chat の Redis ファンアウト([docs/21 §2-1](21-horizontal-scaling.md) — 本番は `local` なので `k8s/70` は適用されず · chat は 1 のまま)。最初の対象 `50ef7995e94d` は CI ランナーが止まっていた間にイメージが作られなかった — ランナーを立て直した後にビルドされた `7ef62043a98f`(リリース候補まで緑 · その間のコード変更は chat だけ)。事前点検: orderdb の 30 秒を超えるトランザクション 1 = 10-24 に接続の切れた手動 `pg_dumpall`(9 日 `idle in transaction` — 切った、[docs/72 §3](72-model-refactor-deploy-runbook.md))、その後三つの DB とも 0 · 出発 order 28 · user 18 · catalog 23。デプロイ後: order 29 · user 19 · catalog 24 · 消した列 0 · `idx_product_name_trgm` 0 · 無効インデックス 0 · 再起動 0、`PUBSUB NUMSUB chat:stomp-fanout` 1 · ファンアウト警告 0。戻し先 `d68f0307e979`(消した列を使わない — `FORCE_UNSAFE_ROLLBACK=1`) |
| 記録のなかったデプロイ(2026-11-12) | `4393c3ddfee1` — cart 再レビュー(V8)· Kafka オフセット earliest · order V30 の処理台帳がこのとき本番に入った。**デプロイ記録の「本番バージョン」が `7ef62043a98f` のまま残っていた** — 2026-11-19 に `ops/32 drift` が「cart V8 · order V30 は適用済みなのにリポジトリにファイルがない」と検出した(チェックアウトが本番より古かった)。デプロイの記録は必ずこの表に残す |
| JRE セキュリティ修正(2026-11-19 06:53 UTC) | **`64b7c7a38cb2`** — JRE `17.0.21_9` + `-XX:-UseBASE64Intrinsics`(CVE-2026-114938、B-113)· SLO 指標 5 つ · 前段キャッシュ表示 · アウトボックスのパーティション保持 · 管理者フォーム。**マイグレーションなし**(リポジトリの最大 = 適用済みの値: cart 8 · order 30 · user 19 · coupon 9 · pay 7 · catalog 24)→ マイグレーションのリハーサルは省略、自動復帰は有効。301 秒 · スモーク 4/0 通過(ゲートウェイ health · フォールバック 503 · 流入制限 429 が 21 回 · カタログ 200)· Pod の再起動 0。確認: `java -version` **Temurin-17.0.21+9** · 3 サービスのコマンドラインにそのオプション · サイト 200 · アウトボックス保持ログ 1 回。戻す対象は `4393c3ddfee1`。デプロイ前バックアップ `~/backups/pre-64b7c7a38cb2-20261119T062005Z`(物理 5.4G · 論理 318M · Mongo chat 7) |
| 待ち分の一括リリース(2026-11-20 16:06 UTC) | **`d8922fc53e0c`** — フロント nginx `1.30.7`(B-114)· SMS 二要素認証(user V20 · notification V12)· セキュリティの残り ①〜⑦(user V21)· user のアウトボックス一括発行 · **管理ポート 9180**(B-119)· **サーバー証明書をサービスごとに**(B-121)· 演習 ES のドキュメント。デプロイ**前**: `ops/38`(eureka-server の身元を新規 · gateway · config-server を新しい SAN で)→ それでも `ops/28` は止まった(cert-manager が持つ 10 個に `metrics.ecommerce.svc.cluster.local` がなかった)→ `ops/39 apply`(k8s/96 の dnsNames が変わり Certificate 13 個を再発行 · Reloader が順に再起動)。17 秒 · スモーク 4/0 通過(health は**管理ポート 19180** で見る · 429 が 10 回)· Pod 16 個の再起動 0。確認: user **21** · notification **12** · cart 8 · coupon 9 · order 30 · catalog 24(今回のリリースに catalog のマイグレーションはない — ⚠️ `product.flyway_schema_history` を見る、`public` の 5 は古い記録)、nginx **1.30.7**、Pod 内の `https://localhost:9180/actuator/health` UP、`CN=order-service` + SAN 3 つ(metrics の名前を含む)、`ops/37-check-mtls.sh` は enforce · ① · ①-2 · ①-3 が 0 · 403/200/403、サイト 200、DLT は増えていない。⚠️ **デプロイ後 21 分間サービス指標が切れていた** — 古い指標エージェントがアプリのポートを収集して 404(`up=0` が 11 個)で、`metrics-agent` の再適用 · 再起動で直した(その後 `count(up{job="spring-actuator"})` は **11** · `up == 0` は 0 · `ServiceDown` なし — ⚠️ 再起動の直後に数えると古いターゲットの `up=0` が 5 分の staleness 窓に残り 22 · DOWN 11 に見える)(B-119 の「デプロイ**直後**に」がこれだ — `ops/28` は ConfigMap が既に新しい規則だったので警告しなかった: **Pod が古い設定を握っている場合を見ていない**)。ジャーナルに `ok` が 2 行(15:54 · 16:06 — 2 回回した。`--rollback` は 253 行目が同じバージョンを飛ばして `64b7c7a38cb2` を選ぶ)。`ops/62 drift`: クラスタだけにある `REACT_APP_PAYPAL_CLIENT_ID`(読む場所がなく B-51 違反なのでクラスタから削除)· `SPRING_DATA_REDIS_PASSWORD`(暗号文にはコメントとしてしかなかった — 最初の `encrypt` で漏れた。入れる作業は docs/57 §24-1)。戻す対象は `64b7c7a38cb2` |
| catalog · cart のデプロイ(2026-11-25 01:59 UTC) | **`60062dd5c688`**(タグ `prod/20261125-0159-60062dd5c688`) — catalog: 前段キャッシュの印は JSON の応答だけ(`*/*` で選ばれた CBOR は no-store — `b07e60e79`) · ES 名前検索を関連度順に · 使わない ES 照会の削除、cart: 一回の購入での catalog 呼び出し 7 → 5(`90e4d6d5e`) · カートが catalog を呼ぶ間 DB 接続を持たない(`a50b0ee2d`)。**マイグレーションなし。** ⚠️ デプロイ前のバックアップを忘れ、デプロイの後に取った(マイグレーションがないので戻しはイメージだけ — 前日 03:00 UTC の自動バックアップもあった)。確認: 外から `Accept: */*` → `application/cbor` · `no-store`、ブラウザの Accept → JSON · `public, s-maxage=30`。続けて Cloudflare のキャッシュ規則を有効化(§9-4 — 式のパスの前の空白の事故、docs/91 §2-9)→ MISS → HIT · `*/*` もキャッシュから JSON · 探針 · 在庫 BYPASS。(この日本語版の §0 には 2026-11-21 〜 23 の行 — `e6fc32f07520` · `df51456d317e` · `f5c04e958cb7` — がない。韓国語版を参照) |
| catalog のデプロイ(2026-11-26 11:04 UTC) | **`24d3bd9c8167`**(タグ `prod/20261126-1104-24d3bd9c8167`) — catalog: SKU → 色の関連をバッチに(`@BatchSize(100)`、`24d3bd9c8`)— `/api/products/info` · `/api/cart/info` が SKU ごとに色の SELECT を出していた(商品 20 個: SQL 48 → 9 · 26 → 7。実習 order で catalog のリクエストあたり CPU 6 〜 15% 減 — docs/91 §4-1-1)· ES 名前検索 `cross_fields` + `AND`(本番は ES がないので影響なし)。**マイグレーションなし。** デプロイ前のバックアップ(docs/72 §3、tmux)の後 `ops/28 local 24d3bd9c8167` — `latest` はチェックアウト(`bd36c802`、文書 · 実習スクリプトだけ多い)が違って止まった |
| 検索画面のデプロイ(2026-11-26 17:03 UTC) | **`ff79a3e91dc4`**(タグ `prod/20261126-1703-ff79a3e91dc4`)— 商品一覧 `/browse` の本番録画の三つ(`a0e2015fb`): サイズ · 色メニューの空の値(NULL · '')を catalog のメニュー問い合わせ · 画面の両方で除く(以前は名前のないチェックボックス → `?size=null` で 0 件 · メニューが空に)· 切ったリクエスト(axios `Request aborted`)はエラー通知を出さない · サイドメニューの固定はカテゴリーボタン列の今の位置で(ボタンの上に重なっていたもの)。catalog · frontend イメージ(ほかはコード同じ — ops/53 の判定 · docs/91 はイメージ外)、マイグレーションなし。デプロイ後、利用者が本番画面で検索の修正を確認 |
| JDK 21 · 検索 · 初期ヒープのデプロイ(2026-11-28 12:21 UTC) | **`82c1c75e228b`**(タグ `prod/20261128-1221-82c1c75e228b`、296 秒、直前 `ff79a3e91dc4`)— 全 Java サービスの JRE **17.0.21 → 21.0.13**(docs/75 — 実習の退行点検 §6 の後)· 初期ヒープ = 最大ヒープ(`-XX:InitialRAMPercentage`、docs/92 §5-3-2)· catalog のホーム COUNT 除去 · フィルターメニューの Pod メモリキャッシュ · 短い名前検索語 1 秒上限 → 200 `searchTimedOut`(docs/91 §2-9-2)· frontend 検索欄の修正(別セッション `b354cce43`)· 案内文言。マイグレーションなし。デプロイ前バックアップ `pre-c0fdfb200737-20261128T084953Z`(同じ日 — コミット名は違うがイメージのコードは同じ)。スモーク 4 通過 · 0 失敗(429 19/70)、デプロイ前バックアップ整理 削除 2 · 保持 6 · ディスク 77%。デプロイ後: 再起動 0 · Pod メモリ 454 〜 616Mi(初期ヒープ = 最大なので以前より大きい — 768Mi のサービスは一日後に `OOMKilled` を確認)· gateway の GC 停止 0(負荷なし)。✅ Pod 内の `java -version` **Temurin-21.0.13+9** · エントリポイントに `-XX:InitialRAMPercentage`(デプロイ 61 分後の user-service Pod)。残りの確認: 一日後の再起動 · gateway の Full GC · 一週間後に `ops/61` の平時 GC 基準値 |
| 検索ログ · ヘッダーカテゴリのデプロイ(2026-11-29 01:14 UTC) | **`2107e61454c5`**(タグ `prod/20261129-0114-2107e61454c5`、266 秒、直前 `82c1c75e228b`)— catalog V25 · gateway · frontend: 検索ログ収集(docs/103 段階 0 — `search-performed` トピック)· ヘッダー検索欄のカテゴリ(`d126720e9`)· スマホ検索欄 · JDK 21 8 時間の結果文書。`ops/29` PITR の修正はコミットに入っているが **運用には適用していない**(スクリプトのみ — 実習の訓練の後)。スモーク 4 通過 · デプロイ前バックアップ整理 削除 1 · 保持 6 · ディスク 75%。デプロイ後、ユーザーがスマホでカテゴリ下の選択が 1 秒以内に表示されることを確認。残りの確認: デプロイ前に `ops/02` を実行したか · `catalog_search_log_events_total{result="accepted"}` の増加 · `product.search_term_daily` が 0 でない · JDK 21 の一日後(再起動 · `OOMKilled` · gateway Full GC) |
| Boot 4 のデプロイ(2026-12-27) | **`74e7e20fd875`**(タグ `prod/20261227-1450-74e7e20fd875` · `prod/20261227-1618-74e7e20fd875`、直前 `256015e98f3d`)— Spring Boot 4.2.1 · マイグレーション 10 件(リハーサル通過)。⚠️ **チェックアウトが古い版(`256015e98`)のままデプロイされ、新しいイメージに古い設定が付いた** — 新しい設定はコードの既定値と同じなので障害はなく、翌日チェックアウトを切り替えて `--config-only` で揃えた。以後 `ops/28` は本番でマニフェストがバージョンと違えば止まる。デプロイは `~/ecommerce-msa` からだけ(gitignore の `local` パッチ二つがそこにしかない)。外部アドレスで回した `ops/06` の「429 なし」はエッジキャッシュのため — 今は `probe` クエリで通り抜ける |
| セキュリティ監査 · Jackson 3 のデプロイ(2026-12-28) | **`9bac075a1f10`**(タグ `prod/20261228-1447-9bac075a1f10`、直前 `74e7e20fd875`)— マイグレーション 8 件(リハーサル通過)· 323 秒 · スモーク成功 4 · 失敗 0 · 省略 5。12-29 ブラウザ確認: google · github ログイン、パスキーログイン、カート → 発送。管理者の全商品画面だけ 504(docs/133 §7-3 — 原因は 12-27 のデプロイに入った合成商品フィルター) |
| 管理者商品一覧の修正 · ES 準備のデプロイ(2026-12-29) | **`ce175fb6d5ff`**(タグ `prod/20261229-0533-ce175fb6d5ff`、直前 `9bac075a1f10`)— マイグレーションなし · `SEARCH_ENGINE=es`(検索フラグ 0% — お客様の検索はまだ PostgreSQL)。ブラウザ確認: 管理者の全商品 200 · 無限スクロール(504 解消)。次: `ops/03` 再索引 → フラグ 10 → 50 → 100 |
| ES 再索引 · 検索 10%(2026-12-29) | 再索引 06:14 UTC 開始 · 世代 `products-g20261229061441` · 文書 2,000,250 = 元データ全件 · 毎秒約 1,470 件 · スタンバイは streaming のまま。フラグ `catalog.search-engine` 0 → 10%(`--config-only`、イメージはそのまま)。戻すときは比率 0 |
| ログイントークンの印 · V38 のデプロイ(2026-12-29 16:49 UTC) | **`96f1b0f4691c`**(タグ `prod/20261229-1649-96f1b0f4691c`、直前 `ce175fb6d5ff`)— パスワードログインのトークンに合成 · デモの印 · catalog V38(合成商品の部分インデックス · 統計)· 直した `ops/36` · `ops/75` · 依存関係アラート 31 件(docs/137 P1)。322 秒 · スモーク成功 4 · 失敗 0 · 省略 5 · `ops/27` 成功 3 · ディスク 63%。スモークの 503 34 回はゲートウェイの隔壁(同時 25)— 70 発を一度に撃ち、200 がちょうど 25 回だった。検索フラグは 10% のまま |
| 検索 50% · 合成の旅のスイッチ(2026-12-30) | 10% の一日の指標: ES フォールバック 0 · 索引失敗 0 · アラートなし(お客様の検索は 4 件だけ)。そこで検索語 600 個を別に送った: ES 59 件(9.8%)すべて 200 · フォールバック 0 · 中央値 0.064 秒 · p95 0.146 秒 · 最大 0.62 秒、PostgreSQL 541 件すべて 200 · 0.091 · 0.313 · 1.16 秒(一件ずつ順番に — 負荷試験ではない)。→ フラグ 50%(`--config-only`)。同じ日に `SYNTHETIC_JOURNEY_ENABLED=true` を適用(イメージは `96f1b0f4691c` のまま、五つのサービスを再起動 — docs/133 §7-6)。戻すときは比率 0 |
| react-router 7 のデプロイ(2026-12-30 22:19 UTC) | **`8c207be169b2`**(タグ `prod/20261230-2219-8c207be169b2`、直前 `96f1b0f4691c`)— フロントの react-router 7.18.8 · 決済からの戻り画面はアドレスから決済 id が消えた後に知らせる · 海外(+81)への SMS は認証番号だけ。マイグレーションなし · 299 秒 · スモーク 成功 4 · 失敗 0 · 省略 5 · 資格情報の点検(`ops/27`)成功 3 · 失敗 0。Stripe のテスト決済 · 全額返金に成功(12-31 — 元帳まで一致)、PortOne は保留 |
| 元帳の埋め戻し(2026-12-31) | イメージはそのまま `8c207be169b2` — `LedgerEntriesMissing`(12-30 22:22 UTC から)が三回目の合成の旅を止めた。元帳以前の注文 51 件を `LEDGER_BACKFILL_ENABLED`(`--config-only --restart order-service`)で埋めた → `ops/sql/ledger/check.sql` の三つが 0 · アラート解消 · 13:54 UTC の旅は成功(登録 1 · 検索 3 · 購入 1、失敗 0)。ConfigMap は戻した([docs/129 §5](129-ledger-runbook.md)) |
| 検索 100%(2026-12-31) | イメージはそのまま `8c207be169b2` · チェックアウト `e24f3114ea79` — 直前 48 時間(10% · 50%)に ES が答えた検索 約 5,396 件 · フォールバック 0 · 索引失敗 0 → フラグ 100%(`--config-only`、再起動なし)。適用後、検索語 10 個はすべて 200 · `X-Search-Engine: es`。検索語もフィルターもない一覧は PostgreSQL のまま。戻すときは比率 0(または `8c207be169b2` をチェックアウト = 50%) |
| 国の選択肢 · 管理者への案内 · Eureka のデプロイ(2027-01-01 12:57 UTC) | **`8ebf8bd24b29`**(タグ `prod/20270101-1257-8ebf8bd24b29`、直前 `8c207be169b2`)— 国の選択肢から北朝鮮を除外 · 管理者への再ログイン案内 · Eureka 登録本文の vipAddress を判定。マイグレーション · トピック · Avro の変更なし。357 秒 · スモーク 成功 4 · 失敗 0 · 省略 5(レートリミッターの 429 は二回目の 70 発で 10 回)· ディスク 65% |
| アナライザー · 色系統 · 検索語の解釈のデプロイ(2027-01-01 16:53 UTC) | **`aeb6bef318cf`**(タグ `prod/20270101-1653-aeb6bef318cf`、直前 `8ebf8bd24b29`)— 韓国語 · 日本語アナライザーの小文字 · 全角処理(再索引の後から効く)· 色系統での検索 · 検索語の解釈(フラグ 0% · API キーなし)。マイグレーション · トピック · Avro の変更なし。317 秒 · スモーク 成功 4 · 失敗 0 · 省略 5(レートリミッター 70 発: 200 27 · 429 7 · 503 36)· ディスク 66% |

### 0-1. 後から埋めたデプロイ — 2026-11-30 〜 12-17

上の表から抜けていた区間。2026-12-31 に本番サーバーのデプロイ日誌(`ops/28 --report` の元)と git で埋めた。時刻(UTC)· バージョン · 結果は日誌のままで、内容は前のバージョンとの差から取り出した。スモークの結果とかかった時間は、残っているものだけを書いた。タグは `prod/<日付>-<時刻>-<バージョン>`(成功したものだけ)。

| 時刻(UTC) | バージョン | 結果 | 入ったもの |
|---|---|---|---|
| 11-30 22:53 | `cb833a90fc78` | ✅ | autocomplete-service の初デプロイ(catalog V26)· JRE 21.0.13.1 · order の Redis キャッシュを削除 · 流入制限専用 Redis の準備 |
| 12-01 13:39 | `59476f71af21` | ✅ | catalog の検索隔壁の枠 = min(設定, プール − 2) |
| 12-02 10:51 | `e16c171fa941` | ✅ | catalog V27(商品名の韓国語 · 日本語)· 下位カテゴリのフィルターメニュー |
| 12-02 11:27 | `59476f71af21` | ✅ 旧バージョン | 36 分後に前のバージョンを再びデプロイ — 理由は記録にない |
| 12-02 12:12 | `0bc5b56d9984` | ✅ | e16c171fa941 の内容 + catalog V28(カテゴリ · ブランドのインデックス) |
| 12-03 11:42 | `f54f9c07bfa5` | ✅ | catalog V29(名前の 2 文字の断片)· 名前検索を二段階に · Solapi の SMS アダプター(オフ)· 共用 Redis のメモリ上限。この版の毎日の試験は中断 — 名前検索の失敗 68%([docs/106](106-daily-prod-traffic-test.md)) |
| 12-03 14:45 | `04bd82540ac8` | ✅ | 名前検索の実行計画を固定 · catalog のプール 5 |
| 12-04 02:12 | `0a2b75d934d8` | ✅ | user の通知 SSE が閉じるときの偽の 500 · PostgreSQL のメモリ設定 |
| 12-04 11:33 | `87ddab5add7d` | ✅ | catalog V30 〜 V32(ブランドのインデックス · フィルターキー、スイッチはオフ)· フィルターをまとめて送る |
| 12-04 23:50 | `57403399ebc1` | ✅ | catalog V33(検索索引のキュー)· フィルターキー検索をオン · 起動時の検索ウォームアップ · ES 検索の第 1 段階(お客様の割合 0) |
| 12-05 09:10 | `7366de017278` | ✅ | SQL インジェクションの点検(フィルターメニューのカテゴリ名) |
| 12-05 11:00 | `a35853e2a720` | ✅ | catalog の open-in-view をオフ · ゲートウェイの検索専用の隔壁 |
| 12-05 23:18 | `40c89ff740cb` | ✅ | メニューにない値は DB なしで 0 件 |
| 12-06 11:08 | `9eca2de0367b` | ✅ | 検索の上限を超えたら 503 の代わりに「見つからない」· 流入制限を専用 Redis へ |
| 12-07 12:07 | `806a80da4f19` | ✅ | 決済代行への照会をトランザクションの外へ · 決済経路専用の隔壁 · フィルターメニューの再計算 24 時間 |
| 12-08 12:00 | `977115546aaa` | ✅ | 17TRACK の配送照会 · Webhook(delivery V6)· cart の楽観ロックの再試行 |
| 12-10 15:14 | `b1a83d35cf33` | ❌ → 15:19 復帰 | `977115546aaa` へ自動復帰。この日の失敗の理由として残るのは二つ: 自宅ノードの flannel の経路がない · サーバーのディスク圧迫(どの回がどちらかは記録にない) |
| 12-10 16:38 | `fc5d38979023` | ❌ → 16:42 復帰 | 上と同じ |
| 12-10 23:06 | `a3685368d4bf` | ❌ | 上と同じ — 33 分後に同じ版で成功 |
| 12-10 23:39 | `a3685368d4bf` | ✅ | catalog V34(価格範囲の列)· 2 文字の断片の検索を修正(オフのまま) |
| 12-11 15:06 | `3ee9598bafd6` | ✅ | catalog の接続ごとに JIT をオフ |
| 12-12 23:03 | `a3a3133de1c7` | ✅ | 合成リクエストの印 · Redis Sentinel の第 1 段階(設定は単一のまま)· フィルターメニューの先読みを修正 |
| 12-13 14:46 | `d1db79a59be8` | ✅ | キャッシュ層のシャードのコード(スイッチはオフ)· 寿命のないキャッシュを整理。325 秒 |
| 12-15 15:48 | `1017b23b846e` | ✅ | catalog V35(企画展の `@Version`)· カテゴリ割引を商品に展開しない |
| 12-16 22:59 | `bd6a32837df0` | ✅ | レビュー一覧をサーバーで分割 · エラー系列の事前作成 · 画像アップロードをトランザクションの外へ。330 秒 |
| 12-17 06:15 | `256015e98f3d` | ❌ → 06:16 復帰 | `bd6a32837df0` へ復帰。理由は記録にない。推定: チェックアウトに Sentinel の設定三つがなかった — 29 分後、その値が入った `6d69f904d` のチェックアウトで同じイメージが成功 |
| 12-17 06:44 | `256015e98f3d` | ✅ | Redisson も Sentinel に従う · Solapi をオン · 応答の IP を隠す。334 秒 |

日誌全体(2026-09-12 〜 12-29)は成功 73 · 失敗 28 · 復帰 15 行。同じバージョンの再デプロイも 1 行と数える。

## 1. 何が変わるか

### 1-1. スキーマ — すべて追加だけ(列 · 表 · インデックス)

| サービス · DB | マイグレーション | すること | 戻し |
|---|---|---|---|
| cart · `cartdb` | V6 · V7 | 処理台帳 `cart.processed_event`(カートを空にする処理の冪等)· `processed_at` インデックス | イメージだけ |
| catalog · `productdb` | V19 〜 V22 | `processed_at` インデックス、`product(category_id, product_id)`、**`pg_trgm` 拡張** + 有効な商品の部分インデックス二つ、外部キー列のインデックス四つ | イメージだけ |
| coupon · `coupondb` | V6 〜 V9 | `used_order_id` · `payment_order_id` · `payment_until`(NULL 可の列)、`(user_id, status)` インデックス · 重複していた `idx_coupon` の削除、`processed_at` インデックス | イメージだけ |
| order · `orderdb` | V26 〜 V28 | `create_key`(冪等キー)+ 部分ユニーク、`payment_attempt` · `payment_attempt_until`、`order_product(order_id)` インデックス | イメージだけ |
| user · `userdb` | V17 · V18 | `scheduler_lock` 表、**レビュー · お気に入りの重複整理(行の削除)** + ユニーク | イメージだけ(消した行はバックアップから) |

chat · pay · notification · delivery のスキーマはそのままです。最後のマイグレーションのコミットは 2026-10-20 で、2026-10-21 のリハーサル(本番のコピー)で九つのサービスがすべて通りました。そのとき catalog V18 → V22 が 19 秒、user V18 の重複は 0 でした。

### 1-2. サービス間の契約 — 順序はあるが ops/28 は保証しない

`ops/28` は 1 段目でゲートウェイを除く **すべてのサービスを一度に** 上げ、2 段目でゲートウェイを上げます。そのため「coupon · cart を order より先に」は守られません。バックエンドが 1 ノードに集まっているのでローリングの窓は数分で、その間に起こり得ることは下のとおりです。**デプロイ直後(§5)の確認で代えます。**

| 変わったもの | 窓の中で起こり得ること | デプロイ直後にすること |
|---|---|---|
| `coupon-rollback` Avro v2(orderId) | 旧 coupon Pod が v2 を読めず `coupon-rollback.DLT` へ | DLT を元のトピックへ送り直す(§5-2) |
| `cart-empty` Avro v3(orderId) | 旧 cart Pod が読めず `cart-empty.DLT` へ | 同じ |
| order アウトボックスの新しい行の種類 `product-update` · `cart-empty` · `order-status` | 旧 order Pod のリレーが知らない種類なので FAILED | `STARTED` に戻す(§5-1) |
| クーポンの決済押さえ `/api/coupon/internal/payment-claim` | 旧 coupon が 404 → order は以前どおり通す | なし |
| クーポン見積もりの本文(カート) | 旧 coupon は本文を無視して以前どおり読む | なし |
| クーポンの `EXPIRED` 結果 | 旧 order が知らず「クーポンを確認できず」で止める(しばらく) | なし |
| config-server の Bus 削除 + マニフェストのバス無効化 env の削除 | 旧イメージに新マニフェストだと health DOWN — イメージとマニフェストが同じデプロイなので起きない | なし |

### 1-3. 動作が変わるもの(利用者 · 運用者が気づけるもの)

- **カート**: カートのない利用者のエラー画面がなくなります。
- **ログイン · アカウント**
  - 管理者によるロック · 期限切れがパスワードとソーシャルログインも止めます。
  - 2FA の有効化は最近のログインから 10 分以内だけです。
  - ログイン失敗のロックは Redis に移しました。今ロックされているアカウントはデプロイで解除されます。
  - 通知設定の変更が初めて DB に保存されます。以前変えたつもりの設定は既定値で見えます。
- **登録確認メールのリンク · ソーシャルログインの開始**: 今は 404 で、デプロイで直ります。
- **注文 · 決済**
  - すでに決済された注文の二回目の決済を断ります。
  - 注文ごとに決済画面は一つだけ開きます(別のタブは 10 分間断る)。
  - 銀行振込の入金待ちは顧客あたり 3 件までです。
  - チェックアウトの金額は catalog の現在の値に合わせ直します。
- **商品一覧の応答**: カードのフィールドだけを載せます(説明などは詳細だけ)。トップの構成は Pod のメモリに 30 秒とどまります。一覧 · 検索カードの評価はキャッシュの期限(30 · 60 分)まで古い値です。
- **フロントエンド**: セキュリティヘッダーが付きます(CSP は Report-Only)。Font Awesome CDN を外しました。
- **ログ**
  - サービスのメソッドごとの `executed in N ms` の行とゲートウェイのリクエストパスの INFO 行がなくなります。
  - JVM 起動時にストアのパスワードがログに出ません(`JAVA_TOOL_OPTIONS` から外した)。
- **メモリ**: JVM の最大ヒープがコンテナ上限の 25% → 50% です。

## 2. 事前点検 — 本番 DB、読み取りのみ

件数だけを見ます。利用者 id · メールは出力しません。

```bash
# 本番インスタンスで実行する — 実習クラスターではない(先に `hostname` · `kubectl config current-context` を見る)。
# `!` を使わない — 対話の bash は二重引用符の中の `!~` を前のコマンドに置き換える(history expansion)。
q(){ kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -U postgres -d "$1" -tAX -v ON_ERROR_STOP=1 -c "$2"; }
# 今適用されているバージョン — 出発点(cart 5 · catalog 18 · coupon 5 · order 25 · user 16)でなければ止める。
# catalog の履歴は product スキーマにある(public の V5 は古い記録)。
for db in cartdb coupondb orderdb userdb chatdb paydb notificationdb deliverydb; do
  echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"
done
echo "productdb: $(q productdb 'SELECT max(version::int) FROM product.flyway_schema_history WHERE success')"

# cart: 注文が止まるカートの行(数量 1 〜 1000 の外)— 0 であること(2026-10-21 本番 0)
q cartdb "select count(*) from cart.cart_product where cart_id is not null and (qty < 1 or qty > 1000)"

# catalog: バナー · 企画展のリンクが http(s) · '/…' の外なら画面が止める — 0 であること
q productdb "select count(*) from content.banner where link_url is not null and link_url <> '' and not (link_url ~ '^(https?://|/)')"
q productdb "select count(*) from content.event  where link_url is not null and link_url <> '' and not (link_url ~ '^(https?://|/)')"

# catalog: pg_trgm を DB の所有者(product)が作れるか — すでにあればすぐ終わる
q productdb "select extname from pg_extension where extname = 'pg_trgm'"
```

**リハーサル(推奨)**: その間に本番データが増えたので、最新の本番バックアップのコピーでもう一度回します。
— そのコピーを載せた PostgreSQL で対象バージョンの Flyway を回し、九つのサービスが通る · ROLLBACK-UNSAFE なし · user V18 の重複数を見ます。

**リハーサルの記録(2026-10-24、本番バックアップ 03:00 UTC)** — その後マイグレーションのファイルは変わっていないので、対象バージョンが `c22cd7bb5990` より後でもこの結果がそのまま当てはまります。

| サービス · DB | バージョン | 所要時間 | 件数が変わった表 |
|---|---|---|---|
| cart · `cartdb` | V5 → V7 | 6.2 秒 | `cart.processed_event` 新しい表(0) |
| catalog · `productdb` | V18 → V22 | 23.9 秒(Flyway 17.8 秒 — インデックス) | なし(履歴の表だけ) |
| coupon · `coupondb` | V5 → V9 | 6.2 秒 | なし |
| order · `orderdb` | V25 → V28 | 6.2 秒 | なし |
| user · `userdb` | V16 → V18 | 6.2 秒 | `users.scheduler_lock` 新しい表(0) — **V18 が消した重複 0 行** |
| chat · pay · notification · delivery | そのまま | 各 6 秒 | なし |

- ROLLBACK-UNSAFE なし、失敗した履歴 0。6 秒台はほとんどが Flyway コンテナの起動です。
- カートのない行 14 個(数量 0、2026-10-21 と同じ)は誰も読みません — 削除は任意。
- productdb の `public.flyway_schema_history`(V5)は古い記録です — Flyway は `product` のものだけを見ます。

## 3. デプロイ前の準備

### 3-1. バックアップ — 必須

user V18 が重複したレビュー · お気に入りの行を消します。毎日のバックアップ(03:00 UTC)とは別に、デプロイ直前にもう一つ取ります。コマンドは [docs/72 §3](72-model-refactor-deploy-runbook.md) のとおりです(物理 · 論理 · Mongo)。フォルダーは `~/backups/pre-<対象バージョン>-<時刻>` とし、§0 に書きます。

### 3-2. トピック — `ops/02`

```bash
./ops/02-create-dlt-topics.sh
```
- `order-timeline` を **コンパクション** で作ります(docs/76 §3-1)。作らないとプロジェクションが delete ポリシーで自動作成し、保持期間の後にタイムラインが消えます。
- saga-projection の入力トピック(`order` · `payment` · `order-status`)がなければ作ります。
- 秘密を載せる `outgoing-mail` には短い保持を掛けます。

### 3-3. サービスの身元 — `ops/38`

```bash
./ops/38-issue-service-identities.sh --only gateway-server   # 身元ヘッダーはゲートウェイの CN からだけ(docs/57 §16)
./ops/38-issue-service-identities.sh --only config-server    # config-server の身元が新しくできた — なければ ops/28 が止まる
```
(cert-manager を使うなら ops/39。)

### 3-4. 守ること

- **対象バージョンのイメージが GHCR にあること。** CI がそのコミットのパイプラインを緑で終えたかを見ます — `ops/28` も最初の段でイメージの有無を確かめ、なければクラスタに触れる前に止まります。
- デプロイ中は管理者の作業(商品 · クーポン · お知らせの編集)を止めます。旧 Pod と新 Pod が混ざっています。
- ディスクの空きを確かめます。全サービスの新しいイメージを取得します: `df -h /`

## 4. デプロイ

インスタンスで手で行います(本番デプロイのランナー `oci-ampere` はまだありません — docs/72 §4-2)。

```bash
cd ~/ecommerce-msa
git fetch origin main
git switch --detach <対象バージョン>          # マニフェストもそのコミットのものに
./ops/28-deploy.sh --report                  # 前回のデプロイの環境名(local)と直前のバージョン(b7c5053a45e8)を確認
./ops/28-deploy.sh local <対象バージョン> --dry-run
./ops/28-deploy.sh local <対象バージョン>
```

- 1 段目でゲートウェイを除くサービスがすべて起動する間に、各サービスが自分のマイグレーションを適用します。catalog のインデックス作成は本番の商品数（200 万）で数十秒です — 2026-10-21 の本番コピーのリハーサルで V18 → V22 が 19 秒。起動プローブ（5 分）の中で、その間は商品の書き込みだけが待ちます。
- 2 段目でゲートウェイを上げ、スモーク(`ops/06`)を回します。スモークが失敗すれば `b7c5053a45e8` へ **自動復帰** します(§7)。
- ゲートウェイの Service が LoadBalancer → ClusterIP に変わります(B-85)。外からはトンネルだけで入ります。

## 5. デプロイ直後 — 10 分以内に

### 5-1. アウトボックス — 旧リレーが FAILED を付けた新しい種類の行

(`q` は §2 の関数です。)

```bash
q orderdb "SELECT event_type, count(*) FROM orders.payment_outbox_event WHERE outbox_status = 'FAILED' GROUP BY 1"
q orderdb "UPDATE orders.payment_outbox_event SET outbox_status = 'STARTED'
            WHERE event_type IN ('product-update', 'cart-empty', 'order-status') AND outbox_status = 'FAILED'"
```
送り直しても安全です。受け取る側(catalog · cart · saga-projection)が eventId で重複を弾きます。上の三種類以外の FAILED は今回のデプロイと無関係です — その行は `OrderOutboxRowFailed` アラートで別に見ます。

### 5-2. DLT — ローリングの窓で旧 Pod が読めなかったメッセージ

```bash
for t in coupon-rollback.DLT cart-empty.DLT payment.DLT order.DLT; do ./ops/56-dlt-replay.sh list "$t"; done
# パーティションごとの最近の件 — 位置 · キー · 元の位置 · 失敗したグループ · 例外。今回のデプロイ時刻のものだけを選ぶ。
./ops/56-dlt-replay.sh replay coupon-rollback.DLT <パーティション> <オフセット|開始-終了>           # 何を送るかを見せるだけ
APPLY=1 ./ops/56-dlt-replay.sh replay coupon-rollback.DLT <パーティション> <オフセット|開始-終了>   # 送る — バイトそのまま · 元のパーティション
```
コンソールツールで送り直しません(Avro が壊れる)。元のトピックの **すべてのコンシューマーグループ** がもう一度受け取ります。そのため送り直すのは、受け取る側が冪等な `coupon-rollback` · `cart-empty`(処理台帳 · eventId)だけです。`payment.DLT` · `order.DLT` は送り直さず、下のように原因ごとに処理します(決済応答を送り直すと別のグループがもう一度処理し得る — ops/56 のコメント)。
- `payment.DLT` に delivery グループのレコードがあれば、その注文は配送が作られていません。管理者の配送復旧で埋めます(PAID · PROCESSING の注文だけ)。
- `order.DLT`(決済要求)にレコードがあれば、その注文は決済が始まっていないか、決済されたのに注文が決済前です。アラート `OrderPaymentUnconfirmed` · order のログ「결제 대사」で注文を探し、決済事業者のコンソールと合わせます。

### 5-3. Redis — 古い永続の商品キャッシュ

products キャッシュは今は 30 分の期限 · キー接頭辞です。古い永続キーを一度消します(次の照会がまた埋める)。
```bash
kubectl -n redis exec deploy/redis -- sh -c 'export REDISCLI_AUTH="$REDIS_PASSWORD";
  redis-cli --scan --pattern "products::*" | xargs -r -n 200 redis-cli del >/dev/null; echo done'
```

## 6. デプロイ後の確認

### 6-1. スキーマ
```bash
for db in cartdb coupondb orderdb userdb; do echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done
echo "productdb: $(q productdb 'SELECT max(version::int) FROM product.flyway_schema_history WHERE success')"
# 期待: cart 7 · coupon 9 · order 28 · user 18 · catalog 22(chat · pay · notification · delivery はそのまま)
```

### 6-2. 画面 — 一周

| 確認 | 期待 |
|---|---|
| カートのないアカウントでカートを開く → 商品を入れる → 最後の行を消す | エラー画面なしで「空」 |
| `https://www.ysyproject.com/user-service/registrationConfirm?token=x` | 失敗画面へリダイレクト(404 ではない) |
| ソーシャルログインの開始 | 事業者の画面へ行く |
| 注文 → カード(テスト)· PayPal(サンドボックス)· 銀行振込 | 決済完了、注文詳細に「進行記録」(docs/76) |
| 上の決済の間のブラウザ開発者ツールのコンソール | CSP 違反の報告がない(あればその出所をポリシーに足す — §8) |
| トップ · 検索 · 企画展のカード | 写真 · 価格 · 割引 · 在庫バッジ · 色見本が以前どおり |

### 6-3. コマンドで

```bash
kubectl -n ecommerce get pods                                         # 再起動 · OOMKilled なし
kubectl -n ecommerce top pods                                         # ヒープ 50% — 上限に届くサービスは JVM_MAX_RAM_PERCENTAGE(例: 45)
kubectl -n ecommerce get svc gateway-server                           # ClusterIP · ポート 8000 だけ
curl -sI https://www.ysyproject.com/ | grep -iE 'x-frame-options|content-security-policy-report-only|strict-transport'
curl -s https://www.ysyproject.com/ | grep -c font-awesome            # 0
curl -s 'https://www.ysyproject.com/catalog-service/api/search?page=1&pageSize=1' | grep -c '"description"'   # 0 — 一覧はカードのフィールドだけ
for d in order-service cart-service; do kubectl -n ecommerce logs deploy/$d --since=30m | grep -c LazyInitializationException; done   # 0
kubectl -n ecommerce logs deploy/catalog-service --since=30m --tail=-1 | grep -cE '검색 질의 시간 초과|검색 연결 소켓 읽기 시간 초과'    # 0(ログの文言は韓国語)
./ops/05-check-observability.sh                                       # サービス指標 11 個 up · node-textfile up
```

## 7. 失敗したら

- **スモーク失敗**: `ops/28` が `b7c5053a45e8` へ自動復帰します。マイグレーションはすべて追加だけなので旧イメージがそのまま起動します(リハーサルで確認)。復帰の後は新しい種類のアウトボックス行(§5-1)が旧リレーによって FAILED になります — もう一度上げるときに同じ UPDATE をします。
- **一つのサービスだけ起動しない**(ローリングが止まる): 旧 Pod が動き続けます。`ops/28` が出した起動エラーを見て、直したイメージでもう一度デプロイします。
- **user V18 で消した行が必要**: §3-1 の論理ダンプからその表だけを戻します。

### 7-1. 1 回目(2026-10-24)— スモーク 3 番「429 が出ない」で自動復帰

- **何が**: イメージ · マイグレーション · 2 段目のゲートウェイまで上がった後、スモーク 3 番(同じ客の同時 70 発 → 429 が一つでも)が 429 を受けなかった。残り(ゲートウェイ health · フォールバック 503 · カタログ 200)は通過。
- **なぜ**: このリリースでゲートウェイの Redis コマンドタイムアウトが 60 秒(Lettuce 既定)→ 500ms になった(B-84)。超えた流入制限のコマンドは**通過**(fail-open)。起動直後のゲートウェイの最初のコマンドは接続 · AUTH · スクリプト読み込み(EVALSHA → NOSCRIPT → EVAL)を一緒に払い、全サービスが一度に上がった Ampere 1 台でそれが上限を超えた。以前は 60 秒待って 429 が出た。再現(実際のゲートウェイ + 実際の Redis、開発機): 温めなしでは起動直後の最初の 70 発のうち **57 発が通過**(バースト 40)。
- **直したもの**: ゲートウェイが readiness の前に流入制限のスクリプトを一度実行する(`RateLimiterWarmup` — 客と重ならないキー、Redis に届かなければ警告だけで起動)。同じ再現で最初の 70 発のうちちょうど 40 発通過 · 30 発 429。スモーク 3 番は 429 がなければ 3 秒後に一度だけ撃ち直し、毎回コード別の数を残す(制限が抜けたゲートウェイは撃ち直しても 429 がない)。テスト `RateLimiterLiveTest`(コンテナ — 温めを外すと失敗)。
- **同じことは客にも**: デプロイ · 再起動直後の数秒は流入制限がなかった。本番 b7c5053 は逆に Redis が一瞬切れると全リクエストが最大 60 秒止まる。
- **再デプロイ**: 対象バージョンはこの修正が入ったコミット(CI 緑)。§2 · §3 はやり直さなくてよい(マイグレーションのファイルはそのまま · バックアップは今日)— §4 から。復帰が残したアウトボックスの FAILED 行は §5-1 の UPDATE が一緒に処理する。

### 7-2. デプロイ後の発見(2026-10-24)— 注文 · 決済の案内通知が作られていなかった

- **何が**: `order.DLT` · `payment.DLT` に notification グループ(`notification-order` · `notification-payment`)が対で溜まった — 10-16 〜 10-22 に 6 組(b7c5053)、デプロイ後の Stripe 注文 2 件で 8 組。`ops/56 list` の原因の連鎖: `BatchListenerFailedException → NullPointerException`。
- **なぜ**: 通知メールの件名を地域の言語に変える行が `Locale.forLanguageTag(locale)` だった。地域(`notification_preference.region`)は**電話番号を認証して**初めて入るので、未認証の利用者は `locale` が null → NPE。その行がメールの失敗を防ぐ try の外だったため、**通知の作成ごと**失敗した(メール受信をオンにした利用者の注文 · 決済 · 配送 · クーポン · 再入荷の案内すべて)。
- **直したもの**: 地域が分からなければ件名はそのまま · メールの言語は既定、メールの準備すべてを try の中へ(通知はメールと関係なく作る)、警告ログは例外メッセージの代わりにクラス名(`NotificationMailLocaleTest` — 戻すと失敗)。~~次のデプロイに入る。~~ → ✅ 同じ日に `6501d3fd8e60` で適用(§0「続くデプロイ」— 新しい注文の「注文受付」メールが届いた)。
- **溜まった DLT**: 再送しない(元のトピックのすべてのグループが受け直す)。逃した案内は注文 8 件 — 必要なら管理者のお知らせで。

## 8. 数日後 — 観察を経た次の段階

| いつ | すること | 根拠 |
|---|---|---|
| デプロイの翌日 | `SINCE=24h ./ops/37-check-mtls.sh` の ①-3 が 0 なら `INTERNAL_AUTH_IDENTITY_MODE=enforce` → `ops/28 --config-only` + バックエンドの再起動 → ②-2 が 403 — ✅ 2026-10-26 ①-3 0(SINCE=24h)→ ConfigMap を enforce — 適用済み(`d68f0307e979`、②-2 403) | docs/57 §16「身元ヘッダー」 |
| デプロイの翌日 | `kubectl -n ecommerce logs deploy/eureka-server --since=24h \| grep -c '\[eureka write\]'` が 0 なら `EUREKA_WRITE_AUTH_MODE=enforce` → `--config-only --restart eureka-server` — 2026-10-26: 1 件(サーバーの自己複製 `peerreplication/batch` — `my-url` で修正、docs/57 §16)、そのイメージ(`d68f0307e979`、2026-10-26)のデプロイ後にもう一日 — ✅ 2026-10-30 0 件 → ConfigMap を enforce — 適用済み(16:51 UTC `907b06ab` の `--config-only --restart eureka-server`: ログ `mode=ENFORCE (CA 읽음)` · 10 分の `[eureka write]` 0 · サービス Pod の再起動 0) | docs/57 §16「Eureka 書き込み」 |
| 決済を一周した後 | CSP 違反がなければ frontend nginx の `Content-Security-Policy-Report-Only` → `Content-Security-Policy`(次の frontend イメージ) — ✅ 2026-10-25 コンソールの違反 0(カード・PayPal・銀行振込)→ `61f546a8b125` で強制を適用済み(応答ヘッダーを確認) | docs/57 §19 |
| デプロイが安定した後 | `LOCAL_KEY_STORE_PASSWORD` の交換 — `./ops/59-rotate-store-password.sh` check → apply(ストアのパスワードだけ · 鍵はそのまま · 一つずつ再起動)→ 一日後に cleanup。古いパスワードが過去のログに残っている — ✅ 2026-10-25 10:21 UTC apply(ストア 27 · 写し 14 · 13 個の再起動 0 · ops/37 403/200)、cleanup ✅ 2026-10-26(写し 21 個を削除 — Secret 14 · certs/ 6 · 20-secret.yaml)。⚠️ 全 Pod が起動し直したので identity · Eureka enforce の 24 時間の窓は 10-26 11 時 UTC から | docs/57 §16「ストアのパスワード」 |
| 1 週間ほど後 | contract リリース: order の `order_address.order_id` · `orders.tax_price`、user の `lock_expires_at` · `failed_login_attempts` 列の削除(ROLLBACK-UNSAFE の宣言)+ catalog の旧名前インデックス(V21 `idx_product_name_trgm`)の削除 — 2026-10-31 コミット(order V29 · user V19 · catalog V24)、**適用済み 2026-11-03 `7ef62043a98f`**(§0): 手順 §8-2 | docs/72 §7 |
| デプロイ後に一度 | 本番 b7c5053 の期間にアラートなしで過ぎた可能性のある「Pod ごとの最初の一件」— ログの「이중 결제」· DLT トピックを見渡す | B-101 |
| 判断の後(作業するか決めてから) | まれな価格フィルター検索の 503 をなくす — 商品ごとに画面価格(常時割引 · 企画展を適用)の最低 · 最高を列に持ち(サイズの価格 · 割引 · 企画展が変わるときに更新)、`(category_id, 最低価格)` のインデックスで候補を先に絞る。コスト: マイグレーション(列 · インデックスの追加、本番 200 万件の埋め込み) · 更新経路 · テスト。それまでは合う商品がごく少ない価格帯で 5 秒上限の 503 — 画面は「サーバーが一時的に応答していません」の案内(2026-10-26 本番の 10 分で「검색 질의 시간 초과」2 件)。下限 > 上限 · 件数は `d837605d7902` で解決済み。移行計画は §8-1 | docs/83 §2.8 |
| 判断の後 | まれ · 0 件の組み合わせへの一般的な対策(2026-10-26 整理) — `LIMIT` で数行だけ取る計画は、合う行がまれだとカテゴリを最後まで走査する(5 秒上限 → 503)。知られた手法: ① あり得ない組み合わせは DB に聞かない(下限 > 上限 · 別の親のサブカテゴリ — `d837605d7902` · `d68f0307e979` で適用済み) ② ファセット件数 — フィルターメニューの値ごとに今の条件での件数を前もって計算し、0 件の値は薄く · 非表示(EC サイトの標準、今の `SearchFilterFacets` は値だけ) ③ 非正規化列 + 複合インデックス(上の行) ④ 転置インデックスの検索エンジン(ES — フラグ `catalog.search-engine`、ファセット件数も集計で一緒に) ⑤ 時間上限に達したら 503 ではなく見つかった分 + 「これ以上なし」(小さい変更 — ③ より先にできる)。PostgreSQL の補助手段(まれな側 — 連結表 `(subcategory_id, product_id)` — から始める、`CREATE STATISTICS`、部分インデックス)は ③ の代わりにならない。勧める順序 ⑤ → ③(または ④)→ ② | docs/83 §2.8 |
| 判断の後 | カテゴリツリーの拡張(2026-10-26 整理) — 今は 2 段 · サブカテゴリは一つだけ選ぶ(商品に最上位の `category_id`、サブは `product_subcategory` のインデックス) — 子の数(10 個超)は性能と無関係。複数選択を入れるとき: グループ内は OR · グループ間は AND、`subcategory_id = ANY(:ids)`(今のインデックスのまま)、サーバーは別の親の子を捨て、子を全部選んだら親一つに置き換える、画面は子が 10 個を超えたら先頭の数個 + 「もっと見る」(多ければグループ内の検索欄 · ファセット件数と一緒に)。3 段以上: 毎回の再帰 CTE + 長い `IN (…)` ではなく、商品に祖先 id の配列(`int[]` + GIN、`@> ARRAY[…]`)または経路(`ltree` + GiST)、ツリー自体は materialized path · closure table(nested set は更新が高い)。親子の判定(`subcategoryOutsideCategory`)は「親が同じか」→「祖先か」に、ツリー(数百行)はメモリにキャッシュ · 管理者の変更時に消す | — |

### 8-1. 移行計画 — 無停止スキーマ変更(上の「判断の後」·「1 週間ほど後」の行)

根拠: db_modeling リポジトリ `sql-tuning-lab/docs/2003-오라일리-튜닝북-실습-매핑.md` の X-3(PostgreSQL の無停止スキーマ変更 — 1,000 万行の実測)。その結論をこのリポジトリの二つの作業に当てはめたもの。

**価格範囲の列(まれな価格帯の 503)** — expand のみで contract はない。

> **2026-12-10 コード完了 — catalog V34 · `ops/69 pricerange` · スイッチ `CATALOG_SEARCH_PRICE_RANGE`(既定 false)、本番適用前。** 下の計画との違い:
>
> 🕰️ **2026-12-13 週次点検 — 今は本番で有効**: 埋めは 12-17 を待たず 2026-12-11 ~16:10 ~ 17:40 UTC に行い(`pricerange-check` 空欄 0 · 計算との違い 0)、スイッチは 2026-12-12 ~12:14 UTC `--config-only --restart catalog-service` で入れた(v2c — [docs/111](111-search-measurement-queries.md) §3)。本番オーバーレイ `k8s-overlays/local/kustomization.yaml` が `search-price-range.yaml`(`CATALOG_SEARCH_PRICE_RANGE: "true"`)を載せる — 下の「まだどこでも有効にしない」はその前の記録で、今の `SearchFilterKeysOverlayTest` は「本番だけ」(`priceRangeOnlyInProduction`)を見る。
>
> - 列の値は**企画展を除いた**表示価格(サイズ行ごとの `定価 × (100 − 常時割引) / 100`、小数 2 桁 — `product.shown_price`)の最低 · 最高。企画展は開始 · 終了 · カテゴリ全体が頻繁に変わり、列で追うとカテゴリ一つで数万行を書き直すことになる。企画展は値を下げるだけなので、下限(`max_price ≥ 下限`)はそのまま、上限(`min_price ≤ 上限`)は企画展の商品(商品指定 id · カテゴリ指定)をその条件から外す — 選んだカテゴリ全体が企画展なら上限の絞り込みはしない(`SearchService.priceRangeFilter`)。
> - ② 新しい書き込みはアプリのコードではなく**トリガー**(V31 のフィルターキーと同じ形 — SKU 割引 · サイズ価格が変わるとその商品を計算し直す)。企画展を列から外したのでトリガーで計算でき、管理画面 · 一括登録 · ops スクリプトをすべて覆う。デモ生成器はセッションで `product.price_range_trigger = off` にして束ごとに一度に埋める。
> - ⑤ インデックスは V34 の中の通常の `CREATE INDEX` — 埋めた列だけを持つ部分インデックス(`(category_id, min_price) WHERE status <> 'DELETED' AND min_price IS NOT NULL`)なので作成時は空(表は一度読む、V31 と同じ判断)。
> - ③ · ④ 埋めは `ALLOW_PROD=1 ./ops/69-autocomplete-data.sh pricerange`(NULL だけ · 束ごとにディスク · スロット · スタンバイ再生の確認 · VACUUM)→ `pricerange-check`(価格があるのに NULL 0 · 最低 > 最高 0 · 無作為 2,000 件が計算と同じ)が通ってからスイッチ。列二つ(numeric)なので 1 行の WAL は 2 文字断片より小さいが 200 万行の UPDATE — 12-17(12-09 のアーカイブが外れた後)以降か、先に DB ノードのボリュームの余裕を見る。
> - テスト: catalog `SearchSkuFilterScaleTest`(トリガーの値 · スイッチを有効にしても結果が同じ — 企画展の商品 · サイズ 100 · 300 の商品が 200 帯で 0 件) · `SearchServiceUnitTest`(絞り込み条件) · common `AutocompleteDataScriptTest`(pricerange の束 · 判定) · `SearchFilterKeysOverlayTest`(まだどこでも有効にしない)。変異: 企画展の商品を外さないと企画展 50% の商品が「80 以下」から消える(失敗 1)。

| 段階 | 何を | X-3 の根拠 · 注意 |
|---|---|---|
| ① 列の追加 | catalog の新しいマイグレーション: `product.product` に `min_price` · `max_price`(NULL 許容、既定値なし) | `ADD COLUMN` はカタログだけを変える(1,000 万行で 35ms)— Flyway でそのまま |
| ② 新しい書き込み | 商品 · サイズ価格 · 常時割引 · 企画展が変わる箇所でアプリが二つの列を一緒に更新 | X-3 のトリガー二重書き込みの代わりにアプリのコード — 企画展の割引はメモリ上の規則(`EventPricing`)でトリガーでは計算できない |
| ③ 埋め込み | 200 万件を 1 万行のバッチ UPDATE で(ops スクリプト、冪等 — NULL の行だけ) | バッチ 1 万で約 10 万行/秒(X-3 ③)— 本番機はもっと遅いことがある。Flyway の一つのトランザクションでは行わない(起動プローブ 5 分 · 巨大な dead tuple) |
| ④ 後片付け | 埋めた直後に `VACUUM (PARALLEL 0, ANALYZE) product.product` | 大量更新直後の DDL は autovacuum の後ろで `deadlock_timeout`(1 秒)だけ塞がれる(X-3 ③ — 1,034ms → 44ms)。`PARALLEL 0` は postgres Pod の `/dev/shm` 64MB のため(§0 続くデプロイ 4) |
| ⑤ インデックス | `(category_id, min_price)` を `CREATE INDEX CONCURRENTLY` | その文一つだけのマイグレーション — Flyway 11.7.2 は `CONCURRENTLY` を見分けてそのファイルをトランザクション外で流す(`.sql.conf` 不要 — catalog V24 · `ProductNameTrgmDropMigrationTest` で確認、2026-10-31)— 通常の `CREATE INDEX` は作成中に商品の書き込みを塞ぐ |
| ⑥ 検索の切り替え | `SearchService` が価格条件を二つの列で先に絞り、既存の EXISTS はその中だけで | 列が空の間(③ の前)は従来の経路 — 機能フラグまたは「NULL なら従来の条件」 |

**contract リリース(order · user の列削除)**

- `DROP COLUMN` はカタログだけを変えるが、一瞬 `ACCESS EXCLUSIVE` を取る。PostgreSQL のロック待ち行列は FIFO — その表に長い照会があると、DDL が待つ間に後ろの読み書きがすべて DDL の後ろに並ぶ。
- 短い `lock_timeout` + 再試行(gh-ost 方式)をそのまま使わない — X-3 では 29 倍悪化した(失敗した試行ごとに新しい要求が後ろに積もる)。長い照会のないデプロイの窓に回し、直前に `pg_stat_activity` でその表の長時間の照会がないか見る。
- `ALTER COLUMN … TYPE` のような再書き込みは読み取りまで塞ぐ(1,000 万行で 7.8 秒のうち 98%)— この二つのリリースにはない。出てきたらシャドー列 + バッチ埋め込み + RENAME に分け、RENAME は既に開いた接続で(新しい接続のコストが cutover 時間のほぼ全部 — X-3 の最後の節)。
- 該当なし: replica lag のスロットル(本番は replica のない単一 PostgreSQL)。

デプロイが終わったら残作業の一覧の「次のデプロイと一緒に」の項目を「適用済み」に移し、この文書の一番上の状態に結果を書きます。

### 8-2. contract リリース — 手順(2026-10-31 コミット · 適用済み 2026-11-03 `7ef62043a98f`)

何を消すか — どれも今の本番イメージ(`d68f0307e979`)が使わないものです(4415e498565c まとめリリースから)。

| サービス | マイグレーション | 消すもの | 戻し |
|---|---|---|---|
| order | V29 | `orders.order_address.order_id`(住所 → 注文の外部キー · `idx_order_address` も一緒に)· `orders.orders.tax_price` | ROLLBACK-UNSAFE — 4415e498565c 以降のイメージはそのまま起動する。⚠️ 実際の境目はもっと前(2026-12-16 確認): 二列のマッピングを外したのは `0c105d5aa`(2026-10-04)— それ以降のイメージ(V29 ファイルが「使う」と書いた `b7c5053a45e8` を含む)もそのまま起動する。適用済みのマイグレーションなのでファイルの説明は直さない(チェックサム) |
| user | V19 | `users.users.lock_expires_at` · `failed_login_attempts`(ロックは Redis) | ROLLBACK-UNSAFE — 同じ |
| catalog | V24 | `product.idx_product_name_trgm`(V21、`lower(name)` — 名前検索は V23 の search_key インデックス) | インデックスだけ — 戻しても起動する |

catalog は `DROP INDEX CONCURRENTLY` です — 通常の `DROP INDEX` は商品表に ACCESS EXCLUSIVE を取り、フィルターメニューの計算(最大 600 秒)の後ろに並ぶとその間の商品の読み取りがすべて止まります。order · user の `DROP COLUMN` はカタログだけを変えますが一瞬 ACCESS EXCLUSIVE を取るので、その表に長く開いたトランザクションがないときに流します(§8-1 — 短い `lock_timeout` + 再試行は使わない)。

**デプロイ前**

```bash
# 本番インスタンスで。q は §2 のもの。
# 1) バックアップの窓を避ける — postgres-backup(03:00 UTC、約 3 分)の pg_dump は全表に ACCESS SHARE を持つ
date -u
# 2) 三つの DB で 30 秒を超えて開いているトランザクション — 0 であること(照会の原文は出さない)
for db in orderdb userdb productdb; do
  echo "$db: $(q "$db" "select count(*) from pg_stat_activity where datname = current_database() and pid <> pg_backend_pid() and xact_start < now() - interval '30 seconds'")"
done
# 2-1) 0 でなければ何か — 誰が · どの状態で · どれだけ(照会は最初の一語だけ)、そして消す表を持っているか
q orderdb "select pid, usename, application_name, coalesce(host(client_addr),'local'), state,
  date_trunc('second', now()-xact_start), upper(split_part(ltrim(query),' ',1)), backend_xid is not null as wrote
  from pg_stat_activity where datname = current_database() and pid <> pg_backend_pid()
  and xact_start < now() - interval '30 seconds'"
q orderdb "select c.relnamespace::regnamespace||'.'||c.relname, l.mode from pg_locks l join pg_class c on c.oid = l.relation
  where c.relnamespace = 'orders'::regnamespace and l.pid in (select pid from pg_stat_activity
  where datname = current_database() and pid <> pg_backend_pid() and xact_start < now() - interval '30 seconds')"
# 3) 今のバージョン — order 28 · user 18 · catalog 23
for db in orderdb userdb; do echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done
echo "productdb: $(q productdb 'SELECT max(version::int) FROM product.flyway_schema_history WHERE success')"
```
- 2-1 の判別(userdb は `users`、表ロックの照会のスキーマだけ変える):

  | 見えるもの | 意味 | 対処 |
  |---|---|---|
  | `postgres` · `pg_dump`(または `pg_dumpall`)· `local` · `idle in transaction` | 接続が切れて止まった **手動バックアップ**(docs/72 §3 — 2026-11-02 に 9 日もののが一つ) | `wrote` が f なら `select pg_terminate_backend(<pid>)`。そのバックアップフォルダの `pg-all.sql.gz` はその DB から抜けている — 使わない |
  | `PostgreSQL JDBC Driver` · サービス Pod のアドレス · `idle in transaction` | アプリのコネクションリーク | その pid を切り、どのサービスか(`kubectl get pods -A -o wide`)を記録して原因を探す |
  | `active` · サービス Pod · SELECT | スケジューラなどの長い照会 | 終わるのを待つか切る — 繰り返すならその作業の時刻を避ける |
  | 03:00 UTC ごろの `pg_dump` | CronJob のバックアップ(約 3 分) | 終わるのを待つ — 切らない |

  表ロックの照会に消す列の表(`orders.orders` · `orders.order_address`、user は `users.users`)が出たら、そのままデプロイしない — `DROP COLUMN` がその後ろで待ち、その表の要求がすべてその後ろに並ぶ。
- バックアップ(必須): [docs/72 §3](72-model-refactor-deploy-runbook.md) のとおり — `tmux` の中で、末尾の `dump complete` と残ったダンプのセッション 0 まで。フォルダは `~/backups/pre-<対象バージョン>-<時刻>`。消した列の値はバックアップにだけ残ります。

**デプロイ** — §4 と同じです(`git switch --detach <対象バージョン>` → `./ops/28-deploy.sh local <対象バージョン>`)。`ops/28` はこの範囲の ROLLBACK-UNSAFE を知らせて**自動復帰を切ります** — スモークが失敗してもそのまま止まります。戻すときは `FORCE_UNSAFE_ROLLBACK=1 ./ops/28-deploy.sh local --rollback`(直前の `d68f0307e979` は消した列を使わないのでそのまま起動する)。4415e498565c より古いイメージに戻すなら、V29 · V19 のファイルの ROLLBACK-UNSAFE の説明どおり列を先に戻します(値は戻らない — バックアップ)。

**デプロイ後**

```bash
for db in orderdb userdb; do echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done   # 29 · 19
echo "productdb: $(q productdb 'SELECT max(version::int) FROM product.flyway_schema_history WHERE success')"                 # 24
q orderdb  "select count(*) from information_schema.columns where table_schema = 'orders' and ((table_name = 'orders' and column_name = 'tax_price') or (table_name = 'order_address' and column_name = 'order_id'))"   # 0
q userdb   "select count(*) from information_schema.columns where table_schema = 'users' and table_name = 'users' and column_name in ('lock_expires_at', 'failed_login_attempts')"  # 0
q productdb "select count(*) from pg_indexes where indexname = 'idx_product_name_trgm'"   # 0
q productdb "select count(*) from pg_index x join pg_class i on i.oid = x.indexrelid where not x.indisvalid"   # 0 — CONCURRENTLY が残した無効インデックスなし
kubectl -n ecommerce get pods   # 再起動 0
```
画面: 商品名の検索 · ログイン · 注文詳細が開けば OK です。

---

## 9. SLO 段階 0 · 待ち項目の点検表 — 適用済み(2026-11-19 `64b7c7a38cb2`)

> **対象**: improve の最新コミットのうちパイプラインが緑のもの（12 桁、§0 の表に書く）。2026-11-15 時点の待ち項目は下の表すべてです。**戻せないマイグレーションはありません**（cart V8 · order V30 とも追加だけ）— 自動復帰が有効なデプロイです。ただしアウトボックスの保持が最初の周期で **2026-07 のパーティションを消します**（§9-2 ③）。

### 9-1. 載るもの

| 項目 | イメージ | 変わること | 根拠 |
|---|---|---|---|
| SLO の指標 | すべてのバックエンド（common） | `http.server.requests` に 0.3 · 1 秒のバケット、すべてのコンシューマーファクトリーに遅延の指標 — 動作の変化なし | docs/91 §2 · §3 |
| SLO `gateway` | gateway | ルートタイマー `spring.cloud.gateway.requests`（0.3 · 1 · 2 秒のバケット） | docs/91 §2-7 |
| 前段キャッシュの印 | catalog | すべての API 応答に `Cache-Control` — 公開 GET 十三（2026-12-05 `/api/search/category` 削除前は十四）の 200 だけ `public, max-age=0, s-maxage=30, …`、ほかは `no-store`。Cloudflare の規則を有効にするまでは動作の変化なし | docs/91 §2-9 |
| アウトボックスの保持 | order · pay · cart · user（common） | 今月 + 前 3 か月だけ残し、すべて COMPLETED の月を DETACH → DROP | docs/09 §4.6 |
| cart の再検討 | cart | V8 インデックス、cart-rollback の NPE、範囲外 style は 400 | docs/38 §2.5 |
| オフセット earliest | catalog · coupon · order · chat | グループがある本番では変化なし、order V30 の処理台帳 | docs/89 §2-1 · B-110 |
| 管理者フォーム | frontend | 商品 · カテゴリーの登録が入力した値を送る | `AdminInput.jsx` |
| **JRE セキュリティ修正** | **全バックエンド** | JRE `17.0.20.1` → `17.0.21_9`(10 月 CPU)+ エントリポイントに `-XX:-UseBASE64Intrinsics`(CVE-2026-114938 の回避)— 動作変化なし、ガード B-113 | docs/57 §20 |
| **nginx セキュリティ修正** | **frontend** | `nginx:1.27-alpine` → `1.30.7-alpine@sha256`（NGINX2Root · CVE-2026-123007）— 設定はそのまま · 動作の変化なし、ガード B-114 | docs/57 §21 |

### 9-2. デプロイ前

```bash
# ⓪ チェックアウトが今の本番バージョンか — ops/28 はこのツリーを読む。違えば先に合わせる（git switch --detach <本番 SHA>）。
#    2026-11-19 に二度踏んだ: ops/32 drift が「適用済みなのにリポジトリにファイルがない」（チェックアウトが 9 日古い）で
#    捕まえ、同じ日にインスタンスで git switch <ブランチ> + git pull でまた外れた。本番で git pull は使わない —
#    必要なファイルだけ git fetch + git show FETCH_HEAD:<パス> で取り出す（ops/45 の冒頭）。
git -C ~/ecommerce-msa log --oneline -1
git -C ~/ecommerce-msa status -sb | head -3        # '## HEAD (no branch)' · 未コミットの変更なし
# ① ゲート — 対象コミットの CI がリリース候補まで緑
# ② 長いトランザクション 0 · 03:00 UTC のバックアップ窓を避ける（§8-2 の 2-1）
q(){ kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -U postgres -d "$1" -tAX -v ON_ERROR_STOP=1 -c "$2"; }
for db in cartdb orderdb paydb userdb productdb coupondb; do echo "$db: $(q "$db" "select count(*) from pg_stat_activity where state <> 'idle' and xact_start < now() - interval '30 seconds'")"; done
# ③ アウトボックス 2026-07 — すべて COMPLETED ならデプロイ後の最初の周期（起動 30 秒後）に消える。残すならそのサービスに OUTBOX_PARTITIONS_RETENTION_MONTHS=0
q orderdb "select coalesce(outbox_status,'NULL'), count(*) from orders.payment_outbox_event_2026_07 group by 1"
q paydb   "select coalesce(outbox_status,'NULL'), count(*) from pay.order_outbox_event_2026_07 group by 1"
q cartdb  "select coalesce(outbox_status,'NULL'), count(*) from cart.outbox_event_2026_07 group by 1"
q userdb  "select coalesce(outbox_status,'NULL'), count(*) from users.outbox_event_2026_07 group by 1"
```

④ バックアップ — docs/72 §3（tmux で一行ずつ、残ったダンプ 0 を確認）。期待するスキーマ: cart 7 → 8 · order 29 → 30。

### 9-3. デプロイと直後の確認

```bash
git switch --detach <SHA> && ./ops/28-deploy.sh local <SHA>
for db in cartdb coupondb orderdb userdb; do echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done
# JRE の版 · 回避オプション — 全バックエンドが 17.0.21、コマンドラインに -XX:-UseBASE64Intrinsics (docs/57 §20 · B-113)
kubectl -n ecommerce exec deploy/order-service -- java -version 2>&1 | head -1
for d in order-service catalog-service gateway-server; do printf '%s: ' "$d"; kubectl -n ecommerce exec deploy/$d -- sh -c 'tr "\0" " " < /proc/1/cmdline' | grep -o '\-XX:-UseBASE64Intrinsics' || echo "なし — B-113 違反"; done
kubectl -n ecommerce exec deploy/frontend -- nginx -v 2>&1                          # nginx/1.30.7 (docs/57 §21 · B-114)
# 期待: cart 8 · coupon 9 · order 30 · user 19（catalog 24 はそのまま）
kubectl -n ecommerce get pods                                                        # 再起動 0
for d in order-service pay-service cart-service user-service; do echo "$d: $(kubectl -n ecommerce logs deploy/$d --since=10m | grep '아웃박스 파티션 보존' | tail -2)"; done
./ops/56-dlt-replay.sh list | grep -E 'cart-rollback|order\.DLT|payment\.DLT'      # デプロイ前より増えない
# 前段キャッシュの印 — 規則を有効にする前なので cf-cache-status は DYNAMIC が正しい
curl -sI https://www.ysyproject.com/catalog-service/api/content/home | grep -iE '^cache-control|cf-cache-status'     # public, max-age=0, s-maxage=30, …
curl -sI 'https://www.ysyproject.com/catalog-service/api/content/home?probe=x' | grep -i '^cache-control'          # no-store
curl -sI 'https://www.ysyproject.com/catalog-service/api/stock?items=1' | grep -i '^cache-control'                   # no-store
```

**観測スタック**（本番ノード、いつも二ファイル）— 新しいルール（slo 五つ · slo-budget · kafka-consumer · `OutboxPartitionRetentionStalled` · `ChatFanoutPublishFailed`）· プローブ · ダッシュボード:

```bash
docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml up -d --force-recreate blackbox-exporter prometheus
# ダッシュボードは Grafana がファイルを読み直す（約 10 秒）。見えなければ同じ二ファイルで restart grafana
```

🔴 **`--force-recreate` を外すと何も起きません**(2026-11-19 に踏みました)。変わったのはマウントされた
`alert-rules.yml` · `prometheus.oci.yml` · `blackbox.yml` だけなので compose はコンテナをそのままにします —
`docker ps` が **`prometheus Up 3 weeks`** と出たら、そのコンテナは **3 週間前の設定**で動いています。さらにこの
Prometheus は `/-/reload` が塞がれています(`Lifecycle API is not enabled`)— 読み直させる方法は**作り直すことだけ**です。
症状は「指標は入るのに `slo:` の記録ルールと `site-probe` が空の結果」で、そのとき **SLO アラート · 予算アラート ·
`SiteProbeDown` · `OutboxPartitionRetentionStalled` · `ChatFanoutPublishFailed` がすべて止まった状態**です。

2026-11-19 の `64b7c7a38cb2` デプロイ後の実測(作り直した後):

| 確認 | 値 |
|---|---|
| `count(http_server_requests_seconds_bucket{le="0.3"})` | 37 — 新しいバケットが入った |
| ゲートウェイのルート指標 | `catalog-service` · `user-service-public-read` · `user-service-public` — **初めて 0 でない**(docs/91 §2-7) |
| `count by (slo) (slo:sli_error:ratio_rate1h)` | 5 つ(catalog-browse · catalog-search · gateway · order-create · site-probe) |
| `probe_success{job="site-probe"}` | 1 · 1(サイト · catalog API) |
| コンシューマー遅延 | cart · saga-projection · notification · delivery · coupon … |
| GC の種類 | **`Copy` = SerialGC**(1 コアの Pod で予想どおり — docs/91 §4-3) |
| ディスク | `/` 75%(72G/96G、25G 空き)— デプロイで約 6G 増えた |

Prometheus で: `probe_success{job="site-probe"}` が二つとも 1 · `count(http_server_requests_seconds_bucket{le="0.3"}) > 0` · `count by (routeId) (spring_cloud_gateway_requests_seconds_bucket{le="2.0"})` にルート · `count by (slo) (slo:sli_error:ratio_rate1h)` が五つ · `count by (service) (kafka_consumer_fetch_manager_records_lag_max)` · GC の種類 `count by (service, gc) (jvm_gc_pause_seconds_count)`（Copy · MarkSweepCompact なら SerialGC — 結果を docs/91 §4-3 に書く）。Grafana の `ecommerce-msa SLO` が開く（JVM · GC 行を含む）。

**画面**: 管理者でカテゴリー一つ · 商品一つを実際に登録する（以前は「追加失敗」）。ホーム · 商品詳細 · 検索 · カート · 注文を一巡。

**ディスク**（バジェット窓 30 日の判断 — docs/91 §2-4）: `df -h /` · `docker system df -v | grep -i prometheus` を docs/91 に書く。

### 9-4. Cloudflare のキャッシュ規則 — 一、二日安定を見てから（利用者の作業）

1. Caching → Cache Rules → 新しい規則: **ホスト** `www.ysyproject.com` かつ **URI パスが `/catalog-service/api/` で始まる** →「Eligible for cache」、**Edge TTL**:「Use cache-control header if present, bypass cache if not」、**Browser TTL**: オリジンに従う。
2. 確認:

```bash
U=https://www.ysyproject.com/catalog-service/api/content/home
curl -sI $U | grep -i cf-cache-status; sleep 2; curl -sI $U | grep -i cf-cache-status     # MISS → HIT
curl -sI "$U?probe=x" | grep -i cf-cache-status                                            # HIT ではない（BYPASS · DYNAMIC）
curl -sI 'https://www.ysyproject.com/catalog-service/api/stock?items=1' | grep -i cf-cache-status   # HIT ではない
```

3. 一日後: catalog の `http_server_requests` のリクエスト数が減る、`probe_success` は 1 のまま、SLO ダッシュボードの catalog のリクエストが下限（毎秒 0.03）を下回っていないか。おかしければ**規則を止める**（すぐ元どおり）— サーバー側で止めるのは `catalog.edge-cache.enabled=false`。

4. **規則の式を直すとき — 2026-11-25 の事故の順序**(docs/91 §2-9): パスの値の前に空白が一つ(`starts_with(http.request.uri.path, " /catalog-service/api/")`)入り、規則は Active なのにどのリクエストにも掛からなかった(いつも `DYNAMIC`)。直そうとして catalog が `Accept` なし · `*/*` に **CBOR** で答えることも分かり、空白をすぐ消せなかった — キャッシュキーは URL だけなので、ボット · 探針の CBOR が先にキャッシュされると 30 秒間お客様のブラウザも CBOR を受け取り最初の画面が壊れる。だから順序が決まっている:
   1. **オリジンが先** — JSON の応答だけに public を付ける catalog(`b07e60e79` 以後、本番 `60062dd5c688` から)が本番にあるかを見る。空白 · 規則はその後にだけ直す。
      ```bash
      U=https://www.ysyproject.com/catalog-service/api/content/home
      curl -s -o /dev/null -D - -H 'Accept: */*' "$U?probe=x" | grep -iE '^(content-type|cache-control)'   # cbor なら no-store であること
      curl -s -o /dev/null -D - -H 'Accept: application/json' "$U?probe=x" | grep -iE '^(content-type|cache-control)'   # json · public, s-maxage=30
      ```
   2. **式を直す** — Cache Rules のその規則 → Edit → 式のプレビュー(Expression Preview)で値の引用符の中を見る: `"/catalog-service/api/"` で **`"` のすぐ後が `/`** であること(フィールドの入力欄は前後の空白をそのまま入れる — 貼り付けだと特に)。ホストの値(`www.ysyproject.com`)も同じ方法で。保存(Deploy)。
   3. **すぐ確認** — 上の 2. の MISS → HIT の二行、そして `*/*` もキャッシュから JSON か:
      ```bash
      curl -s -o /dev/null -D - -H 'Accept: */*' "$U" | grep -iE '^(cf-cache-status|content-type)'   # HIT なら content-type は json
      ```
      まだ `DYNAMIC` なら規則が掛かっていない — 式を見直す(空白 · ホストの綴り · 規則の順序で上の別の規則が先に Bypass していないか)。`HIT` なのに cbor なら **規則をすぐ止め**、Caching → Configuration → Purge(Custom — その URL)で消してから 1. に戻る。
   4. 探針 · 在庫が HIT でないか(上の 2. の下の二行)まで見て終わり。§0 のそのデプロイ行に一行書く。

### 9-5. 終わったら

§0 の表に新しい本番バージョンを書く（適用済みに）。


## 10. 次のリリースの点検表 — 2026-11-21 以降の待ち分

> 🔴 **まず §10-0 で出発点を確定する。** この節を書いた 2026-11-23 時点で**記録が食い違っている**: 運用記録の「本番バージョン」は `d8922fc53e0c`、残りの作業の一覧 は `e6fc32f07520`(2026-11-21 07:22 UTC)、この文書の §0 にはそのデプロイ行がない。2026-11-12 の「記録になかったデプロイ」と同じ形だ — **クラスタに聞いてから始める。**

### 10-0. 出発点 — クラスタに聞く(5 分)

```bash
# ① いま本番で動いているバージョン
kubectl -n ecommerce get deploy gateway-server -o jsonpath='{.spec.template.spec.containers[0].image}'; echo
# ② スキーマ — 適用済みのマイグレーション(ops/32 がスキーマを修飾して読む)
./ops/32-db-migration.sh summary        # 9 サービス · 待ち 0
# ③ チェックアウトがそのバージョンか(ops/28 はこのツリーを読む)
git -C ~/ecommerce-msa log --oneline -1 && git -C ~/ecommerce-msa status -sb | head -2
```

- ① のタグ ≠ 運用記録の「本番バージョン」なら、**§9 とこの文書の §0 を先に直す** — その行が古いと `--rollback` の対象と GHCR の保持が一緒にずれる。
- ② で **delivery のスキーマが 5** なら信頼性 2 段目は既に本番にある(10-1 から外して確認項目へ)。**4** なら今回の**唯一のマイグレーション**だ。

### 10-1. 載るもの(運用記録基準)

| まとまり | イメージ · マニフェスト | マイグレーション | 根拠 |
|---|---|---|---|
| 相談 · チャットの 403(SockJS の許可オリジン · Redisson 3.50.0 · CORS · 進捗バー) | chat · gateway · frontend | なし | 運用記録 |
| 信頼性 1 段目 — アウトボックス遅延の指標 · 在庫 fail-open の警報 · Loki `ErrorLogSurge` | common · order **+ 観測スタック** | なし | 残りの作業の一覧 ③ · [docs/99](99-alert-thresholds.md) |
| 信頼性 2 段目 — delivery 状態のアウトボックス · 登録メールのリレー | delivery · user | **delivery V5**(10-0 ② で確認) | 残りの作業の一覧 ③ |
| 登録メールのリレー `emailVerified` の修正 | user | なし | 運用記録(11-21 のデプロイ後メール 0 件) |
| 信頼性 3 段目 — chat のトランザクション境界 · 全部既読 · パスキーのカウンタ · カート上限 | chat · notification · user · cart | なし | 残りの作業の一覧 ③ |
| 本番の常時 ERROR 2 つ — eureka の自己レプリケーション · config-server の登録 | **k8s/30 のマニフェスト** + config-server | なし | docs/99 §4 |
| Feign サーキットブレーカー 1 次 | cart · order | なし | [docs/101](101-feign-circuit-breakers.md) |
| パスワード再設定メールのアウトボックス | user | なし | 運用記録 4 段目 ⑤ |
| カートの行順(`@OrderBy`) | cart | なし | 運用記録 |
| フィルターメニューのキャッシュ · `FacetWarmer` · `HighP99Latency` の除外 | catalog **+ 観測スタック** | なし | docs/95 §5-1 |
| 公開デモアカウント 1 〜 3 段目(**本番はオフのまま**) | gateway · user · frontend · cart · notification · order · chat | なし | [docs/100](100-demo-accounts.md) |
| 5 段目 13 · 12 · 14 · 15(大量登録の耐障害性 · 受け取れない注文の警報 · PayPal の webhook · 品切れ取消) | catalog · order · delivery · notification | なし | 運用記録 |
| ハイブリッド 7 段目 — 自宅ノードに frontend | **`k8s-overlays/local`**(frontend 2) | なし | ハイブリッド構成 |

事実上**全サービスのイメージ + マニフェスト**だ。戻せないものはない(delivery V5 は追加のみ)→ **自動復帰が有効なデプロイ**。

### 10-2. デプロイ前

```bash
# ⓪ ゲート — CI が回せて対象コミットが緑か。この時間に演習の ceiling は回さない
V=$(./ops/tools/latest-green.sh); echo "$V"       # 12 桁 — これが対象(docs/72 §3 ①)
# ① Kafka — 品切れ取消の DLT トピック(5 段目 15)
./ops/02-create-topics.sh                          # delivery-resync · delivery-resync.DLT
# ② 長いトランザクション 0 · 03:00 UTC のバックアップ窓を避ける(§8-2 の 2-1)
q(){ kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -U postgres -d "$1" -tAX -c "$2"; }
for db in cartdb orderdb paydb userdb productdb coupondb deliverydb; do
  echo "$db: $(q "$db" "select count(*) from pg_stat_activity where state <> 'idle' and xact_start < now() - interval '30 seconds'")"; done
# ③ バックアップ — docs/72 §3(tmux で 1 行ずつ、V は上の ①)
# ④ リハーサル(delivery V5 が今回なら推奨)— 本番バックアップのコピーでマイグレーションを先に回してみる
```

### 10-3. デプロイと直後

```bash
git -C ~/ecommerce-msa fetch origin && git -C ~/ecommerce-msa switch --detach "$V"
./ops/28-deploy.sh local latest
# スキーマ — delivery 5(今回なら)· 残りはそのまま
for db in deliverydb userdb cartdb coupondb orderdb; do
  echo "$db: $(q "$db" 'SELECT max(version::int) FROM flyway_schema_history WHERE success')"; done
kubectl -n ecommerce get pods -o wide | grep -v Completed     # 再起動 0 · frontend が 2 つ、NODE が分かれる
kubectl -n ecommerce get endpoints frontend                   # アドレス 2 つ(7 段目)
./ops/56-dlt-replay.sh list | grep -E 'order\.DLT|payment\.DLT|delivery-resync'
```

⚠️ **観測スタックはデプロイの後に上げる** — 新しいイメージより先に規則を上げると `OutboxBacklogMetricsMissing` が鳴る(残りの作業の一覧 ③):

```bash
docker compose -f docker-compose-observability.yml -f docker-compose-observability.oci.yml \
  up -d --force-recreate prometheus loki        # /-/reload は無効(§9-3)
curl -sG localhost:9090/api/v1/query --data-urlencode 'query=count by (service) (outbox_pending_oldest_age_seconds)'
curl -s localhost:3100/prometheus/api/v1/rules | head -c 200   # グループ 3 つ
```

指標エージェントは `ops/28` がデプロイの最後に自分で再起動する(B-119 · `MetricsAgentStaleScriptTest`)— その行がなければ手で `rollout restart deploy/metrics-agent`。

### 10-4. デプロイ後の確認

| 確認 | 期待 |
|---|---|
| サイト · 7 段目 | `for i in $(seq 1 20); do curl -s -o /dev/null -w '%{http_code}\n' https://www.ysyproject.com/; done` がすべて 200 · frontend の Pod 2 つが別ノード |
| リモートノードの Pod | その Pod から `https://10.43.0.1:443/version` が **401**(docs/71-2 §3.2 の 4 段目) |
| 相談 · チャット | 1:1 相談を 1 往復 · 進捗バー — 403 が消えたか |
| 登録メール | 登録 1 回 → メール到着 · `users.outbox_event` の `registration-mail` が COMPLETED |
| アウトボックス遅延 | `outbox_pending_oldest_age_seconds` に cart · order · pay · user(· delivery) |
| eureka · config-server | eureka の 403 行 0 · レジストリに `CONFIG-SERVER` · `[eureka write]` 0 |
| フィルターメニュー | catalog のログ `필터 메뉴 미리 채우기: 카테고리 N · 늦음 0`(初回はカテゴリ数 × 約 100 秒) |
| カート | 最初の商品の数量を変えても位置がそのまま |
| 通知 | 「全部既読」の後にバッジ 0 |
| 指標 | `up{job="spring-actuator"}` が 11 |

**デモアカウントはオンにしない** — イメージだけ上げて `DEMO_ACCOUNTS_ENABLED` は false のまま(オンにするときは ConfigMap → `ops/28 --config-only --restart user-service`、docs/100)。

### 10-5. 終わったら

- この文書の **§0 の表に今回のデプロイ行** · **運用記録の「本番バージョン」**を同じ値に(10-0 の食い違いを繰り返さない)。
- 残る手作業: PayPal コンソールに webhook の URL · イベントを登録 → ConfigMap `PAYPAL_WEBHOOK_ID` → `--config-only --restart order-service`(5 段目 14)。
- 残りの作業の一覧 §1 の該当行を ✅ に。
