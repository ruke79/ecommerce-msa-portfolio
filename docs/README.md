# 📚 ecommerce-msa ドキュメント

設計判断と障害対応の記録です。**何を作ったか** よりも、**なぜそう決め、どう壊れ、どう直したか** を残します。

- ドキュメント番号は変わりません。コードのコメントが `docs/51 §4h` のように番号で参照しているためです。52 · 64 番は欠番で、67（ゲームデイ）· 78（CDC）· 97 番は分岐ブランチ（`game-day` · `cdc-standby`）にだけあります（75 JDK 21 は 2026-11-28 からデフォルトブランチにも）。
- **状態** 欄は次のように読みます。
  - ✅ **現行** — 今のコードと一致しています。
  - 🟡 **一部古い** — 骨格は合っていますが、後から変わった箇所があります。何が変わったかはドキュメント冒頭の状態表示に書いてあります。
  - 🕰️ **過去の記録** — その時点での診断や作業の記録です。現在の状態は、示された後続のドキュメントにあります。

## 初めて読むなら

| 時間 | 順序 |
|---|---|
| 5 分 | [62 技術事例集](62-engineering-casebook.md) — 重要な事例 23 個を、問題 · 対処 · 限界と参考書で |
| 15 分 | 上に加えて [00 Before/After 総合索引](00-before-after.md) → [54 改善の総まとめと実務基準](54-improvements-vs-practice.md) |
| テーマ別 | 下の表から関心のある領域を選びます |
| 運用者 | [33 デプロイ Runbook](33-deploy-runbook.md) → [36 デプロイパイプライン](36-deployment-pipeline.md) → [34 受け入れチェックリスト](34-acceptance-checklist.md) → [96 運用スクリプト — シナリオ別](96-ops-scripts-by-scenario.md) · [運用スクリプト一覧](../ops/README.md) |
| 設計から | [D-01 ユースケース](design/01-use-cases.md) → [D-02 クラス図](design/02-class-diagrams.md) → [D-03 業務プロセス](design/03-business-processes.md) → [D-04 シーケンス · 状態](design/04-sequence-and-state.md) |
| 開発者 | [61 新サービス追加チェックリスト](61-adding-a-service.md) → [17 テスト戦略](17-testing.md) → [55 無停止マイグレーション](55-zero-downtime-migrations.md) |

---

## 0. 設計仕様

ソフトウェア工学の標準成果物（ユースケース · クラス · 業務フロー · シーケンス · 状態）を **今のコードから** 読み取り、Mermaid で描きました。下の番号付きドキュメントが「なぜ · どう直したか」なら、この 4 本は「今なにがどうなっているか」です。番号は `docs/design/` の中で別に数えます。

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| D-01 | [ユースケース](design/01-use-cases.md) | アクター一覧（会員 · デモ · オペレーター · 管理者 · 決済代行会社 · 配送業者 · 時間 …）· ユースケース図 · 22 件の一覧と経路 · 主要な仕様（注文 · 決済、返金、ログイン、配送、問い合わせ、一括登録、定期ジョブ）· 画面との対応 | ✅ |
| D-02 | [クラス図](design/02-class-diagrams.md) | サービス地図（集約ルート · サービス間の id 参照）· サービスごとのエンティティ · 列挙型 · ドメインメソッド · 主要コンポーネント（テーブル水準は [69 ERD](69-erd.md)） | ✅ |
| D-03 | [業務プロセス](design/03-business-processes.md) | 注文 → 決済 → 在庫 → 配送 → 購入確定、決済手段別、在庫引当 · 欠品キャンセル、返品 · 返金、会員登録 · メール認証、ログイン · セッション失効、補償の表 | ✅ |
| D-04 | [シーケンス · 状態図](design/04-sequence-and-state.md) | 注文作成 · 決済 Saga · パスワード再設定のシーケンス、注文 · 在庫引当 · 配送の箱 · クーポン · 問い合わせ · 決済 · アウトボックス · メールの状態 | ✅ |

