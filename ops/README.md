# 運用アクションスクリプト

> やりたい作業から探すなら → [docs/96 運用スクリプト — シナリオ別の使い方](../docs/96-ops-scripts-by-scenario.md)。この README は番号順の一覧です。

先の改善作業（[docs/](../docs/README.md) 01〜13）がリポジトリの中では完結できなかった
**運用インフラの対応**を、実行可能なスクリプトにしたものである。各スクリプトは:
- `set -euo pipefail` + 必須変数の検証 + 破壊的な操作には確認プロンプト
- `DRY_RUN=1` で、実際には実行せずに行うコマンドを事前に確認できる（01〜04）
- 実行後に **自己検証**まで行う（例: 新しいパスワードでのログイン、レプリケーションの往復確認）

## 実行順序

| # | スクリプト | 対応 | 緊急度 |
|---|---|---|---|
| ① | `01-rotate-db-password.sh` | **DB パスワードのローテーション** — git 履歴に露出したパスワードの無効化 + 伝播のチェックリスト | 🔴 即時 |
| ② | `02-create-dlt-topics.sh` | **DLT トピック 9 種 + コンパクション状態トピック `order-saga-state` の事前作成** — 実行場所を自分で探す（kubectl → docker → ローカルの PATH）。コマンド名も `kafka-topics`（Confluent）・`kafka-topics.sh`（Apache）の両方を試す。以前は k8s ではまったく動作しなかった（docs/33 を書いていて発見）。状態トピックは **すでにあれば `cleanup.policy` を読み、delete なら直す** — アプリが先に起動するとブローカーが delete で自動作成してしまい、`--if-not-exists` はそれを成功として通してしまう（docs/38 §1.17）。`--check` で診断のみ、`FIX_CONFIGS=0` で警告のみ | 🟠 デプロイ直後 3 台(`KUBE_WORKLOAD` が kafka-ha)を指せば既定 RF 3 · `min.insync.replicas=2`、既存トピックの RF 不足は知らせるだけ(docs/126 §4-1 ③) |
| ③ | `03-enable-es-search.sh` | 再インデックス → alias/ドキュメント数/nori の検証 → `SEARCH_ENGINE=es` への切り替え（k8s の自動パッチオプション） | 🟡 任意 |
| ④ | `04-deploy-postgres-ha.sh` | プライマリ-レプリカの起動 + DB 8 種の作成 + **レプリケーションの往復検証** | 🟠 推奨 |
| — | `promote-replica.sh` | 障害時のレプリカ昇格（CONFIRM=yes 必須、後続のチェックリストを出力） | 障害時 |
| ⑤ | `05-check-observability.sh` | Prometheus のターゲット/アラートルール/Grafana/OTel Collector · Jaeger のヘルス、トレースパイプラインの数値、Pod → ノード :4318 の到達を一括点検 | スタック起動後 |
| ⑥ | `06-smoke-test.sh` | **デプロイ直後のスモークテスト** — サービスの起動・ゲートウェイ・レートリミッターの 429・ディスカバリー・DLT・コア経路。失敗時は exit 1（CI のゲートにできる） | 毎デプロイ後 |
| ⑦ | `07-issue-certificates.sh` | **証明書の発行 + 注入** — ローカル CA または Let's Encrypt（無料）→ PKCS12/JKS ストア → `certs.env` + k8s Secret。自己検証 6 種 | 🔴 初回 1 回・更新時 |
| ⑧ | `08-backup-postgres.sh` | **PostgreSQL のバックアップ** — PITR の準備状態の点検・設定、base backup、整合性の確認、保持期間の整理、バックアップ指標の公開 | 🔴 毎日（cron） |
| ⑨ | `09-restore-drill.sh` | **PITR 復元訓練** — `DROP TABLE` の事故を起こし、ポイントインタイムリカバリで戻した後、行数・合計・スキーマを照合。RTO を実測。失敗時は exit 1 | 🟠 週 1 回（CI のスケジュール） |
| ⑩ | `10-backup-mongo.sh` | **MongoDB のバックアップ** — mongodump + gzip の整合性 + **空のインスタンスに実際に復元してドキュメント数を照合** | 🟠 毎日（cron） |
| ⑪ | `11-check-db-exposure.sh` | **DB ポートの外部露出の点検** — git 履歴で公開されていたホストのストレージポート 7 種が、公衆網から閉じているか。**必ずインフラの外から実行** | 🔴 即時・ファイアウォール変更後 |
| ⑫ | `12-staging-rehearsal.sh` | **ステージングでのデプロイリハーサル** — インフラ 5 種 + 全サービス 9 種を実際の証明書で同時に起動 → Eureka 登録 → DLT 作成（②）→ スモーク（⑥）まで一度に | 🟠 デプロイ前 |
| ⑬ | `13-k3s-deploy.sh` | **k3s 実クラスターでのデプロイ検証** — イメージのビルド→インポート→インフラ（90-dev-infra）→サービス 9 種→DLT→スモーク。マニフェストが本物のクラスターで動くかを確認 | 🟠 デプロイ前 |
| ⑭ | `14-load-test.sh` | **ローカルの負荷ハーネス** — 同時実行数のスイープ、レスポンスコードの分布・p50/p95/p99。絶対的な数値ではなく **エラーの変曲点**を探すツール（docs/19） | 🟡 チューニング時 |
| ⑮ | `15-schema-baseline-rehearsal.sh` | **`ddl-auto` を切る前のリハーサル** — 既存の DB にベースラインを適用してみて、Hibernate の `validate` と同じ判定を事前に下す。失敗時は exit 1（docs/20 §5） | 🔴 **validate のデプロイ前に必須** |
| ⑰ | `17-configure-alert-receivers.sh` | **アラート受信チャネルの設定 + 到達の証明** — Webhook の URL をコミットされないファイルに、severity によるルーティング、テストアラートを実際に発して **配信成功まで**確認（受理された ≠ 配信された）。失敗時は exit 1 | 🔴 **アラートが必要なら必須** |
| ⑱ | `18-test-nginx-sse.sh` | **nginx を通る SSE が本当に流れるか** — 1 秒間隔のイベントの**到着時刻**を測る(バッファリングは内容だけを見るテストでは捕まらない) | 🟢 nginx 設定を変えるとき |
| ⑲ | `19-build-images.sh` | **デプロイ用イメージのビルド** — アーキテクチャ(amd64 · arm64)を選んでレジストリへ push(ops/13 はローカル単一ノードの検証用、こちらはデプロイ用) | 🟠 デプロイ前 |
| ⑳ | `20-scan-history-secrets.sh` | **git 履歴の資格情報検査** — 作業ツリーではなく **履歴全体**を走査する。値は絶対に出力しない。`--head` はコミット前の素早い点検用、**`--remote` は GitHub の `refs/pull/*` まで**検査する（整理後は必須 — ブランチだけを見ると偽の通過が出る） | 🔴 即時・コミット前・整理後 |
| ㉑ | `21-purge-history-secrets.sh` | **git 履歴の整理** — 新しいミラークローンで値をパターン置換し、⑳ で再検査。**プッシュはしない**（force-push は人が行う）。⚠️ これは後片付けにすぎず、漏洩は **失効・再発行**でしか解決しない（docs/30） | 🟠 **失効完了後のみ** |
| ㉒ | `22-bfg-purge-history.sh` | **git 履歴のファイル削除（BFG）** — シークレットの入ったファイルを履歴から丸ごと消し、残った値は置換。BFG は **パスではなくファイル名**でマッチし、**HEAD を保護**する — どちらも知らないと消えない。HEAD の整合性チェックを内蔵 | 🟠 **失効完了後のみ** |
| ㉓ | `23-oci-ampere-bootstrap.sh` | **OCI Ampere（arm64）の k3s ブートストラップ** — OCI のイメージにあらかじめ入っている遮断ルールがポッドネットワークを塞ぐ問題に対処（ルールは消さず、ポッドの CIDR だけを許可）。**Ubuntu（iptables）と RHEL 系（firewalld + SELinux）の両方**を扱う — Oracle Linux は enforcing なので無効化せず、`container-selinux`・`k3s-selinux` のポリシーを入れ、インストール後に実際に入ったかを確認する。ES 用の `vm.max_map_count`、servicelb の無効化。`--check` で診断のみ | 🟠 インスタンスの初回 1 回 |
| ㉔ | `24-cloudflare-tunnel.sh` | **Cloudflare Tunnel の接続** — トンネルの作成・DNS ルート・資格情報 Secret の注入。**インバウンドポートを 1 つも開けずに**外部公開し、TLS は Cloudflare が終端（ACM・cert-manager 不要）。**`--preflight`** はトンネルを作る前に引っかかる点を確認する — 特に **ネームサーバーが実際に Cloudflare を指しているか**（登録だけでは足りず、伝播に最大 1 日かかる）。ダッシュボードの設定は読めないので、通過したとは言わずにリストとしてだけ提示する（docs/33 §9） | 🟠 外部公開時 |
| ㉕ | `25-provision-external-postgres.sh` | **マネージド PostgreSQL の準備** — プロビジョニングの **前に** SKIP LOCKED・jsonb・IDENTITY・宣言的パーティショニングを実際に実行してみる（HeatWave は MySQL、Autonomous は Oracle なのでここで引っかかる）。通過すればロール 1 + データベース 10 個を冪等に作成。`--check` で診断のみ（docs/32） | 🟠 インフラ外部化時 |
| ㉖ | `26-oci-launch-retry.sh` | **OCI Ampere A1 インスタンスの再試行による起動** — 東京・ソウルでは `Out of host capacity` でほぼ常に弾かれる。容量はイメージ・リージョンの選択とは無関係なので、再試行が唯一の解決策である。**再試行すべき失敗としてはいけない失敗を分ける**（容量不足は継続、LimitExceeded・認証エラーは即中断）。AD が複数あれば巡回（単一 AD のリージョンでは無意味だと警告）+ 429 のバックオフ。`--list-ads/images/subnets` で OCID を照会。**`--check-network`** は SSH が入れる経路かどうかを起動の **前に**確認する（パブリックサブネット・IGW ルート・22 番の許可）— 22 番はデフォルトのセキュリティリストにすでにあるので、たいていの問題はサブネットかルートである。おまけとして、22 番以外にインターネットに開いたルールを探して警告する（docs/33 §4） | 🟠 インスタンス作成時 |
| ㉗ | `27-check-secret-drift.sh` | **資格情報がまだ通用するかの確認** — Secret の値とマネージド DB が別々に変わって食い違っても、**誰も教えてくれない。** すでに起動しているポッドは起動時点の値を持ったまま動き続けるのですべて青信号で、次のロールアウトで一斉に落ちる。値を比較せず、**クラスターの中で実際にログインしてみる**（パスワードがローカルに出てこず、サービスが受け取る値とまったく同じ値を試す）。PostgreSQL 28P01・Redis WRONGPASS・Mongo の認証・`20-secret.yaml` ↔ クラスターの不一致を区別する。`--only postgres\|redis\|mongo\|file`（docs/33 §10） | 🔴 デプロイ前に毎回 |
| ㉘ | `28-deploy.sh` | **デプロイ — すべての環境に同じ手順で。** 環境は引数である（`28-deploy.sh prod <버전>`）。レジストリにそのバージョンが **実際にあるかを先に確認**し（存在しないタグで apply すると、古いポッドが終了し始めてから ImagePullBackOff で気づくことになる）、コミットされたオーバーレイには触れずに `.deploy/` の一時オーバーレイにタグを注入し、user-service→gateway-server の順序を **コードで**守り、`ops/06` のスモークを **ゲート**にする。失敗すると直前の成功バージョンに自動で戻る — **ロールバック専用の経路はない**（普段使うデプロイ関数を古いバージョンでもう一度呼ぶだけなので、毎回のデプロイがそのままロールバック経路のテストになる）。`--dry-run`・`--rollback`・`--report`（サイクルタイム）（docs/36） | 🔴 デプロイのたびに |
| ㉙ | `29-enable-pitr-in-cluster.sh` | **クラスター内の PostgreSQL を PITR 可能にする。** `ops/08` はサーバーと同じマシンで動くことを前提に書かれているため、ポッド内のアーカイブディレクトリと `pg_hba.conf` の replication エントリーを作れない（前者はサーバーが実行するパスだから、後者はファイルなので ALTER SYSTEM の範囲外だから）。その 2 つだけを `kubectl exec` で埋める — バックアップ自体は引き続き `ops/08` が行う。デフォルトは **点検のみ**で何も変更しない; `ACTION=setup` はポッドを再起動するので確認を取る。**`ACTION=cronjobs` — バックアップ CronJob(k8s/85)の適用 + postgres-backup・restore-drill の有効化**: マニフェストが両者を `suspend: true` で持つので、そのまま `kubectl apply` すると再び止まる — k8s/85 は常にこれで適用する(リモート replication の項目がなければ何も変えない) | 🟡 バックアップを有効にする前に 1 回・k8s/85 を適用するたび |
| ㉚ | `30-admin-account.sh` | **最初の管理者のブートストラップ・パスワード再設定・アカウントの有効化。** `AdminController` が丸ごと `hasRole('ROLE_ADMIN')` なので、管理者が 0 人だと API で管理者を作れず、登録フォームでの role 注入はセキュリティ修正で塞がれた。実務でもこの循環は UI ではなくデプロイ経路で断ち切る（Grafana の `GF_SECURITY_ADMIN_PASSWORD`、Django の `createsuperuser`）— **公開 URL に管理者登録画面を置かないこと**が核心である。パスワードは argv ではなく対話形式で受け取り（履歴・`ps` への露出なし）、ハッシュはアプリと **同じ** BCrypt（strength 10）で作る。`status`・`promote`・`password`・`enable` | 🟡 環境を新たに立てるとき |
| ㉛ | `31-deploy-one.sh` | **サービスを 1 つだけビルドしてその場に載せる — 開発ループ用。** ops/28 の代替では **ない**: ジャーナルに残らず、スモークを通らず、クラスターが複数バージョンの混在した状態になる（このリポジトリではその答えがあいまいになってデプロイが 7 時間止まったことがある — docs/39 §7）。直して確認することを繰り返す間だけ使い、原因を突き止めたら `ops/28` で 1 つのバージョンに収束させる（終了時にそのコマンドを出力する）。レジストリ・コンテナ名を **今動いているイメージから**読むので、オーバーレイを解釈し直さない。同じタグだとノードがキャッシュを使うので拒否する。`--dry-run` | 🟢 開発中のみ |
| ㉜ | `32-db-migration.sh` | **DB マイグレーションの状態照会・復旧。** マイグレーションツール（Flyway）はすでに 9 つのサービスすべてにある — なかったのは、それを **本番で扱う方法**である。`summary`（適用済み/待機/失敗）・`info <서비스>`（履歴）・`pending`（**デプロイが DB を何に変えるのか** — デプロイ前に）・`drift`（適用済みのファイルを誰かが直したか — 直していれば次の起動で checksum mismatch で落ちる）・`repair`（失敗した行を削除）。Flyway CLI を新たに導入せず、`flyway_schema_history` で判定する。⚠️ `ops/28 --rollback` は **スキーマを戻さない** — マイグレーションは expand-contract で書くこと | 🟢 デプロイ前後 |
| ㉝ | `33-deploy-some.sh` | **複数のサービスを 1 つのタグでビルドして順に載せる — 開発ループ用。** ops/31 の複数サービス版で、同じ理由で ops/28 の代替では **ない**（ジャーナル・スモークなし、バージョンが混在する — 終了時に収束コマンドを出力）。ビルドは ops/19 で 1 回（`--only "a b c"`）。載せる順序は決まっている（基盤 → バックエンド → user-service → ゲートウェイ → フロント）。デフォルトは **1 つずつ載せ、失敗したらそこで止まり**、すでに載せたものを戻すコマンドを逆順に出力する — `--rollback-on-failure` なら自分で戻す、`--parallel` は一度に変えて待つ。user-service ↔ gateway-server は対なので、片方だけを指定するともう片方を加える（`--allow-split`）。`--changed <git ref>` はそれ以降に変わったモジュールで対象を選ぶ（common・ルートの gradle・ランタイムの Dockerfile なら Java サービスすべて）。同じタグなら拒否、`--dry-run` | 🟢 開発中のみ |
| ㉞ | `34-verify-leaked-passwords.sh` | **履歴に残ったパスワードが今も通るか** — クラスターの Secret · ローカルのファイルと照合し、DB · Redis に実際にログインしてみる。**値は出力しない**(A · B · C の名前だけ) | 🔴 履歴露出の後 |
| ㉟ | `35-network-policy.sh` | **NetworkPolicy を叩きながら適用** — `check` · `apply`(許可すべき流れが止まれば戻す) · `remove`、出ていく接続 `egress-apply` · `egress-remove`(k8s/95 · 97、docs/57 §11 · §23 · §26) | 🟠 ポリシーを変えるとき |
| ㊱ | `36-rotate-redis-password.sh` | **Redis のパスワードを DB パスワードと分離 · 交換** — 新しい値を足してからサービスを順に再起動、Redis の再起動時だけ数秒切れる。値は出力しない | 🟠 分離 · 交換時 |
| ㊲ | `37-check-mtls.sh` | **サービス間 mTLS の判定が生きているか** — 証明書なしで 403 · ありで 200 を照合、observe · ルール違反 · 身元ヘッダーの警告数(enforce に上げる前に 0、docs/57 §16) | 🟠 enforce 前 · デプロイ後 |
| ㊳ | `38-issue-service-identities.sh` | **サービスごとの身元証明書(CN=サービス名)** を発行 → Secret `tls-id-<サービス>` — 経路ごとの許可リスト(INTERNAL_AUTH_PATH_RULES)の前提(docs/57 §16) | 🟠 新サービス · 更新 |
| ㊴ | `39-cert-manager.sh` | **身元証明書の発行 · 更新を cert-manager に** — 90 日の証明書を期限 30 日前に新しく、Reloader がそのサービスだけ再起動(`install` · `ca` · `apply` · `check`、docs/57 §18) | 🟢 一度 |
| ㊵ | `40-deploy-runner.sh` | **本番ノードにデプロイ用のセルフホストランナー** — 出ていく接続だけを使い、運用者と同じユーザーで動くので手デプロイと履歴が同じ(docs/36 §6) | 🟢 一度 |
| ㊶ | `41-show-trace.sh` | **トレース1つをターミナルにツリーで描く** — 最新 · `--longest`（Saga）· `--errors` · ログの traceId。スパン間の隙間がアウトボックス · Kafka をまたいだ時間 (docs/63) | 調査時 |
| ㊷ | `42-repair-orphan-sizes.sh` | **親なしで保存されたサイズの復旧**（管理者登録バグ、docs/65 §5）— `status` · `preview`（作成時刻でペアを推定 · 確信度 HIGH/CHECK/NONE、変更しない）· `apply <size_id>:<スタイル id>`（確認したペアのみ、1 トランザクション、1 つでも誤りがあれば全部戻す） | デプロイ後に一度 |
| ㊹ | `44-bulk-catalog.sh` | **負荷テスト用の商品の大量登録 · 削除** — 生成器を運用ノードで安全に: ディスク · バックアップ時間帯の点検、DB を一時的に port-forward、パスワードは Secret から環境変数でのみ渡す、途切れたら続きから、終わったらカタログのキャッシュを消す。`estimate` · `load` · `status` · `purge` · `flush-cache`(docs/19 §5.1) | 🟡 負荷テスト時 |
| ㊻ | `46-rotate-jwt-key.sh` | **JWT 署名鍵の無停止交換** — `add`(新しい鍵をリングに入れ 3 サービスを再起動、署名はそのまま) → `activate`(3 サービスの全 Pod が今の Secret で起動しているときだけ署名鍵を切り替え) → `retire`(切り替え後 30 日経過後、漏えい時は `--force`)。値は画面 · 引数 · ログに残さない(stdin · 環境変数)、ローカルの `20-secret.yaml` も同じ値に。`status` で既知の鍵 · 署名鍵 · 引退までの残り日数。docs/68 §17 | 🟠 鍵交換 · 漏えい疑い時 |
| ㊽ | `48-bulk-users.sh` | **運用デモ用ユーザーの大量生成 · 確認 · 削除** — 実際にログインできるアカウント(予約 id 範囲・`@demo.invalid`・共通の BCrypt 10 ハッシュ・`ROLE_USER`)+ 配送先 + 同じトランザクションの user-created。`estimate` · `load`(続きから)· `status`(クーポン・チャットの複製まで)· `retry-failed` · `login-check`(標本、毎秒 1 回)· `purge`(範囲かつドメインだけ、外部キーを辿って痕跡まで)。パスワードは 0600 のファイル(リポジトリの外)・stdin のみ。docs/79 | 🟡 デモ・負荷テスト時 |
| (53) | `53-load-k6.sh` | **k6 負荷シナリオ** — `paymock on [slow]|off` · `payment` · `payment-report`(カード決済の負荷 — 実習の order-service の Stripe アドレスを PG モック `ops/pg-mock` に、復帰 · Webhook(署名) · 同時 · 二回 · 別ウィンドウ · 誤署名、PAID 二回なら終了 1 — docs/109 §6)・`carriermock on [slow]|off`(宅配会社モック — 実習の delivery の 17TRACK アドレスを `ops/carrier-mock` に、`CARRIER=YAMATO` で delivery の送り状が 17TRACK アダプタを通る — docs/108 §8-3)・`delivery` · `delivery-report`(配送トラフィック試験 — 顧客の注文 · 振込案内 + 運用者 VU の入金確認 · シミュレーション送り状、段階 a 〜 d、遅延は DB の時刻で · 止まった注文があれば終了 1、実習のみ — docs/108 §8)・`jvm load|default|status`(JVM 計測設定 — GC・ヒープ比率・CPU 上限・GC ログ・仮想スレッド `vt=`・pinning 記録を実習でだけ、元の値は Deployment の注釈、docs/92 §4-2)・ `browse`(非会員の閲覧、到着率の階段)・`order`(デモユーザーのログイン → カート → 注文 → 銀行振込 → 取消)・`spike`(HPA が追いつく間)・`smoke`(一回ずつ)。本番は読み取り天井だけ(`PROD_READONLY=1`・browse・クラスター内 Job・上限・警報サイレンス — docs/91 §4-2)、デモ CA を信頼(検証は切らない)、パスワードは k6 の環境変数でだけ、結果・イメージの版・レプリカ・HPA・流入制限を `load-results/` の一つのフォルダーに。`limits load/default/status` — 計測の間だけゲートウェイの既定の流入制限を上げる(本番クラスタなら拒否)。docs/83 | 🟡 負荷計測時 |
| (54) | `54-bulk-orders.sh` | **負荷用の注文履歴の大量生成 · 確認 · 削除** — デモユーザー(ops/48)ごとに終わった注文を積み、注文表が大きい状態で測る(docs/83 §2.4) | 🟢 負荷測定 |
| (56) | `56-dlt-replay.sh` | **DLT 再処理** — `list` で隔離されたレコードの位置・原因・失敗したグループを見て(値は出力しない)、`replay` で元のトピック・元のパーティションへバイトのまま戻す(既定は表示のみ、`APPLY=1`)。Kafka Pod 内で `tools/DltReplay.java` を実行 — docs/11 §3 |
| (57) | `57-load-queue.sh` | **負荷キュー** — いま動いている k6 の回(長時間実行)が終わるのを待ち、決めておいた回を休憩を挟んで続けて流す(注文の書き込み経路の維持 · 閲覧の容量の階段)。閾値を超えた回(99)でも次へ進む、回の間に再起動 · 注文アウトボックスの数、最後に report · 測定用設定の戻し(kubectl のない loadgen ではホストのコマンドを残す)。`plan`・`run`・`status`・`stop` — docs/83 §3 | 🟡 負荷測定時 |
| (58) | `58-cpu-profile.sh` | **負荷中の CPU プロファイル** — 決めた負荷(Prometheus のリクエスト/秒、`WHEN=rps:<サービス>:<数>`・`now`)に届いたら、サービスごとに最も古い Pod 一つへ async-profiler(itimer)を入れて nohup でサンプル(既定 catalog · ゲートウェイ、120 秒)。取得して表を三つ — まとまり(TLS · JSON · Netty · JDBC · Redis · GC · JIT …)· flat · inclusive。実習クラスタだけ(本番アドレスは拒否)、Pod 内に結果がなければ失敗 — docs/83 §4 | 🟡 負荷測定時 |
| (59) | `59-rotate-store-password.sh` | **キーストア・トラストストアのパスワード交換** — 鍵・証明書はそのまま、Secret 内の `.p12` · `.jks` すべてを `keytool -storepasswd` で新しいパスワードに(一つでも今のパスワードで開かなければ止まる)、`ecommerce-secrets` の同じ値のキー · `certs/` · `20-secret.yaml` も、読む Deployment を一つずつ再起動。`check` · `apply` · `rollback`(写し `<Secret>-prerotate`)· `cleanup`、値は出力しない — docs/57 §16「ストアのパスワード」 | 🟠 パスワードが漏れたとき |
| (60) | `60-jvm-facts.sh` | **JVM の事実表** — サービスごとに一番古い Pod の中で、同じ上限・オプションで二つ目の JVM を `-XX:+PrintFlagsFinal -XshowSettings:system -version` で起動し、JVM が実際に選んだ GC・最大/初期ヒープ・GC・JIT スレッド・コードキャッシュ・圧縮 oop・見えた CPU・メモリ・ForkJoin 並列度を一つの表に(1 コアなら Serial)。`-Xlog`・JFR・エージェントのオプションは外して起動する(動いている JVM の gc.log を上書きしない)。本番は `ALLOW_PROD=1` のときだけ。結果 `~/.ecommerce-msa/jvm-facts/<時刻>/` — docs/92 §2 |
| (61) | `61-gc-baseline.sh` | **平常時の GC 基準値** — Prometheus を読むだけ（Pod · クラスターに何もしない）で、直近 `WINDOW`（既定 7 日、14d まで）のサービスごとの GC の種類（Pod ごとに違えば「混在」）· 最大ヒープ · GC 負担の平均 / 最大 · 停止の最大（その原因）· 平時の停止の最大（起動型の原因 CodeCache · Metadata を除いたもの）· Pod あたり GC 回数 · 割り当て · リクエストあたり割り当て · old の高さ · GC 後の生存（メジャー GC 後に生き残った量）を一つの表に、警報のしきい値を超えたものは「注目点」に（停止は平時で · ヒープは生存で — 2026-12-17）。本番ノードで `PROM=http://localhost:9090`。結果 `~/.ecommerce-msa/gc-baseline/<時刻>/` — docs/91 §4-3 · docs/92 F-6 |
| (62) | `62-secrets-sops.sh` | **本番 Secret を SOPS + age の暗号文でリポジトリに** — `keygen` · `init` · `encrypt` · `decrypt` · `check` · `apply`(平文ファイルなし)、値は出力しない(docs/57 §24) | 🟠 Secret を変えるとき |
| (63) | `63-predeploy-backups.sh` | **デプロイ前の手動バックアップの保管整理** — 最新 2 つ · 7 日以内 · 知らない名前は残し、残りを消す(docs/22 §2-2) | 🟢 デプロイ後 |
| (65) | `65-pg-standby.sh` | **PostgreSQL スタンバイ** — `check` · `prepare` · `apply` · `promote`(primary を失ったときだけ) · `remove`(スロットまで) · `metrics` · `monitor-install`。済んだ段階は二度としない(k8s/91) | 🟠 冗長化 · 障害時 |
| 68 | `68-hpa-trial.sh` | **HPA 実験(本番 · アプリノード)** — アプリノード(`ops/45 --role app`)を点けている間だけ全サービス HPA(k8s/70)。`check`(Ready · テイント · `kubectl top` · CPU の空き表) · `up`(uncordon → 印 ConfigMap `hpa-trial` → 適用 → 最小数を待つ) · `down`(cordon → HPA 削除 → アプリノードの Pod から減らす → 再配置 → drain → PDB · 印の削除 → OCI で Stop)。印なしの down は拒否(`HpaTrialScriptTest`、docs/107) |
| 69 | `69-autocomplete-data.sh` | **自動補完の辞書 · 商品説明(Amazon ESCI)· Trie 専用 Redis** — `prepare`(カテゴリーごとに同じ数の標本)· `seed`(辞書 → `product.autocomplete_term`、一トランザクション · manual は保持)· `describe`(同じ商品種類の ESCI の説明を束で · キャッシュを空に)· `redis-secret`(二つの名前空間に同じ値 — 長さだけ)· `redis-apply`(k8s/90 のそのブロックだけ)· `status`。実習以外は `ALLOW_PROD=1`、バックアップの窓は拒否(`AutocompleteDataScriptTest`、docs/105 §15) | 🟢 辞書を変えるとき |
| 71 | `71-es-data-node.sh` | **本番 ES をデータノードに**(docs/112 §8 A 案) — `check`(データノード · 残り CPU 500m · メモリ 3Gi · `vm.max_map_count` ≥ 262144 · 秘密) · `secret`(elastic · アプリアカウント `search_app` のパスワード — `elasticsearch/es-credentials` · `ecommerce/es-client`、長さだけ) · `apply`(k8s/90 の ES ブロック + `k8s-overlays/es-data-node` を描画し `-l ecommerce.io/infra=elasticsearch` だけ · Ready · ロール `search-app-role.json` · アカウント) · `status` · `remove`(CONFIRM=1) · `render`。実習以外は `ALLOW_PROD=1`、バックアップの窓は拒否(`EsDataNodeScriptTest`) | 🟢 ES を初めて置くとき |
| 70 | `70-daily-load.sh` | **本番の毎日のトラフィック試験** — `run`(開始前の点検五つ: デプロイ · 鳴っているアラート · 客が毎秒 5 超 · 直前二回の停止 · 02:00 〜 06:00 UTC → 当たればスキップ + 理由、でなければ `ops/53 daily` — クラスター内 k6 Job · 読み取りだけ毎秒 20 · 10 分 · 遅延アラートだけサイレンス)· 結果 `~/loadtest/daily` · textfile `daily_load.prom` → アラート `daily-load` · `timer`(毎日 20:00 UTC のユーザータイマー)· `timer-off` · `status` · `ack`(`DailyLoadScriptTest`、docs/106) | 🟢 毎日(タイマー) |
| 72 | `72-predeploy-backup.sh` | **デプロイ前の手動バックアップを取る**(docs/72 §3 の tmux 以降の手作業) — `check`(tmux · バックアップ時間帯 · 残ったダンプセッション 0 · ディスク ≥ DB × 0.5 + 2GiB) · `take latest\|running\|<SHA12>`(pg_basebackup · pg_dumpall · mongodump → `~/backups/pre-<V>-<UTC>/`、段階ごとに backup_label · `dump complete` · gzip · 残ったセッション 0、隠しフォルダ `.work-` で取り、全部通ったら名前を付ける · 失敗は `failed-pre-…` · Mongo の一時 Pod は必ず消す) · `verify [フォルダ]`(SHA256SUMS を含む) | 🟢 デプロイ前 |
| 73 | `73-mesh-trial.sh` | **サービスメッシュ(Linkerd)の実習比較**(docs/113 P1 · P2 — 本番なら拒否) — `check`(実習か · CLI の版 = `LINKERD_VERSION` · `linkerd check --pre`) · `install`(CRD → 制御プレーン → 点検 → 印 `mesh-trial`) · `inject`(実習ポリシー `ops/mesh` — プロキシ入口 4143 · 制御プレーン → 名前空間に注入 · インフラとメールのポートは通さない → 全 Deployment 再起動) · `verify` · `snapshot <名前>`(アプリ · プロキシ · 制御プレーンの CPU · メモリ合計) · `uninject` · `uninstall`(プロキシが残っていれば拒否) | 🟢 実習 |
| 74 | `74-pg-switchover.sh` | **計画的な主 DB の交代**(docs/114 §4-5 — Ampere → 主 DB ノード) — `check`(段階 · 複製 · 遅延 · ノード) · `run`(元のテンプレート保存 → 書き込み停止 `default_transaction_read_only` → 遅延 0 → データノードのスタンバイのスロットを新側に → 旧主 DB 0 · 受信 = 再生 → 新スタンバイ 0 → 同じ名前の `postgres` を DB ノード · `pg-db-data` へ → 昇格; Service · `deploy/postgres` はそのまま) · `rollback`(昇格前まで) · `finish`(スロット active · `postgres-db` の Deployment だけ削除) · `render` · `diff` · `apply-manifest`(切り替え後の k8s/90 postgres = オーバーレイ `k8s-overlays/postgres-db-node` — 運用と比較 · 昇格後だけそのラベルを適用)。土台は `TARGET=db ops/65` · k8s/92 | 🔴 本番(書き込み停止数分) |
| 75 | `75-redis-sentinel.sh` | **共用 Redis を Sentinel 三つの後ろへ**(docs/119 §6 — 重ねがけ `k8s-overlays/redis-sentinel`) — `diff` · `apply-manifest`(ラベル `ecommerce.io/infra=redis-ha` だけ · 尋ねて適用) · `status`(段階 fresh · seeded · cutover · split、旧 redis · 二つの Redis · Sentinel が知る主 · アプリの接続) · `seed`(a-0 ← 旧 redis、s-0 ← a-0) · `cutover`(旧 redis の書き込み停止 → 追いつき → a-0 主 · 印 `redis-ha:cutover` → 旧を `replica-priority 0` · 複製に → 解除、次の ConfigMap · ops/28 のコマンドを知らせる) · `rollback`(Sentinel 0 → 旧 redis を主に) · `failback`(主が状態ノードのとき Ampere へ — 旧主が複製になるまで)。一時的な「主が二つ」は `SETTLE` 秒まで待ち、長引けば止まる。パスワードは Pod 内の環境変数だけ | 🟡 本番(まだ適用前 — 2026-12-16 実習リハーサル) |
| 76 | `76-cache-shards.sh` | **キャッシュ層の棚卸し**(docs/120 C0 — 読むだけ) — `inventory`(ポッド内の redis-cli `--scan -i 0.01` でキー名だけを受け、接頭辞(キャッシュ名 `::` の前 · なければ最初の `:` の前)ごとのキー数 · 標本の `MEMORY USAGE` · `TTL` でメモリ推定 · 割合 · 寿命なしキー ⚠️、キー名は出さない · KEYS なし · `SAMPLE`)。C1: `status`(段階 · シャードごとのキー · メモリ · ヒット率 · 追い出し) · `plan <新しい一覧>`(移る取り分 · 三段階の案内) · `retire-previous`(② でだけ · ロールアウト確認 · 既定は乾式、`APPLY=1` なら主でないキーを `UNLINK` — 主は `ops/tools/cache_shard_ring.py`、Java のリングと同じハッシュ)。`flush <キャッシュ名>`(全シャード · オフなら共用 Redis の `<名前>::*` だけ — 既定は乾式、`APPLY=1`) — 警報 `CacheShardEvictFailures` が鳴ったら(docs/120 §6)。`repro prepare [余裕 MB]` · `report` · `restore`(実習だけ — 共用 Redis の上限を一時的に下げてセッション追い出しを再現、`ops/53 evict` と一緒に、docs/120 §8-1) | 🟡 本番(読むだけ — `retire-previous` · `flush` の `APPLY=1` だけが消す) |
| 77 | `77-bulk-reviews.sh` | **レビューの大量シード**(docs/122) — `estimate` · `load`(ラボだけ — デモ商品の範囲の点検 → ログインできない投稿者 → レビュー · いいねを束ごとに、途切れたら続きから · スタンバイが遅れたら待つ → 商品の評価をレビュー平均に、元の値は残す → 評価を含むキャッシュを空に) · `ratings` · `status`(計測のはしご 0 · 10 · 100 · 1,000 · 上限の商品 id) · `purge`(作ったものだけ · 評価を戻す)。本番の load は評価照合の修正(docs/122 §6 R4)が出てから開く。SQL は `tools/generate-demo-reviews.py` | 🟡 計測の準備時 |
| 78 | `78-kafka-ha.sh` | **共用 Kafka をブローカー兼 KRaft コントローラー 3 台へ**(docs/126 §4-2 — 重ねがけ `k8s-overlays/kafka-ha`) — `diff` · `apply-manifest`(ラベル `ecommerce.io/infra=kafka-ha` だけ · 尋ねて適用) · `status`(新しい 3 台のクォーラム · ブローカー · ISR 不足 · 旧のトピック数 · グループ遅延 · アプリの KAFKA_URL) · `topics`(旧のトピックをすべて同じパーティション数 · RF 3 で — min ISR は移さない) · `cutover-check`(負荷中は `LAG_MAX` · Streams 内部トピックは除く — 旧 DLT 空 · 遅延 0 · ブローカー 3 · ISR 不足 0 · 旧トピックがすべて新に → 末尾オフセットを記録) · `mirror-start`(尻尾ミラー MirrorMaker 2 `kafka-ha-mirror.yaml` を cutover-check の前に — latest から、前回の記録があれば `RESET_MIRROR=1`) · `tail`(記録の後に旧へ書かれたメッセージ — 記録の後にできたトピックも、内部トピックは除く · ミラーが移しきったか) · `mirror-stop`(旧が `QUIET` 秒静かで移しきったときだけミラー 0) · `retire-previous`(ミラー停止後だけ) · `retire-new`。CLI のヒープは 128m に上書き(ブローカーと一緒に OOM しない)。試験 `KafkaHaScriptTest` |
| 79 | `79-k3s-datastore.sh` | **k3s サーバーのデータストアのバックアップ · 点検 · 復元の手順**(docs/132 §3 · §4) — `backup`(サーバーで sudo — SQLite のオンラインバックアップなのでサーバーを止めない · state.db のコピー · サーバートークン · バージョンを `/var/backups/k3s` に 700/600 · `KEEP=7`) · `check <ファイル>`(整合性 · Namespace · Deployment · Secret · PVC · PV · ノード数) · `restore-steps`(見せるだけ — 同じバージョン · 同じトークン · 古い WAL を消す)。内蔵 etcd なら拒否(`k3s etcd-snapshot save`)。束は本番の秘密すべて |
| 80 | `80-daily-journey.sh` | **毎日の合成顧客の旅**(docs/133 §7-4) — `plan`(今日の計画だけ) · `run`(点検: スイッチ · 鍵 · 一日一回 + ops/70 と同じ五つ → その日のシードで登録 0 〜 50 · 退会 0 〜 10 · 検索 1 〜 100 · 購入 1 〜 20 · レビュー 0 〜 20 → クラスター内 k6 Job → 計画と突き合わせて判定) · `report` · `timer-on`(21:00 UTC) · `timer-off` · `ack`。鍵は k6 Pod に secretKeyRef でだけ、合成商品 id は `~/loadtest/journey/products.txt` | 本番 · 実習 |
| — | `tools/generate-catalog-data.py` | **負荷用カタログデータの生成** — 大型ショッピングモール型の分類(大分類 20 · 小分類 99)またはシードの増殖。チャンク単位の COPY で数千万件まで(`--resume` · `--purge`)、`--estimate` で容量を事前確認 — 商品あたり約 2.1KB を実測(docs/19 §5.1) | 🟡 チューニング時 |
| — | `tools/jvm-cpu-sampler.sh` · `tools/gc-cpu-report.py` | **ロールアウト中の GC 停止の CPU 標本**(docs/92 X-16 — 実習だけ · 読み取りだけ) — Pod ごとに cgroup の `cpu.stat` を 1 秒 · `/var/log/jvm` の gc.log · codecache.log を流し受け(ロールアウトが Pod を消しても残る)、`NODES=` ならノードの `/proc/stat`。判定器は停止ごとに User · Sys · Real · スロットル ms · ノードの忙しさ · steal · 直前のコードキャッシュ閾値の行を一行に、Real ≥ 2 × (User + Sys) なら「CPU 飢餓」。ログは `ops/53 jvm load … gclog=1 cclog=1` | 🟡 JVM 計測時 |
| — | `tools/hbm2flyway.py` | **スキーマベースラインの生成** — Hibernate が出力した DDL を冪等な Flyway マイグレーションに変換。手で書くと必ずずれるので機械変換する（docs/20 §3） | エンティティの大改編時 |
| — | `tools/k6-job.sh` | **k6 をクラスター内 Job で** — k6 と同じ引数(`K6=ops/tools/k6-job.sh` で ops/53 に差す)。シナリオは ConfigMap、`grafana/k6:0.54.0`(正確な版)・CPU 1・非 root、TLS は `tls-keystore` の公開 CA だけ、秘密(`DEMO_PASSWORD`)は拒否、要約はログから取り出して書き、終了コードは k6 のもの、終わったら Job・ConfigMap を削除。本番の読み取り天井(docs/91 §4-2) |
| — | `k6/edge-cache.js` · `tools/edge-cache-model.py` | **前段（Cloudflare）のヒット率** — ノート PC の k6 で本番アドレスへ低い到着率（≤ 50 · 最大 100、バックアップ時間帯は拒否 · 403 · 429 · 5xx で停止）だけを送り `cf-cache-status` を URL 種別ごとに数え、モデルが 5,000 リクエスト/秒でオリジンに残るリクエスト/秒を計算する（docs/91 §2-9-1） | 🟡 容量判断時 |
| — | `tools/har-cacheable.py` | **キャッシュ外のリクエストの割合** — ブラウザーの HAR（客の流れごと · `ファイル:比重`）の応答ヘッダーで API リクエストを前段可 · キャッシュ外 · 長く開くに分け、モデルの `--uncacheable` の値を出す。トークン · Cookie · クエリは出さない、HAR はコミットしない（docs/91 §2-9-2） | 🟡 容量判断時 |
| — | `tools/generate-demo-users.py` · `tools/generate-demo-orders.py` | **デモユーザー · 注文履歴の生成器** — ops/48 · ops/54 が呼ぶ(実際にログインできるアカウント · 終わった注文、docs/79 · docs/83 §2.4) | — |
| — | `tools/gen-erd.py` | **ERD の生成** — Flyway を実際に適用した DB から docs/69 の Mermaid を作る(手で描かない) | — |
| — | `tools/latest-green.sh` | **既定ブランチの最新の緑コミット** — `ops/28 latest` が呼ぶ(build が成功した SHA 12 文字) | — |
| — | `tools/name-search-explain.sh` | **名前検索の実行計画** — 検索語ごとに(既定は毎日の試験の 200 個)アプリ(`SearchService`)と同じ SQL · 同じプランナー固定で `EXPLAIN (ANALYZE, BUFFERS)`、一致数 · 先読み · 一覧の時間と hit/read を遅い順の表に。読み取り専用セッション · クエリごとの `TIMEOUT_MS`(15 秒 — 超えると ⏱)· バックアップ時間帯は拒否(docs/106 §9) | 🟡 検索が遅いとき |
| — | `tools/limit-set.py` | **検索の限界組み合わせ一覧** — 本番 DB を読むだけで、PostgreSQL 検索がカテゴリーを最後まで走査する組み合わせ（色 × サイズ 0 · まれな重なり · ブランド × 詳細 · 価格の空き帯 · 名前 0 件 …）を系統ごとに選び、正解件数とともに `limit-set.tsv` に。ES 比較に同じ一覧。読み取り専用 · クエリごとの上限 · 商品表を二回読む · バックアップ時間帯は拒否（docs/111 §2-7） | 🟡 検索の測定 · ES 比較 |
| — | `tools/limit-run.py` | **限界組み合わせの測定 · 二つのエンジンの比較** — `limit-set.tsv` の行ごとに公開検索 API を三回（最初の要求 · 結果キャッシュ · 温まったバッファ）、系統別の 503 · 時間 · 件数違いの表、`compare` で PostgreSQL · ES の最初のページが順序まで同じか。一度に一つ · バックアップ時間帯は拒否（docs/111 §2-7） | 🟡 検索の測定 · ES 比較 |
| — | `tools/search-eval.py` | **検索ゴールデンセット評価** — `ops/search-eval/golden.jsonl`（200 個 — 韓国語 70 · 日本語 70 · 英語 60、種類七つ）の質問ごとに公開検索 API を一回、カードに条件の等級（3 · 2 · 1 · 0）を付けて nDCG@10 · P@10 · 0 件率 · 誤ヒット（0 件が正解の質問）、`STRUCTURED=1` は条件をフィルターに（クエリ理解の天井）、`compare` は二回分の正解をまとめて recall@50。バックアップ時間帯は拒否（docs/103 §3-1） | 🟡 AI 検索の基準値 |
| — | `tools/DltReplay.java` | **DLT 再処理の本体** — ops/56 がブローカー Pod 内で動かす(値 · キー · ヘッダーをバイトのまま) | — |

## クイックスタート

```bash
# ⑲+㉘ デプロイ — イメージを作り（タグは自動でコミット SHA）、1 つのスクリプトで載せる (docs/36)
./ops/19-build-images.sh --registry ghcr.io/<USER> --push
./ops/28-deploy.sh prod $(git rev-parse --short=12 HEAD) --dry-run   # まず何が変わるかを
./ops/28-deploy.sh prod $(git rev-parse --short=12 HEAD)
./ops/28-deploy.sh prod --rollback        # 問題があったとき — デプロイと同じコード経路である

# ⑦ まず証明書 — これがないとどのサービスも起動しない (docs/18)
./ops/07-issue-certificates.sh
set -a; source ./certs/certs.env; set +a

# ① パスワードのローテーション（最初に！）
PGHOST=<db호스트> ./ops/01-rotate-db-password.sh

# ② DLT トピック + コンパクション状態トピックの作成
BOOTSTRAP=localhost:29092 COMMAND_CONFIG=client-ssl.properties ./ops/02-create-dlt-topics.sh

# ④ Postgres HA
POSTGRES_PASSWORD=... REPLICATION_PASSWORD=... ./ops/04-deploy-postgres-ha.sh

# 可観測性スタックの起動 + 点検
docker compose -f docker-compose-observability.yml up -d
./ops/05-check-observability.sh

# ③ ES 検索への切り替え（ES + nori プラグインの準備後）
CATALOG_URL=https://<catalog>:8081 ES_URL=https://<es>:9200 INSECURE=1 ./ops/03-enable-es-search.sh

# 証明書の期限切れ監視 (cron)
MODE=verify WARN_DAYS=30 ./ops/07-issue-certificates.sh

# ⑧ バックアップ — まずサーバーが PITR 可能な状態かを確認する
ACTION=check PGHOST=<db호스트> ./ops/08-backup-postgres.sh
ACTION=setup PGHOST=<db호스트> ./ops/08-backup-postgres.sh   # 必要なら適用（再起動が必要）
PGHOST=<db호스트> BACKUP_ROOT=/var/backups/pg METRICS_DIR=/var/lib/node_exporter \
  ./ops/08-backup-postgres.sh

# ⑨ そのバックアップが本当に復旧できるか — 事故を起こして戻してみる
./ops/09-restore-drill.sh

# ⑮ ddl-auto を切る前に — 皆さんの DB が validate を通るか（本番 DB ではなくコピーで）
PGURL='postgresql://user:pw@host:5432/productdb' SERVICE=catalog-service \
  APPLY=0 ./ops/15-schema-baseline-rehearsal.sh
```