## 1. 概要 · 総まとめ

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 62 | [技術事例集](62-engineering-casebook.md) | 事例 23 個 — 問題 · 対処 · 限界 · 改善点、事例ごとに参考書 1 冊 | ✅ |
| 00 | [Before/After 総合索引](00-before-after.md) | 見つけた欠陥（B-1〜29 · FE · CAT …）と解決を 1 つの表に | 🟡 |
| 54 | [改善の総まとめ — 実務基準との比較](54-improvements-vs-practice.md) | 領域ごとに何が足りず今はどうか、まだ足りないもの、教訓 10 個 | 🟡 |
| 110 | [商用前チェックリスト](110-pre-launch-checklist.md) | 正式オープンを止めるものだけを規模別に(クローズドベータ · 小規模オープン · イベントのピーク) — 7 項目(実決済 · SMS · 配送 · 実際の商品 · Ampere 一台 · Redis 上限 · 検索)、(A) 実際に売る / (B) 契約さえあれば点けられる状態、契約なしで減らせる作業(法定ページ · 日本の配送業者 · 管理者の配達完了 · 実商品で一周) | 🟡 |
| 03 | [アーキテクチャと信頼性](03-architecture-and-reliability.md) | 構成図 · Saga フロー · 障害シナリオ F-1〜9 と対応 | 🟡 |
| 38 | [全体コードレビュー](38-code-review.md) | バックエンド · フロント · CDC の全数レビュー。本番で壊れていた 10 件と直す順序 | 🕰️ |
| 57 | [残りの優先事項を閉じた記録](57-remaining-priorities.md) | 例外メッセージの漏洩 · トークン寿命の単位の取り違え · 星評価の上書き · mTLS のサービス別アイデンティティ · ストアのパスワード交換(ops/59、§16 — 2026-10-25 本番適用)· セキュリティヘッダーと CSP の強制(§19)· JRE · nginx の脆弱性修正(§20 · §21)など | 🟡 |
| 01 | [改善以前の問題分析](01-branch-issues.md) | 着手前の診断 — 根拠となるファイル · 行番号付き | 🕰️ |
| 02 | [改善内容](02-improvements.md) | 01 に対する最初の修正とロードマップ | 🕰️ |

## 2. 決済 · 注文 · 在庫

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 35 | [決済の検証](35-payment-verification.md) | サーバーがブラウザの「決済した」を信じていた — 再照会 · 金額照合 · 再利用の遮断 · fail closed | 🟡 |
| 49 | [決済手段の拡張](49-payment-providers.md) | 決済ポート、Stripe · PortOne V1/V2 · 銀行振込 · バーチャル口座、通貨、返金 · 部分返金 · 返品、PortOne のイニシス日本決済(リダイレクトの戻り · 店舗情報 · `customData` — イニシスのテストサーバー接続待ちでチェックアウトから隠す、§6) | ✅ |
| 59 | [決済前の在庫予約](59-stock-reservation.md) | 最後の 1 個の二重販売 → 30 分の予約、全部か無か、残り数量の表示 | ✅ |
| 53 | [品切れと再入荷](53-restock-and-sold-out.md) | 運用者へ品切れアラート、お客様へ再入荷通知、売り越しの自動部分返金 | ✅ |
| 56 | [決済 Saga の遅延](56-saga-latency.md) | 12 秒 = 10 秒ポーラー 2 回 → コミット直後のリレー | ✅ |
| 47 | [注文作成の 400 が見えなかった件](47-order-create-failure-visibility.md) | ログのない catch、null → NPE のメッセージが画面に | 🕰️ |
| 98 | [注文 · 配送 · 返品の処理の流れ — 画面ガイド](98-order-delivery-return-screens.md) · [ページ版](98-order-delivery-return-screens.html) | 実習の画面 27 枚で流れを — カート → チェックアウト → Stripe 決済待ち(在庫 30 分)、管理者の送り状登録(テスト配送の接頭辞シナリオ)、注文者の配送キャンセル(集荷前だけ)→ 返金、発送済み注文の返品入庫と返金は別のボタン(一部返金 · 返品待ち)、その他の管理画面(在庫 · ホームセクション · バナー · お知らせ · 一斉通知 · 特集) | ✅ |

## 3. メッセージング · Saga · 整合性

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 11 | [可観測性スタックと Kafka DLQ](11-observability-and-kafka-reliability.md) | Prometheus · Grafana · Zipkin、レコード単位 DLQ の最初の適用（2026-07 の記録 — 冒頭の表に今: OTel + Jaeger · 警報 · DLQ 8 サービス · 冪等、63 · 51 · 12 · 91） | 🕰️ |
| 12 | [DLQ の展開 · コンシューマーの冪等性 · アラート](12-dlq-rollout-idempotency-alerts.md) | 在庫の二重引き当てを防ぐ冪等台帳、アラートルール、ダッシュボードのコード化 | 🕰️ |
| 21 | [水平スケーリング](21-horizontal-scaling.md) | レプリカを増やしたら Outbox の二重発行 — `SKIP LOCKED`、増やすと壊れるサービス | 🟡 |
| 48 | [ユーザーのレプリケーション](48-user-replication-debt.md) | 1 つのイベント · 3 つのコンシューマー · 3 種類の失敗 → レプリケーションの廃止 · Outbox · 突合バッチ | 🟡 |
| 37 | [トランザクション内の外部呼び出し](37-transaction-boundary-audit.md) | 12 モジュール中 9 個。Feign のタイムアウトが適用されていなかった件 | 🟡 |