### cron の例

```cron
# 毎日 03:00 PostgreSQL の base backup（WAL はサーバーが継続的にアーカイブ）
0 3 * * *  cd /srv/ecommerce && PGHOST=db BACKUP_ROOT=/var/backups/pg METRICS_DIR=/var/lib/node_exporter ./ops/08-backup-postgres.sh >> /var/log/pg-backup.log 2>&1
# 毎日 04:00 MongoDB
0 4 * * *  cd /srv/ecommerce && MONGO_URI='mongodb://...' BACKUP_ROOT=/var/backups/mongo ./ops/10-backup-mongo.sh >> /var/log/mongo-backup.log 2>&1
# 毎週月曜日 05:00 復元訓練（CI でも動くが、本番環境でも確認）
0 5 * * 1  cd /srv/ecommerce && ./ops/09-restore-drill.sh >> /var/log/restore-drill.log 2>&1
# 毎日 06:00 証明書の期限切れ監視
0 6 * * *  cd /srv/ecommerce && MODE=verify ./ops/07-issue-certificates.sh
```

## 注意

- これらのスクリプトは **皆さんのインフラを変更**する。最初は `DRY_RUN=1` で出力から確認すること。
- `promote-replica.sh` は元に戻せない — 旧プライマリの停止を確認してから `CONFIRM=yes`。
- `21-purge-history-secrets.sh` の force-push も元に戻せず、**すべてのコミット SHA を変える。**
  そしてそれだけでは漏洩は解決しない — GitHub は force-push の後も古いオブジェクトを SHA で
  アクセス可能なまま残し、すでに広まったコピーは回収できない。**先に失効・再発行すること**（docs/30 §2）。
- Alertmanager の受信チャネルは `⑰ ops/17` で設定する。設定しないと Alertmanager が起動に失敗する —
  **通知が黙って届かないよりはましだと考え、あえてそうした**（docs/22）。
- バックアップは `k8s/85-backup-cronjobs.yaml` でクラスターの中で動かす。crontab の例は k8s を使わない場合のみ。
  適用前に `ACTION=check ./ops/08-backup-postgres.sh` で、サーバーが replication 接続を許可しているかを確認すること —
  許可されていないと pg_basebackup が失敗する（実際にコンテナで再現した）。