## 4. データ · スキーマ · バックアップ

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 20 | [スキーマの所有権](20-schema-ownership.md) | `ddl-auto: update` → Flyway + `validate`、空 DB · レガシー DB の両方で検証 | ✅ |
| 69 | [ERD — 実際のスキーマ](69-erd.md) | 壊れた画像添付の代わりに、マイグレーションを適用した DB から自動生成(Mermaid)、サービス間の論理参照の概要、`ops/tools/gen-erd.py --check` | ✅ |
| 55 | [無停止マイグレーション](55-zero-downtime-migrations.md) | expand-contract、デプロイトレイン、自ら止まるマイグレーション | ✅ |
| 09 | [PostgreSQL パーティショニング · シャーディング](09-postgresql-partitioning-sharding.md) | Outbox の月次パーティション · 古い月の自動整理とシャーディングの段階設計（DDL 付き）— P0 · P1 完了、P2 からは 89 | 🟡 |
| 15 | [バックアップ · 災害復旧](15-backup-and-dr.md) | 等級別の RPO/RTO、PITR — `DROP TABLE` を実際に巻き戻して検証 | 🟡 |
| 22 | [アラート配信とバックアップの自動化](22-alerting-and-backup-automation.md) | 受信者がプレースホルダーでアラートがどこにも届かなかった件、バックアップ CronJob | ✅ |
| 42 | [バッチの点検](42-batch-review.md) | 冪等でないのに再実行されるインポートジョブ、スケジュールタスク 8 個のレプリカ安全性 | ✅ |

## 5. セキュリティ · 認証

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 27 | [セキュリティレビュー](27-security-review.md) | IDOR · 認証なしの書き込み · actuator の露出 · ヘッダー偽造、巻き戻して確認した回帰テスト | 🟡 |
| 30 | [git 履歴からの資格情報漏洩](30-git-history-secret-exposure.md) | 履歴を消しても解決しない理由、失効の優先順位、実測での確認 | 🟡 |
| 41 | [API セキュリティ点検](41-api-security-applied.md) | 『API Security in Action』のラボ 17 種と照合 — レートリミットキーのなりすまし · クーポン BOLA | 🟡 |
| 18 | [証明書 · キーストア](18-certificates.md) | 発行 → ストア変換 → 注入、ハードコードされたパスの削除、ゲートウェイの TLS 検証 | 🟡 |
| 46 | [多重ログイン判定](46-multiple-login-detection.md) | 名前が Redis だった HashMap — 偽陽性と偽陰性 | ✅ |
| 68 | [リフレッシュトークンのローテーション・再利用検知](68-refresh-token-rotation.md) | 更新しても古いトークンが 14 日間生きていたバグ、Lua で比較して削除、ファミリー(fam)・再利用ならファミリー切断、同時更新の猶予、ログアウト = ファミリー切断、アラート・ユーザー通知、すべての端末からログアウト、長い接続(チャット・通知)をログインに結びつける、トークンはハッシュのみ保存 | ✅ |
| 70 | [2FA 秘密の露出・決済の原子性](70-2fa-secret-and-payment-atomicity.md) | 管理者一覧が全員の TOTP 秘密を応答・平文保存 → DTO・保存時暗号化(鍵の印・起動時バックフィル)、決済とアウトボックスを 1 トランザクションに | ✅ |

## 6. デプロイ · インフラ · 運用

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 36 | [デプロイパイプライン](36-deployment-pipeline.md) | 一度ビルドしたイメージを SHA タグで、スクリプト 1 つでデプロイ、承認後の自動デプロイ | 🟡 |
| 33 | [デプロイ Runbook](33-deploy-runbook.md) | Mac · Linux · OCI Ampere 1 台に載せる手順とよく詰まる箇所、ソーシャルログインの設定 | 🟡 |
| 34 | [受け入れチェックリスト](34-acceptance-checklist.md) | デプロイしたものを人が最後まで操作してみる経路、失敗をどこで見るか | 🟡 |
| 72 | [モデルリファクタリング 2 次のデプロイ手順書](72-model-refactor-deploy-runbook.md) | 自動ロールバックが無効になるデプロイ(ROLLBACK-UNSAFE) — 事前点検クエリ・バックアップ・デプロイ中のお知らせ編集禁止・デプロイ後の確認・失敗時は前に進めて直す・次のリリースの contract | ✅ |
| 73 | [注文 ↔ 配送先の expand → contract](73-order-address-expand-contract.md) | 二重外部キーを二つのリリースで — V25(一方向・注文側のユニーク) → V26(列の削除、ROLLBACK-UNSAFE)、ローリング中の旧・新 Pod、自ら止まる時間・データガード、実 PostgreSQL のマイグレーションテスト | ✅ |
| 74 | [機能フラグ — 第 1 段階](74-feature-flags.md) | OpenFeature + ファイルプロバイダー(flagd 形式、再起動なしで反映)、search.engine を検索語の比率で切り替え、評価結果をスパン・span_metrics に、キャッシュキーにエンジン、B-76 | ✅ |
| 75 | [JDK 21 ビルド](75-jdk21.md) | ツールチェーン・CI・JRE イメージを 17 → 21、sourceCompatibility からツールチェーンへ、B-77(どこでも同じメジャー)— 2026-11-28 デフォルトブランチに第 1 段階(仮想スレッドは第 2 段階、jdk21-build は凍結) | 🟡 |
| 76 | [注文状態イベントと進行タイムライン](76-order-status-read-model.md) | CQRS を注文進行の照会へ — OrderStatusChanger(一箇所 + 同じトランザクションのアウトボックス)、order-status → saga-projection の OrderTimeline(eventId 重複排除・発生順・上限)、ゲートウェイ経由の照会は他人の注文を 404、画面の「進行の記録」、B-78 | ✅ |
| 77 | [イベントソーシング — 適用しなかった理由と設計](77-event-sourcing-decision.md) | 決定の記録 — 今は「DB が真実、イベントは通知」(CDC 側)。Kleppmann・Richardson・Vernon・Young・Fowler を根拠に、約束と代価、Order 37 フィールド・23 クラスの数字、やるなら Order 集約から PostgreSQL イベント表 + 同期プロジェクションで四リリース、見直すシグナル | ✅ |
| 79 | [運用デモ用ユーザーの大量生成](79-demo-users.md) | 実際にログインできるデモアカウントを数十万人 — `ops/48`(予約 id 範囲・`@demo.invalid`・共通の BCrypt ハッシュ・`ROLE_USER`)、同じトランザクションで user-created(クーポン・チャットの複製)、加入日は 8 日〜2 年前(再調整器を避ける)、1KB/人・10 万人 17 秒、イベント流しの時間、ログイン負荷の注意(認証ルートの制限・多重ログイン・失敗の数え方)、purge は範囲かつドメインだけ | ✅ |
| 83 | [負荷試験 — k6 シナリオ](83-load-test.md) | 画面と同じアドレス・ヘッダーで閲覧・注文(ログイン → カート → 注文 → 銀行振込 → 取消)・急増・点検 — `ops/53`。実習クラスタでだけ(本番は拒否)、到着率モデル、JSON の検査(index.html 200 を成功と見ない)、429 は別、ログインは開始前にゆっくり・アカウント一つに VU 一つ(リフレッシュのローテーション)、デモの IP 一つのバケットのため計測の間だけ流入制限を上げる(`limits`)、一緒に見るサーバー指標・結果の記録表・限界 | 🟡 |
| 85 | [まとめリリースのデプロイ・ランブック](85-release-deploy-runbook.md) | 本番 b7c5053(10-10)以降に溜まった修正を一度に — 追加だけのマイグレーション(cart · catalog · coupon · order · user)、`ops/28` が保証しない順序(coupon · cart → order)をデプロイ直後の確認で代える(アウトボックスの FAILED 行 · DLT の送り直し)、事前点検 · リハーサル · バックアップ · トピック · 身元、画面の一周、数日後の observe → enforce · 2026-10-24 `4415e498565c` デプロイ完了、続いて `6501d3fd8e60`(10-24)· `dc25b0f8a920`(10-25、§0) | ✅ |
| 86 | [自社データセンターでの運用 — ハードウェア · ネットワーク構成案](86-self-hosted-datacenter.md) | 判断資料(決定ではない)— サーバー約 12 台(k3s サーバー 3 · ワーカー 3 · データノード 3 · 観測 · バックアップ · 任意の CI)、データ層は k8s の外のベアメタル(Patroni · KRaft 3 · Mongo レプリカセット · Redis Sentinel)、Cloudflare Tunnel 維持(インバウンド 0)· VLAN 五つ · イグレス許可リスト、ハードウェアでは解けないリポジトリ側の作業 8 つと順序 · ラック配置図 · 網構成図のあるページ版 [86 HTML](86-self-hosted-datacenter.html) | ✅ |
| 87 | [AWS で数百万人規模に — 構成の想定案](87-aws-at-scale.md) · [ページ版](87-aws-at-scale.html) | 判断資料(決定ではない)— 会員 300 万 · セールのピーク毎秒 5,000 〜 10,000 を仮定、読み取りは CloudFront で終わらせる(catalog の Pod あたり ~350/秒)、EKS 3 AZ · Aurora · MSK · ElastiCache · OpenSearch(まれなフィルターの 503)、Eureka · chat の単一の解消、設計 5 つ · 月額の見当 · 順序(docs/86 §3 と共通) | ✅ |
| 88 | [フェデレーション(機能分割)の四つの欠点](88-federation-tradeoffs.md) | 分析の記録 — 大きな表には無力(productdb · まれなフィルター、対策は照会の形 — パーティショニング · レプリカではない)、アプリが DB を選ぶ(catalog の `@Primary` · 使われない metadb)、結合の代わりに呼び出し · 複製 · サガ · 読み取りモデル、接続数 140 · B-32、別セッションの分析の訂正記録 | ✅ |
| 89 | [今の構成から数百万人へ — 段階的な移行計画](89-scale-out-migration-plan.md) | 判断資料(決定ではない)— 86 · 87 の目標へ今の構成から移る順序: 0 SLO · 測定 → 1 データ層をノードの外へ(Kafka → Redis → PG → WAL)→ 2 マルチノード · Eureka 除去 · プーラー → 3 CDN · ES · 読み取りレプリカ → 4 パーティション · 在庫ホットスポット → 5 運用体制。段階ごとの入る条件 · 無停止手順 · 戻し方、新クラスターで飛ばされる `latest` コンシューマー 8 か所 · `Cache-Control` 不在 · シーケンス | ✅ |
| 91 | [SLO と容量測定 — 移行段階 0](91-slo-and-capacity.md) | docs/89 段階 0 のリポジトリ側: SLO 五つ（catalog-browse · catalog-search · order-create · ゲートウェイの全ルート gateway · 外部プローブ site-probe — 今 99.5%（検索 99%）→ 目標 99.9%）を記録ルール · 多窓のバーンレート警報に（promtool テスト）、14 日のエラーバジェットと規則（半分 · 使い切りの警報）、スループット目標（毎秒 1,000 → 5,000）、blackbox-exporter のプローブ、正確な 0.3 · 1.0 秒のバケット、なかった Kafka コンシューマー遅延の指標、階段で天井を探す `ops/53 ceiling`、Grafana の SLO ダッシュボード（slo.json）。実測 · ノード外の監視は残り | 🟡 |
| 92 | [JVM 測定シナリオ — 性能書二冊をこのシステムに](92-jvm-measurement-scenarios.md) | 計画（測定前）— Java Performance 第 2 版 · Optimizing Cloud Native Java 第 2 版の測定シナリオ 78 個をこのシステムに: ① 負荷なしで `ops/60-jvm-facts.sh`（Pod ごとに JVM が選んだ GC · ヒープ · JIT スレッド · コードキャッシュ · ForkJoin 並列度 — 1 コアなら Serial）② 負荷中に `ops/53 ceiling`（GC 列）· `ops/58`（CPU · 割り当て · ロック）· vmstat ③ 変数一つの比較（GC · ヒープ比率 · CPU 上限 · 暖機 · レプリカ · プール）、該当なし 29 個は理由とともに。実習クラスターの起こす順序 · 時計の確認、新ツールが必要な 10 行 | 🟡 |
| 96 | [運用スクリプト — シナリオ別の使い方](96-ops-scripts-by-scenario.md) | `ops/` のスクリプトを番号ではなく作業(初回構築 · デプロイ · マイグレーション · バックアップ · 秘密の交換 · 漏えい · セキュリティ境界 · 障害 · 負荷 · 実習)でまとめ、順序とコマンドを · 実習チェックリスト(まだ実クラスタで動かしていないスクリプト) · 番号 → シナリオの付録 | ✅ |
| 61 | [新サービス追加チェックリスト](61-adding-a-service.md) | 登録が必要な箇所すべてと、漏れると静かにおかしくなるもの | ✅ |
| 31 | [環境分離 · OCI Ampere · Cloudflare Tunnel](31-kustomize-oci-tunnel.md) | kustomize オーバーレイ、arm64、インバウンドポート 0、§7 ボット対策の検討事項（未適用） | 🟡 |
| 32 | [インフラの外部化](32-external-managed-infra.md) | マネージドの無料枠に出せるものと出せないもの | ✅ |
| 23 | [本番インフラの選定](23-infrastructure-decision.md) | 依存関係が実際に使う機能を根拠にした比較 | 🕰️ |
| 13 | [シークレット · DB HA · ES 検索への切り替え](13-secrets-dbha-es-search.md) | ローテーション Runbook、PostgreSQL レプリケーションの実検証 | 🟡 |
| 08 | [k3s マニフェスト](08-k3s-deployment.md) | 最初のマニフェストの記録 | 🕰️ |

## 7. 可観測性 · パフォーマンス

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 63 | [OpenTelemetry](63-opentelemetry.md) | OTel デモの構成 — OTLP · Collector · Jaeger · span_metrics · exemplar、トレースの資格情報マスク | ✅ |
| 65 | [サイズ単位の SKU](65-size-level-sku.md) | SKU を色からサイズの 1 行へ、ルールは DB 関数の 1 か所、カート → 注文 → 梱包リストへ記録、管理者登録サイズの親欠落バグ | ✅ |
| 66 | [gRPC の試行適用 — 在庫予約](66-grpc-stock-reservation.md) | order → catalog の在庫予約を gRPC で(HTTP と並べ、設定で切り替え)、mTLS 判定の再利用、期限の伝播、同等性テスト、B-73 | ✅ |
| 51 | [ロギング](51-logging.md) | 認証番号のログ漏洩、出力段階でのマスキング、JSON ログ · Loki、トレースの往復 | 🟡 |
| 99 | [警報の基準はどう決めるか](99-alert-thresholds.md) | 実務の原則（症状は呼び出し · 原因は warning、実データの分布 · 平常比 + 下限 · バックテスト · レベルの衛生）と ERROR ログ警報の実測 — 本番 Loki 7 日、候補三つのバックテスト（`and` の落とし穴 → `unless`）、基準の下に隠れた常時の ERROR（eureka の自己複製 403 · config-server のハートビート） | ✅ |
| 100 | [公開デモアカウント — 会員登録なしで試す](100-demo-accounts.md) | ログイン画面のボタン · アカウント群(Redis で順番)· ゲートウェイがデモトークンのアカウント · 資格 · レビュー · 認証 SMS の書き込みを 403、スキーマ変更なし(`sign_up_method = 'demo'`)、毎日の初期化 · 注文上限は次の段階 | 🟡 |
| 101 | [サービス間 Feign 呼び出し — サーキットブレーカーの方針](101-feign-circuit-breakers.md) | Feign 34 個の方針表、同じスレッド · 元の例外そのままのブレーカー(Spring Cloud 方式を使わない理由三つ)、第 1 次 cart→catalog · order→catalog · order→coupon、調査で分かった 500 · NPE · 使われないメソッド | 🟡 |
| 103 | [AI 検索の導入計画](103-ai-search-plan.md) | 測定（検索ログ · ゴールデンクエリ集 · 0 件率）から → LLM のクエリ理解（検索語 → フィルター、structured outputs · 許可リストの検証 · 1.5 秒 · サーキットブレーカー · 結果キャッシュ） → ハイブリッド（pgvector · RRF） → 再ランキング → 対話型; 段階ごとにフラグでオフにすれば今の検索のまま、決めること五つ | ✅ |
| 104 | [Spring Boot 4 へのバージョンアップ計画](104-spring-boot-4-upgrade-plan.md) | 3.5 の無償サポート終了(原文の確認が必要)→ バージョンアップを GC チューニングの前に: 前提の確認表 · 壊れそうな所(Framework 7 · Jackson 3 76 ファイル · Spring Cloud · Hibernate · テストツール · Gradle 9)· 順序(ブランチ → コンテナ → 実習に丸ごと → 本番)· 戻し方(キャッシュ · メッセージの直列化)· 決めること四つ | 🟡 |
| 105 | [検索語のオートコンプリート — ecommerce-msa に載せる道筋](105-autocomplete.md) | AI 検索(103)より先に — 0 件率を構造的になくし検索ログを溜める; 新サービス一つ + 集計 CronJob、コールドスタート辞書 → `search-performed` ログ、⚠️ Redis の追い出し方針(セッションを押し出しうる) · 日本語の読み(IME) · 前段キャッシュが最大のレバー; **§13 ES ベース**(completion suggester · `kuromoji_readingform` · データノード 2 OCPU·12GB) — ES を基本エンジンにすれば Trie · Redis 世代は消える; **§14 二つのエンジンの比較**(同じ入力 · 同じ入口 · フラグ、Trie はデータノードの専用 Redis — 品質 · 障害 · 運用の手間で決め、負けた方を消す) | 🟡 |
| 106 | [本番の毎日の自動トラフィック試験 — 計画](106-daily-prod-traffic-test.md) | 客が少なく指標が溜まらない — クラスタ内の k6 Job(`ops/53 PROD_READONLY` · `k6-job.sh`)で毎日 20:00 UTC に読み取りだけ毎秒 20 · 10 分(ホーム · 一覧 · フィルター · 検索 · 詳細 · 自動補完)、開始前の点検五つ(デプロイ · アラート · 客 · 連続停止 · バックアップの窓)· `abortOnFail` · 遅延アラートだけサイレンス、結果は textfile → `DailyLoadRegression` · `DailyLoadMissing`; Actions の予約 · クラスタの CronJob は使わない(本番の資格情報 · RBAC)。2026-11-29 段階 1 実装 — `ops/70-daily-load.sh` · `ops/53 daily` · アラートグループ `daily-load`(§8)、本番適用は段階 2 から | 🟡 |
| 111 | [検索の測定 · 本番確認クエリ集](111-search-measurement-queries.md) | 検索が遅い · 503 のとき — キャッシュ三つの区別(前段 · Redis 検索 · バッファ)、本番デプロイ後の確認(マイグレーション · お客様と同じ要求 · 性別の正確さ · タイムアウトの形を PostgreSQL ログで)、名前検索 EXPLAIN 一括スクリプト、アプリと同じ計画スイッチで EXPLAIN、プランナー推定の落とし穴二つ | ✅ |
| 112 | [Elasticsearch 商品検索の設計](112-es-product-search-design.md) | PostgreSQL 検索の残る限界(メニュー件数 · 並べ替え · 名前検索の質 · フィルターキー埋めの WAL)を ES で — ドキュメントのマッピング(nested SKU 行 · keyword 完全一致 · カード)、disjunctive faceting(集計 + post_filter)、並べ替え · search_after、アウトボックスのキュー · 突き合わせ · 世代再索引、PostgreSQL フォールバック、本番の場所 · 段階 · 成功の基準 | ✅ |
| 113 | [サービスメッシュの実習比較 — 計画](113-service-mesh-trial-plan.md) | 本番にはメッシュがない — mTLS · 身元 · リトライ · ポリシーをアプリと Kubernetes で作ってある。実習で Linkerd をアプリ TLS のまま載せて費用（遅延 · CPU · メモリ）を測り、一組でアプリ TLS をメッシュに渡せるか試す · 落とし穴（アプリ TLS は不透明 · TCP インフラ · 管理ポート · 出口ポリシー · Ampere の CPU 枠）· 成功 · 中止の基準 | ✅ |
| 114 | [PostgreSQL のプライマリをアプリのノードから切り離す — 計画](114-db-node-separation-plan.md) | プライマリがアプリ 13 個 · Kafka · 観測スタックと Ampere 一つのノードで CPU · ディスク · メモリを分け合う — HPA 3 回目でディスク · DB の CPU を一緒に測り(判定表)、やるなら新しい DB ノード(推奨 B — ブロックボリューム · スタンバイはデータノードのまま)、計画されたプライマリの交代手順 · 戻し · PITR の再起動を同じ窓に · 実習リハーサル、PG ベースライン v2 の前に |
| 116 | [common の分割計画 — インフラ · EC 契約](116-common-split-plan.md) | EC の外で再利用するために最初に — パッケージ名はそのままファイルだけ新モジュール `ec-contracts` へ(import · シリアライズの形 · デプロイ順そのまま)、実際の結合は dto · message · 状態定数 · Avro マッピング · gRPC · 割引 · パーティショナーの接頭辞、ガード `CommonInfraPurityTest` | 📝 |
| 117 | [この基盤を EC の外へ — SNS の構成案(+ ストリーミングのメモ)](117-platform-reuse-sns.md) | そのまま使うもの · パターンのみ · ないもの; SNS のサービス構成(graph · post · media · feed · interaction · moderation)、フィードは書き込み時の展開 + 有名人は読み出し時の合成、カウンター、規模の段階 · SLO、ストリーミング(トランスコード · HLS · ライブ · 転送コスト) | 📝 |
| 118 | [合成リクエストを SLI から外す + 代わりのプローブ(search-canary)](118-synthetic-traffic-separation.md) | catalog-search の 7 日のリクエストの 99.7% が試験だった — `X-Synthetic` の印一つ · 指標タグ `traffic` · 検索カナリアの SLO で予算の警報を生かし · 503 の過少集計(新しい系列の最初の値)を直す、五段階 | 📝 |
| 119 | [共用 Redis の冗長化 — Sentinel 設計](119-redis-sentinel-design.md) | 主一つ + レプリカ一つ(データノード)+ Sentinel 三つ(Ampere 二つ · データノード一つ)— 失ってよいデータの表 · 手作りの接続ファクトリ三つ · 古い Redis をレプリカに降ろす切り替え順 · 分断の判断 · game-day 30 秒 | 📝 |
| 120 | [コンシステントハッシュ — Redis キャッシュ層の水平拡張の実装計画](120-consistent-hashing-plan.md) | Redis を状態層(ロック · Lua · pub/sub — Sentinel 一つのまま)とキャッシュ層(Spring Cache · カート — 独立 Redis N 台)に分け、キャッシュ層をランデブーハッシュでキー単位に分割 · 増やすとき 1/(N+1) だけ移動 · 二つのリングの期間で古い値を防ぐ · ガード B-124 · C0 〜 C4 の段階 · リクエストルーティングのハッシュは二番目 | 📝 |
| 121 | [新しい状態ノード — キャッシュ · Redis · Kafka · DB の配置案](121-node-placement-plan.md) | 常時ノード三つ → 四つ: 新しい A1 状態ノード(アプリなし)に Redis レプリカ · Sentinel 一つ · キャッシュの二つ目のシャード · Kafka ブローカー一つ — Sentinel の過半数は Ampere、Kafka KRaft 三つ、DB ノードには足さない、アプリノードはそのまま(HPA 実験のときだけ)。順序は docs/93 §0-6 に挟む |
| 107 | [HPA 実験 — アプリノードを点けている間だけ全サービス HPA](107-hpa-trial-app-node.md) | Ampere は CPU requests がほぼ満杯 — 最小 2 は +約 2.5 CPU なので新しいアプリノード(A1 4 OCPU / 24GB、停止中は OCPU · メモリの請求なし)を実験の時だけ点ける; `ops/68 up`(点検 · 印 · k8s/70) · `down`(cordon → HPA 削除 → アプリノードの Pod から減らす → 再配置 → drain → PDB 削除)、実験中の `ops/28` は replicas を今の値に固定; k8s/70 に behavior · chat PDB の重複削除 | 🟡 |
| 108 | [配送トラフィック試験 — 計画](108-delivery-traffic-test.md) | 決済後の経路(決済完了 → 配送作成 → 送り状 · シミュレーション配送業者 → 状態イベント → 注文状態)は負荷を受けたことがない — 実習だけ、振込 + 管理者の入金確認で PAID · `SIM-` 送り状、段階 4 つ(煙 · 定常 · 集中 · 溜まったポーリング — ポーラーの束 20 · 60 秒が最初の限界と見る) · 停止 4 つ · 実装項目(`ops/53 delivery` · k6 `delivery.js` · 後片付け) | 🟡 |
| 109 | [実決済トラフィック試験 — 計画](109-real-payment-traffic-test.md) | 決済の防御(冪等キー · `Payment-Attempt` · 照合 · アラート)を実際の決済会社と同時に回したことがない — 3 層: ① 実習でサーバーだけを攻める(Webhook 署名の模倣) ② sandbox で端から端まで(ブラウザ自動化、同時 1 〜 3 · 返金含む) ③ 本番 live 数件 + 即時返金(人)。live の負荷はかけない | 🟡 |
| 16 | [Saga E2E · 可観測性の実地検証](16-saga-e2e-and-observability-verification.md) | 実際のインフラで検証 — チャットの保存と ES 検索は一度も動作したことがなかった | 🕰️ |
| 19 | [ローカルでのパフォーマンスチューニング](19-local-performance-tuning.md) | N+1 · コネクションプール総和の超過を実測、構造的な事実はビルドで固定 | 🟡 |

## 8. 機能設計

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 25 | [配送サービスの設計](25-delivery-service-design.md) | 分割 · 国際配送、配送業者アダプター、状態別のポーリング | 🟡 |
| 58 | [カスタマーサポートチャット](58-customer-support-chat.md) | ロール 1 つで相談員に、相談スレッド、サーバーが強制する権限、1対1画面 · 問い合わせ種別 · 満足度 · 内部メモ · 返却 | ✅ |
| 29 | [トランザクションメール](29-transactional-email.md) | 送信パイプラインを notification-service へ、確認リンクは資格情報 | 🟡 |
| 24 | [SMS 通知 · 2 段階認証](24-sms-notifications.md) | 韓国 · 日本の番号、重複送信の三重防御、認証番号の濫用防止、SMS 2 段階認証（§10）· 残り総まとめ（§9） | 🟡 |
| 44 | [お知らせ · 通知 · イベント](44-notice-notification-event-gap.md) | すでにあるものと実際に欠けているもの | 🟡 |
| 39 | [商品登録の手順](39-product-registration.md) | 最初の画面に商品が表示されるまで | ✅ |
| 45 | [多言語対応（日本語）](45-internationalization.md) | 依存関係のない i18n、第 1 次の範囲 | 🟡 |
| 60 | [多言語対応の全数調査](60-i18n-audit.md) | 画面の文言 1,091 箇所 · サーバーの文言 約 290 個、ガードテスト、日本語入力の全角 · 半角 — 検索 · 識別用の値だけ NFKC(§14) | ✅ |

## 9. 検索

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 50 | [`/browse` の精密分析](50-browse-analysis.md) | 「該当なし」が「制限なし」にひっくり返っていたフィルター、レコメンド · セマンティック検索の順序 | ✅ |
| 06 | [catalog 検索の問題分析](06-catalog-search-issues.md) | ES を使っていなかった検索、キャッシュ無効化 | 🕰️ |
| 07 | [catalog 検索の改善](07-catalog-search-improvements.md) | 06 に対する修正と ES への切り替え設計 | 🕰️ |

## 10. フロントエンド

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 40 | [フロントエンドの欠陥リスト](40-frontend-bug-list.md) | ユーザーへの影響基準で P0〜P2 の 20 件と修正記録 | 🕰️ |
| 26 | [フロントエンドの全面レビュー](26-frontend-review-and-refactor.md) | 欠陥 24 件 — PayPal の二重キャプチャ、`querykey` のタイプミス | 🕰️ |
| 43 | [データロード戦略](43-loading-strategy-review.md) | loader · React Query · useEffect を 1 つの基準で | 🕰️ |
| 28 | [フロントエンドテストの導入](28-frontend-test-suite.md) | 導入直後に捕まったバグ 2 件 | 🕰️ |
| 04 | [フロントエンドの問題分析](04-frontend-issues.md) | トークンの保存 · リフレッシュキュー · ログ漏洩 | 🕰️ |
| 05 | [フロントエンドの改善](05-frontend-improvements.md) | 04 に対する修正 | 🕰️ |

## 11. テスト

| # | ドキュメント | 内容 | 状態 |
|---|---|---|---|
| 17 | [テスト戦略](17-testing.md) | 単体と Testcontainers の分離、設定のガードレール | 🟡 |
| 14 | [実際の起動テスト](14-boot-test-findings.md) | 新しいクローンで 0/8 起動 — 起動不能な欠陥の発見と修正 | 🕰️ |
| 10 | [品質のハードニング](10-quality-hardening.md) | 主要経路のテスト · OpenAPI · HPA/PDB | 🕰️ |

---

その他のドキュメント: [運用スクリプト](../ops/README.md) · [k8s マニフェスト](../k8s/README.md) · [フロントエンド](../frontend/README.md)
