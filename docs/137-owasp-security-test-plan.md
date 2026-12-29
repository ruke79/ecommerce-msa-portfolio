# 137. OWASP セキュリティ試験の計画とランブック — security-lab のツールをこのシステムに適用する

> 🌐 日本語

> 作成 2026-12-23 · 2026-12-25 §5 の決定と導入(CI ゲート · DefectDojo · WAF の実習 · amass)。**計画文書**です。下のコマンドはまだこのシステムで実行していません(✅ が付いたものだけ確認済みです)。
> 初回の実行結果でこの文書を直します。

## 要約

- **何を**: 別の非公開リポジトリ(以下 security-lab)に集めた OWASP のツール・ガイドで、このシステムを点検します。対象は OWASP Top 10 2025、API Security Top 10 2023、WSTG です。
- **なぜ今**: これまでのセキュリティ作業([docs/27](27-security-review.md)、[docs/41](41-api-security-applied.md)、docs/54)は、**コードを読むレビュー**とその回帰テストでした。次のものはまだ一度もやっていません。
  - 依存関係の既知の脆弱性(CVE)の点検
  - 動いているシステムに対する動的点検(DAST)
  - WAF
  - 点検結果を一か所で管理すること
  CI にも秘密スキャン(ops/20)しかなく、依存関係のスキャナーはありません。
- **どこで**: 能動的な点検(スキャナー・攻撃ペイロード)は**実習クラスターだけ**で行います。本番は受動的な確認(ヘッダー・TLS を見る)だけで、それも利用者本人が行います。
- **順序**: P0 準備 → P1 依存関係(SCA) → P2 SBOM 監視 → P3 基準との照合(ASVS・Top 10) → P4 動的点検(WSTG・Nettacker) → P5 結果の統合(DefectDojo) → P6 WAF の試行(Coraza + CRS) → P7 LLM・秘密管理の点検。P1・P3 は単独でもでき、P4 からは実習クラスターが必要です。

## 0. 範囲と交戦規則

| 対象 | 許可 | 禁止 |
|---|---|---|
| 実習クラスター | すべての段階(能動スキャン、攻撃ペイロード、WAF の試行) | 実習の秘密を報告書・コミット・会話に残すこと |
| 本番 (www.ysyproject.com) | ブラウザや `curl -I` 程度の**受動的な確認**のみ、利用者本人が | スキャナー、ファザー、総当たり、ディレクトリ探索。Cloudflare・決済会社の規約違反で、実際の顧客アカウントをロックします |
| 第三者 (PortOne・PayPal・Stripe・Cloudflare・Kakao/Naver/Google ログイン) | なし | どんなリクエストも送りません。決済会社のサンドボックスも、先方のポリシー外なら行いません |
| 外部の攻撃面 (amass) | 利用者が決めたときだけ、**受動(passive)モードで自分のドメインのみ** | 能動的な列挙(brute、ゾーン転送の試み) |

**止める条件**: 次のどれかが見えたら、その段階を止めてまず記録します。
- 実習アプリの 5xx の割合が 10% を超える
- 実習の DB・Kafka の遅延アラート
- スキャナーが範囲外のアドレスにリクエストを送る (Nettacker ログの対象行で確認)

**秘密の値**: NVD API キー、DefectDojo・Dependency-Track の管理者パスワード、試験アカウントのパスワードがあります。
- `~/.ecommerce-msa/` の下の 0600 ファイルにだけ置きます。
- コマンドライン引数では渡しません(プロセス一覧に見えます)。下のランブックはすべてファイルで渡します。

## 1. 今の状態 — やったことと空いているところ

| OWASP Top 10 2025 | やったこと (根拠) | 空いているところ → 段階 |
|---|---|---|
| A01 アクセス制御の不備 | IDOR の修正・回帰テスト `OrderOwnershipTest`・`CouponApplyOwnershipTest` (docs/27 §1〜6、docs/41) | 新しいエンドポイントの全数確認と二つのアカウントの交差試験 → P4 |
| A02 セキュリティ設定の不備 | actuator の公開を削除 (docs/27 §7〜8)、フロントの nginx セキュリティヘッダー(CSP・HSTS・XFO) | ゲートウェイの応答ヘッダー・エラー本文・CORS の動的確認 → P4 |
| A03 ソフトウェアサプライチェーンの不備 | 秘密スキャン ops/20、SOPS | **依存関係の CVE 点検なし** → P1・P2 |
| A04 暗号化の不備 | サービス間 mTLS (docs/27 §14)、TOTP 暗号化キー | TLS 設定の等級確認 → P4 |
| A05 インジェクション | JPA のパラメーターバインディング (レビュー水準) | 動的なペイロード試験(SQL・ヘッダー・アップロードのファイル名) → P4 |
| A06 安全でない設計 | 決済の検証 (docs/27 付録、docs/35) | ビジネスロジック(クーポンの再利用・金額の改ざん・在庫の競合)のシナリオ → P4 |
| A07 認証の不備 | アカウントロック 5 回/15 分、二段階認証のサーバー側強制、PKCE (docs/27 §10・12b・付録 2) | JWT の偽造(alg・kid・期限切れ)、トークン失効後の再利用 → P4 |
| A08 ソフトウェア・データの完全性の不備 | イメージ署名はなし、アウトボックスのイベントは内部 | アップロードファイルの検証、デシリアライズ経路の確認 → P4 |
| A09 セキュリティログ・アラートの不備 | セキュリティアラートの要約メール `SecurityAlertDigest`、ログの PII ガード | 攻撃が**アラートとして見えたか**の確認 → P4・P6 |
| A10 例外処理の不備 | (点検記録なし) | エラー応答にスタック・内部名が漏れないか → P4 |

API Security Top 10 は、security-lab `api-security-lab` の 17 シナリオを docs/41 で一部照合しました(1 番 Rate Limit の回避、10 番 IDOR)。残りのシナリオは P4 の点検表に回します。

## 2. 段階ごとの計画

| 段階 | 成果物 | 完了基準 | 目安時間 | 必要なもの |
|---|---|---|---|---|
| P0 準備 | security-lab の写し、試験アカウント A・B・管理者、範囲の確認 | §3 P0 の点検表を通過 | 0.5 日 | 実習クラスター |
| P1 依存関係の点検 | Dependency-Check の報告書(HTML・JSON)、抑制ファイルの草案 | CVSS 7 以上をすべて分類(修正・抑制・受容) | 1 日 (+NVD の初回ダウンロード) | NVD API キー (利用者が発行) |
| P2 SBOM 監視 | サービスごとの CycloneDX SBOM、Dependency-Track のプロジェクト | 新しい CVE がダッシュボードに出るのを 1 件確認 | 1 日 | ホストの Docker |
| P3 基準との照合 | ASVS 5.0 L2 の照合表(章ごとの合格・不合格・該当なし)、Top 10 照合表の更新 | 不合格の項目ごとに課題か P4 の試験番号 | 1〜2 日 | なし (文書作業) |
| P4 動的点検 | WSTG 点検表の結果、Nettacker の報告書、発見ごとの再現手順 | 点検表をすべて実行、発見ごとに回帰テストの計画 | 2〜3 日 | 実習クラスター、試験アカウント |
| P5 結果の統合 | DefectDojo のプロダクト 1 つ、スキャンの取り込み | P1・P2・P4 の結果が一覧で重複なく見える | 0.5 日 | ホストの Docker |
| P6 WAF の試行 | Traefik の前の Coraza + CRS (`DetectionOnly`)、誤検知の一覧 | 合成顧客ジャーニー(docs/133)と e2e で誤検知 0、遅延の増加を記録 | 2 日 | 実習クラスター |
| P7 LLM・秘密管理 | AI 検索計画(docs/103)の LLM Top 10 照合、WrongSecrets の観点での秘密の経路の点検 | リスクごとに設計上の対応を一行 | 0.5 日 | なし |

**本番への適用はこの計画に入れていません。** 次のことは実習の結果を見て利用者が決めます。
- P1 を CI のゲートにするか、基準点をいくつにするか
- P6 の WAF を本番に置くか

## 3. ランブック

### P0 準備

1. **security-lab の写しを取る**。このリポジトリの外に置きます。このリポジトリには入れません(ファイル 2 万 7 千個、意図的に脆弱なアプリが混ざっている)。
   ```bash
   SECLAB=~/security-lab   # リポジトリの外のどこでも(大きな外付けディスクでもよい)
   git clone <security-lab のリポジトリ> "$SECLAB" && git -C "$SECLAB" config core.fileMode false
   ```
   - 大きさは 2.7G です。参照用で読むだけなので、遅い外付けディスクに置いてかまいません。ツールを**ビルドするときや Docker で起動するときだけ**、そのフォルダーを内蔵ディスクにコピーして使います。NTFS では Docker のボリュームやビルドが遅いか、動きません。
   - `core.fileMode false` は、NTFS が実行権限を違って報告し `git status` が乱れるのを防ぎます。

   ✅ 2026-12-23 にクローンを確認(41 コミット、`main` 321e4105)。2026-12-24 に外付けディスクへ移し、ファイル 27,523 個・リンク 49 個の一致と `git status` がきれいなことを確認しました。ツールごとに韓国語の `RUNBOOK.md` があります。この文書は、そのランブックのコマンドをこのシステムに合わせて選んだものです。
2. **実習のコンテキストを確認**。すべての kubectl コマンドに実習クラスターの `--context` を付けます。`kubectl config current-context` が本番なら、ここで止めます。
3. **ゲートウェイのアドレス**。ops/48 と同じ慣例に従います。
   ```bash
   kubectl --context <実習> -n ecommerce port-forward svc/gateway-server 8000:8000
   export GATEWAY=https://localhost:8000 INSECURE=1   # 内部 CA の証明書 — 名前が localhost と合わない
   ```
   スキャナーがブラウザの経路まで見る必要があれば、実習のイングレスのアドレスを使います。
4. **試験アカウント**: 一般ユーザー A・B の二人(交差アクセスの試験用)と管理者一人(ops/30)。
   - パスワードは `~/.ecommerce-msa/sec-test-*.password`(0600)に置きます。
   - 大量のアカウントが必要なら `USERS=10 ./ops/48-bulk-users.sh load` を使い、終わったら `purge` で消します。
5. **ロック・レート制限**。
   - ログイン 5 回失敗 → 15 分ロック(`LoginAttemptService`)。ゲートウェイのレートリミッターもあります。
   - 総当たりの試験は **A ではない別のアカウント**で行います。ほかの試験がロックされたアカウントのせいで失敗しないようにするためです。
   - スキャナーが 429 しか受けないなら、試験ではなくレート制限を測ったことになります。リクエストの速さを落とします(Nettacker `-t 2 -w 0.2` — ホストあたりスレッド 2、リクエスト間 0.2 秒)。
6. **基準の状態を記録**: `ops/75 status`、各サービスの 5xx の割合、実習のスナップショット。終わった後の比較に使います。

### P1 依存関係の点検 (Dependency-Check)

ビルドを変えずに、まず Docker の CLI で実行します。bootJar の中に実際に配備されるライブラリがすべて入っているので、jar を検査することが配備物を検査することになります。

```bash
cd <このリポジトリ> && ./gradlew bootJar --no-daemon
install -m 600 /dev/null ~/.ecommerce-msa/odc.properties
# エディターで一行: nvd.api.key=<キー>  (コマンドライン・シェル履歴に残さない)
DATA=$HOME/OWASP-Dependency-Check/data; mkdir -p "$DATA" build/odc-reports
docker run --rm -u "$(id -u):$(id -g)" \
  -v "$PWD":/src:ro -v "$DATA":/usr/share/dependency-check/data \
  -v "$PWD/build/odc-reports":/report -v "$HOME/.ecommerce-msa/odc.properties":/cfg/odc.properties:ro \
  owasp/dependency-check:latest \
  -P /cfg/odc.properties --project ecommerce-msa --suppression /src/ops/dependency-check/suppression.xml \
  --scan '/src/*/build/libs/*.jar' --scan /src/frontend/package-lock.json \
  --format HTML --format JSON --format XML --out /report
```

- 初回は NVD のデータを取るので 20 分以上かかることがあります。その後 7 日以内にもう一度実行すれば数秒で終わります(security-lab `DependencyCheck/RUNBOOK.md` §0)。
- **分類の規則**。CVSS 7 以上を一つずつ、三つのどれかに決めます。
  - **修正**: バージョンを上げる。Spring Boot の BOM が決めたバージョンなら BOM を上げます。
  - **抑制**: 誤検知か、そのコード経路を使わない場合。`ops/dependency-check/suppression.xml` に理由と日付を残します。
  - **受容**: 日付を決めて見直します。
- 同じライブラリがすべてのサービスの jar に入っていると、同じ CVE がサービスの数だけ出ます。そのため JSON の報告書をパッケージ単位でまとめて数えます。
- **CI のゲートにするとき**(利用者が決めた後): Gradle プラグイン `org.owasp.dependencycheck`(12.1.0 以上)をルートに置き、`dependencyCheckAggregate` を使います。
  - 最初は `failBuildOnCVSS = 11`(失敗させない)で報告書だけ出します。抑制ファイルが安定したら 9 → 7 に下げます。
  - NVD キーは CI の秘密の値で渡し、NVD のデータディレクトリはキャッシュします。一つのキーで複数のビルドが同時に動くと 403 を受けます。

#### P1 初回チェックの結果 (2026-12-24)

Dependency-Check 13.1.0、NVD キーあり(初回 29 分)。対象はサービスの jar 16 個と `frontend/package-lock.json`。Sonatype OSS Index はトークンがなく無効だった(NVD · npm audit のみ反映)。

- **初回の結果**: 脆弱性のあるパッケージ 63 個、パッケージ · CVE の組み合わせ 434 件(CVSS 9 以上 55 · 7 以上 177)。多くは名前の似た別製品の CVE が付いた誤検知だった。
- **修正**(ルート `build.gradle` の `ext` で BOM の版を上書き。Boot を上げて BOM がこれ以上を選ぶようになったら消す):

| ライブラリ | 前 → 後 | 理由 |
|---|---|---|
| Tomcat(embed) | 10.1.55 → 10.1.63 | CVE 19 件(9.8 を含む)、10.1.58 で修正 |
| Netty | 4.1.135 → 4.1.142 | CVE 27 件、4.1.137 で修正 |
| PostgreSQL JDBC | 42.7.11 → 42.7.15 | CVE-2026-54291 チャネルバインディングの格下げ |
| FreeMarker | 2.3.34 → 2.3.35 | CVE-2026-84939 パストラバーサル(eureka ダッシュボード) |
| axios(frontend) | 1.20.0 → 1.23.0 | GHSA-6746-99mh-37fc |

- **抑制 · 受容**(`ops/dependency-check/suppression.xml` — 項目ごとに理由 · 日付):
  - 誤検知: reactor-netty · grpc-netty-shaded 自身の版を Netty の CPE と比べたもの(grpc 同梱の Netty は 4.2.16)、CVE-2018-1258(Framework 5.0.5 専用)、MongoDB · Prometheus · Elasticsearch の**サーバー**の CVE がクライアントライブラリに付いたもの。
  - 該当なし: Kotlin のビルドキャッシュ(CVE-2026-53914)、Python の protobuf(CVE-2026-0994)、非同期 HttpClient 専用(CVE-2026-71290 — コードに非同期クライアントはない)。
  - 該当なし: log4j-api · log4j-to-slf4j の CVE 3 件 — 配布 jar に log4j-core はない(ログは logback)。
  - 受容(2027-03-31 まで): httpcore5 5.3.6 の応答パーサの DoS 2 件 — 相手は内部の eureka · config サーバーだけで、httpclient5 5.5 に縛られている。
  - ルールは `filePath` で掛ける。Boot jar の内側の jar(`BOOT-INF/lib/…`)は packageUrl が空で、packageUrl のルールは一つも当たらなかった。
- **公開版では直せないもの**: Spring Framework 6.2.19(→ 6.2.20) · Spring Cloud Config 4.3.4(→ 4.3.5) · Gateway 4.3.5(→ 4.3.6) · Commons 4.3.3(→ 4.3.4)。Maven Central の 3.5 / 2025.0 系列の最新公開版が今の版のまま(Boot 3.5.16 · Cloud 2025.0.3)。抑制せず報告に残し、Spring Boot 4 への移行([docs/104](104-spring-boot-4-upgrade-plan.md))で解消する。(🕰️ 2026-12-27: 作業ブランチは Boot 4.2.1 · Cloud 2026.0.1 にマージ済み — この行の版番号はその前の値。マージ後に再スキャンした結果はこの文書にまだ無い。)
- **記録だけして残したもの**:
  - react-router 6.30.6 — v6 の最新版で、直すには v7 へ上げる必要がある。該当するのは SSR(使っていない) · リダイレクト · ブラウザ側の CPU。
  - swagger-ui webjar 5.32.2 に同梱の DOMPurify — クラスターでは springdoc を切っている(k8s/10、docs/57 §12)。webjar 5.36.0 は Boot 4 のときに一緒に上げる。
- **npm の開発ツール側**(cross-spawn · websocket-driver · webpack-dev-server · ws · body-parser · http-proxy-middleware · html-minifier-terser · uuid · domutils): webpack の開発サーバー · ビルドだけで使い、本番のバンドルには入らない。優先度を下げてそのままにする。(🕰️ 2026-12-29: 大半は直した — 下の節。)
- **直したあとに再実行した結果**: パッケージ 63 → 41 個、組み合わせ 434 → 106 件(CVSS 9 以上 10 · 7 以上 46)、抑制 209 件。残る CVSS 7 以上は Spring 系 · npm の開発ツール · 上の 2 件だけ。バックエンドのテスト 3,744 件 · frontend のテスト 1,167 件が通り、frontend のビルドも通った。

#### Dependabot アラート 46 件の確認 (2026-12-29)

46 件(重大 3 · 高 18 · 中 21 · 低 4)はすべて `frontend/package-lock.json`。本番イメージは nginx と静的ファイルだけなので、Node でしか使わないパッケージは本番で実行されない。ブラウザのバンドルに入るのは `react-router` の 4 件だけ。

- **修正 31 件**: バージョン範囲の中で更新した(`cross-spawn` · `ws` · `semver` · `qs` · `terser` · `postcss-selector-parser` · `fast-uri` · `body-parser` · `http-proxy-middleware` · `serialize-javascript`)。`websocket-driver` は `sockjs` が `^0.7.4` を要求するため、`package.json` の `overrides` で 0.8.3 を使う。`sockjs` が 0.8 を受け入れたら消す。公開から 7 日たった版だけを選んだ(`npm update --before`)。`ops/dependency-check/baseline.txt` からも直した 12 行を消した。
- **修正 — `react-router` 4 件**(2026-12-30、6.30.6 → 7.18.8): 画面の動きは 6 と同じに保った。Chrome で二つのビルドを並べ、十の場面(ホーム · 一覧のフィルターと戻る · 商品 URL の置き換え · 遅延ロード · ログイン後の復帰 · Stripe · PortOne からの復帰 · 404)を模擬サーバーで比べ、結果は同じだった。実際の決済会社を通した確認はまだ。
  - 7 は URL の変更を `startTransition` で包む。そのままだと遅延ロードの画面どうしを移るとき、前の画面が何の表示もなく残る。`RouterProvider` の `useTransitions={false}` で切った。
  - `StripeReturn` · `PortOneReturn` は、URL から決済 id が**消えたのを確かめてから**支払い済みを知らせる。以前は消すよう頼んだ直後に知らせていたため、その間に画面が作り直されると確認リクエストが 2 回出た。
  - Jest 27 は `exports` を読まないため、`react-router/dom` のパス対応と `TextEncoder` のグローバルを足した。
- **残す — ビルド · テストの道具 11 件**: `domutils` 6 · `css-what` 3 · `uuid` · `@tootallnate/once`。上位の道具が古い版を要求していて、入力はこのリポジトリのファイルだけ。

### P2 SBOM 監視 (CycloneDX + Dependency-Track)

P1 はその時点の写真です。Dependency-Track は、**配備した構成に後から新しい CVE が付くこと**を知らせてくれます。

1. SBOM を作ります。Gradle プラグイン `org.cyclonedx.bom` をサービスに適用し、`./gradlew cyclonedxBom` を実行します。フロントは `npx @cyclonedx/cyclonedx-npm --output-file bom.json` です。
   - プラグインの追加はビルドの変更なので、別のコミットで `:common:test` と全体のビルドを確認してから入れます。
2. Dependency-Track は**ホストで** Docker Compose で起動します(security-lab `dependency-track/RUNBOOK.md`)。実習クラスターの資源を使わないためです。
   - 管理者パスワードは初回ログインで変え、0600 ファイルに置きます。
   - API キーは SBOM の取り込み専用チームに最小権限(`BOM_UPLOAD`)で作ります。
3. サービスごとにプロジェクトを一つ作り、バージョンはイメージのタグ(コミットハッシュ)にします。本番に出したタグだけを上げれば、「今本番にあるもの」を基準に見られます。
4. 完了の確認: わざと古いバージョンを入れた SBOM を一つ試験用プロジェクトに上げ、脆弱性が出るかを見ます。

### P3 基準との照合 (ASVS・Top 10)

- **ASVS 5.0 Level 2** を基準にします(security-lab `ASVS/RUNBOOK.md`)。決済と個人情報を扱うので L1 では足りず、L3 は一人運用には過剰です。
- 章ごとに合格・不合格・該当なしを書き、根拠として文書番号かテストクラスを書きます。不合格の項目は P4 の試験番号か課題に回します。
- §1 の Top 10 の表はこの段階でもう一度埋めます。判定の根拠は 2025 年版の原文(`Top10/2025/docs/`)です。
- 結果はこの文書の付録として付けます(付録 A — 最初の照合の後に作成)。

### P4 動的点検 (WSTG 点検表 + Nettacker)

**自動スキャンは広く浅く、手作業の試験はこのシステムの危ないところを深く**見ます。手作業の試験が本体です。

**4-1 自動スキャン (Nettacker)** — security-lab `Nettacker/RUNBOOK.md` §3。

```bash
nettacker -i localhost -g 8000 -t 2 -w 0.2 \
  -m http_status_scan,server_version_vuln,http_cors_vuln,http_options_enabled_vuln,clickjacking_vuln,content_security_policy_vuln,content_type_options_vuln,strict_transport_security_vuln,ssl_weak_version_vuln,ssl_weak_cipher_vuln \
  -o build/sec/nettacker-gw.json
```
- モジュール ID は、security-lab の写しの `nettacker/modules/{scan,vuln}/*.yaml` のファイル名に `_scan`・`_vuln` を付けたものです(✅ ファイルの存在を確認)。インストールしたバージョンで `nettacker --show-all-modules` でもう一度確認します。
- `--profile all` と `brute` プロファイルは使いません。ログインの試行を大量に送り、試験アカウントがロックされます。
- 対象行に実習のアドレスだけがあるかを報告書で確認します。

**4-2 手作業の試験の点検表** — security-lab の写しの WSTG(`wstg/document/`、章の構成が 4.2 版と違います — インジェクションは `INJT`、API は `APIT`)の番号に基づきます(✅ 番号はファイルで確認)。結果は合格・発見・該当なしで書きます。

| # | WSTG | このシステムでやること | 既存の回帰テスト |
|---|---|---|---|
| 1 | ATHZ-04 · APIT-02 (IDOR・BOLA) | A のトークンで B の注文・カート・配送先・レビュー・クーポン・チャットルームの ID をパス・クエリ・本文に入れてみます。Swagger(docs/api)のすべての `{id}` エンドポイントが対象です | `OrderOwnershipTest`、`CouponApplyOwnershipTest` |
| 2 | ATHZ-03 · APIT-04 (権限昇格・BFLA) | 一般ユーザーのトークンで管理 API(クーポン発行、送り状登録、商品修正)を呼びます | docs/27 §5〜6 |
| 3 | INJT-16 · APIT-07 (Mass Assignment) | 会員情報の修正・注文作成の本文に `role`・`price`・`userId`・`status` を入れてみます | (なし → 発見したら追加) |
| 4 | SESS-10 · SESS-06 (JWT・ログアウト) | `alg` の変更、署名の削除、期限切れのトークン、別サービス用の audience、ログアウト・失効後の再利用 | docs/41 章 9 |
| 5 | ATHN-02 (ロック) | 5 回失敗 → ロック、15 分後に解除、IP ヘッダー(`X-Forwarded-For`)を変えても回避できないか | `CustomUserKeyResolverTest` |
| 6 | BUSL-04 · 05 · 10 · 11 (タイミング・回数・決済・在庫の拘束) | 同じクーポンの同時 2 回適用、決済金額の改ざん(docs/35 の経路)、在庫 1 個への同時注文、注文取消後のクーポン返還の二重化 | (発見したら追加) |
| 7 | INJT-01 (SQL インジェクション) | 検索・並べ替え・フィルターのパラメーター(`sort`、`q`、カテゴリー)にペイロードを入れてみます。並べ替えの列を文字列で受け取るところが特に危険です | (なし) |
| 8 | BUSL-08 · 09 · ATHZ-01 (ファイルアップロード・パス) | レビュー・商品画像に `../` のファイル名、二重拡張子、SVG 内のスクリプト、画像に偽装した HTML、大きなファイル (`ImageService`・`FileUtil`・`ImageUploads`) | (確認が必要) |
| 9 | INJT-23 (SSRF) | 利用者が URL を入れるところがあるかを全数確認します。配送照会の URL はサーバーが作っているかを確認します(`CarrierTrackingUrlTest`) | `CarrierTrackingUrlTest` |
| 10 | CLNT-01 (XSS) | レビュー・チャットのメッセージ・商品の問い合わせに格納型 XSS、CSP が防ぐかをブラウザのコンソールで見ます | (なし) |
| 11 | ERRH-01 (エラー処理) | 不正な JSON・大きな本文・存在しないパスで、エラー本文にスタック・クラス名・SQL が漏れないか (A10) | (なし) |
| 12 | CRYP-01 · CONF-06 (TLS・HSTS) | ゲートウェイとイングレスの TLS バージョン・暗号スイート、応答のセキュリティヘッダー | フロントの nginx 設定 |
| 13 | APIT-06 (レート制限・資源消費) | 重い API(検索・オートコンプリート・SMS 送信・パスワード再設定メール)を連続で呼びます。SMS は実習の `notification.sms.provider` が `logging`(既定値、実際には送らない)であることを先に確認します | docs/27 §10 |
| 14 | BUSL-07 · A09 (誤用への防御・検知) | 1〜13・15 を行う間、セキュリティアラートのメール・Grafana に**何が見えたか**を書きます。何も見えなかった攻撃は、それ自体が発見です | `SecurityAlertDigestTest` |
| 15 | ATHZ-05 (OAuth) | ソーシャルログインの `state`・PKCE・リダイレクト URI の検証、認可コードの再利用。実習では提供者側にリクエストを送らないよう、コールバックだけを偽造してみます | docs/27 付録 2 |

- **発見が出たら** docs/41 の形に従います。再現手順 → 根本原因 → 修正 → **同じ形の回帰テスト**の順で、docs/27 に番号を続けて付けます。
- 攻撃ペイロードは security-lab `api-security-lab/VULNERABILITY-SCENARIOS.md` と WSTG の本文から取ります。

### P5 結果の統合 (DefectDojo)

- ホストで Docker Compose で起動します(security-lab `DefectDojo/RUNBOOK.md`)。プロダクトは `ecommerce-msa` 一つ、エンゲージメントは段階ごとに一つ置きます。
- 取り込み形式(DefectDojo のパーサーがあることを `dojo/tools/` で ✅ 確認):

  | ツール | 形式 |
  |---|---|
  | Dependency-Check | XML |
  | Dependency-Track | FPF(エクスポート JSON) |
  | Nettacker | JSON |
  | CycloneDX | SBOM |
  | npm audit | JSON (`npm audit --json`) |
- 手作業の試験(P4-2)の発見は手で登録します。直したコミットのハッシュと回帰テストの名前を残します。
- 一人運用で DefectDojo が重ければ、この段階は **docs/27 の表一つで代えても**かまいません。P1・P4 が終わってから決めます。

### P6 WAF の試行 (Coraza + CRS、実習のみ)

- どこに置くか: Traefik の前です。Traefik 用の Coraza は WASM プラグイン(`coraza-http-wasm-traefik`)ですが、security-lab `coraza/RUNBOOK.md` はこれを **experimental** に分類しています。そのため実習専用で始めます。
- 設定:
  - 開始は必ず `SecRuleEngine DetectionOnly`、CRS のパラノイアレベル 1(`tx.blocking_paranoia_level=1`)です。
  - 観察だけなら `tx.detection_paranoia_level=2` にします(security-lab `coreruleset/RUNBOOK.md`)。
- 誤検知を探す:
  - 合成顧客ジャーニー(docs/133)と e2e 試験を回しながら、監査ログのルール ID を集めます。
  - 正常な流れが引っかかったルールは、エンドポイントごとの例外にします。決済のコールバック、JSON 本文の HTML のレビュー、検索語の引用符が引っかかりやすいところです。
- 遅延を測ります。同じ負荷を WAF なし・ありで二回回し、p95 を比べます(docs/92 の方式)。
- 遮断(`On`)に切り替えること、本番に置くことは**利用者が決めます**。今の本番は前段に Cloudflare があり、重なる部分があります。
- 終わったらプラグイン・ミドルウェアを実習から取り除きます。残しておくと、ほかの実習(負荷試験)の数字が変わります。

### P7 LLM・秘密管理の点検 (文書)

- **LLM Top 10 2025**(security-lab `llm-top-10/2_0_vulns/translations/`)で AI 検索計画([docs/103](103-ai-search-plan.md))を見ます。機能はまだ作っていないので、設計に対する点検です。
  - 商品説明・レビューを通じた間接プロンプトインジェクション
  - 出力を HTML にそのまま入れること
  - 埋め込みストアでのほかの利用者のデータの露出
  - コストの消費(LLM10)
- **秘密の経路**(WrongSecrets の観点): 秘密が流れうる経路を全数確認します。
  - コンテナの環境変数(`envFrom`) → `/proc/*/environ`
  - actuator `env`
  - イメージのレイヤー
  - ログ
  - CI の成果物
  - SOPS の平文の一時ファイル
  
  すでに防いだものは根拠を書き、空いているところは docs/134(秘密の交換)につなげます。

## 4. 後片付け (各段階の終わり)

- 試験アカウントを片付けます。ops/48 で作ったアカウントは `./ops/48-bulk-users.sh purge` で消します。A・B・管理者はメールの接頭辞(`sectest+`)で印を付けておき、消す方法は初回の実行時に決めてここに書きます。ops/30 は作成・再設定・有効化だけで、削除はしません。パスワードファイルは `shred -u` で消します。
- ホストの Docker を片付けます(DefectDojo・Dependency-Track・Nettacker)。ボリュームにスキャン結果が残るので、報告書を移してから各ランブックの「後片付け」の節で消します。
- 報告書(`build/odc-reports`、`build/sec/`)はコミットしません。実習のアドレスと内部の名前が入っています。要約だけをこの文書と docs/27 に移します。
- 実習の状態を P0 の 6 番の基準と比べます(5xx の割合、`ops/75 status`)。

## 5. 決定 (ユーザー 2026-12-25 — 「CI のセキュリティゲート、DefectDojo、WAF、amass を導入する」)

| 決定 | 何をしたか | 状態 |
|---|---|---|
| 1. NVD API キー | 発行(2026-12-24) — `~/.ecommerce-msa/odc.properties`(0600) | ✅ |
| 2. P1 を CI に | `.github/workflows/security-scan.yml` — 毎週月曜 05:30 UTC · 依存関係を触る PR · 手動。ゲート `ops/dependency-check/gate.py`: **基準一覧(`baseline.txt`)にない CVSS 7 以上**なら失敗、基準の**期限切れ**でも失敗、もう出ない基準は通知だけ | ✅ 作成 · ✅ `NVD_API_KEY` をリポジトリのシークレットに(2026-12-29) |
| 3. DefectDojo | `ops/81-defectdojo.sh`(up · status · token · import · down · purge) — このホストだけ、Web は 127.0.0.1、秘密の値は生成して 0600 のファイルに | ✅ 起動 · 依存関係チェック 334 件 · npm audit 37 件を投入 |
| 4. WAF | 実習: OWASP CRS プロキシ(検知だけ) — §5-1。本番: 前にある Cloudflare の WAF を使う — §5-2 | 🧪 実習 · ⏳ 本番(ユーザー、Cloudflare ダッシュボード) |
| 5. amass | `ops/tools/amass-passive.sh <ドメイン>` — パッシブ列挙だけ(能動 · 総当たりの引数を受けない)、許可一覧に書いたドメインだけ、結果はリポジトリの外 | ✅ 作成 · ⏳ 最初の実行(ユーザー — ドメインが外部の情報源に渡る) |

- **ゲートの基準一覧(17 行、2026-12-29 に減らした)**: Spring 系の 23 行は Boot 4 で解消したので消した(Framework 7.1.1 · Cloud 5.1.1 — 報告書で 0 件)。残りは npm の開発ツール — 本番バンドルにない(期限 2027-06-30)。誤検知 · 該当なしはここではなく `suppression.xml`。
- **キーの名前の規則**: Boot jar の内側の jar は packageUrl が空なので **内側の jar の名前**(版番号を外す)で数える — 外側のサービス名で数えると同じ Netty の CVE がサービスの数だけ別の行になる。
- **最初の CI 実行 2 回が失敗した理由(2026-12-28 · 12-29)**: ① キーがなく NVD が 429 を返した → キーを登録。② Maven Central の照会が時間切れになり終了コード 14 → `--disableCentral`(jar 内の情報で識別する)。③ その報告書をゲートにかけると新規 97 件 — すべて誤検知: Boot 4 のモジュール `spring-boot-netty` · `spring-boot-reactor-netty` · `spring-boot-mongodb`(· `spring-boot-data-mongodb`) の版 4.2.1 を Netty · MongoDB サーバーの版と読んだ(実際の Netty 4.2.22 は 0 件) → `suppression.xml`。NVD のデータはゲートより先に保存する — ゲートが赤くても次の実行が最初から取り直さない。
- **CI のシークレット**(2026-12-29 登録、キーを替えるとき): `gh secret set NVD_API_KEY < キーだけを入れたファイル` — コマンドライン · シェル履歴に値を残さない。ワークフローはキーをランナーの一時ディレクトリのファイルだけで渡す。
- **DefectDojo の最初の一回(ユーザー)**: `docker compose -p defectdojo logs initializer | grep 'Admin password'` で admin のパスワードを見てログインし、変える。上げ直し: `./ops/81-defectdojo.sh import odc build/odc-reports/dependency-check-report.xml 2026-12`(同じエンゲージメント · 同じ種類なら再インポート — 消えたものは閉じられる)。
- **amass の最初の実行(ユーザー)**: `./ops/tools/amass-passive.sh <本番のルートドメイン>` → 最初の一回は許可一覧に yes。結果は `~/.ecommerce-msa/amass/<ドメイン>/<時刻>/names.txt` — 知らない名前(消したつもりのデモ · 古いサーバー)を docs/27 の表に書く。次からは同じコマンドが前回との差を数える。

### 5-1. WAF の実習での試行 (2026-12-25)

- **どこに**: gateway-server の前の別プロキシ — `k8s-overlays/waf-trial`(OWASP CRS 公式イメージ 4.25 LTS · nginx · ModSecurity v3)。最初に計画した Traefik 用の Coraza(WASM プラグイン)は **Traefik 3 から**なので、実習 · 本番の Traefik 2.11 には載せられなかった。お客様の経路(Ingress)は変えず、試行のリクエストだけがプロキシを通る(`ops/tools/waf-trial.sh` — 実習のコンテキストだけ受ける)。
- **設定**: `DetectionOnly` · 遮断パラノイア 1 · 検知 2 · 監査ログはヘッダ · 判定だけ(本文を残さない — ログイン · 決済の本文がログに載らないように)。
- **結果**(正常 10 · 攻撃 6、同じリクエストをゲートウェイ直接 · プロキシ経由で):
  - 応答コードは 16 個すべて直接と同じ — 検知モードなので何も止めない。
  - **攻撃 6 個すべて検知**: SQL インジェクション二つ(942xxx) · XSS(941xxx) · パストラバーサル(930xxx) · Log4Shell ヘッダ(944150) · コマンドインジェクション(932xxx)。SQL インジェクション · XSS はゲートウェイも 200 で答えた — サービスがパラメータ化クエリ · 出力エスケープですでに無害に扱う(WAF はその前の一層)。
  - **誤検知三つ**: ログイン(パスワードの引用符 → 942330 · 942370 · 932240) · レビューの HTML 本文(941320 · 942131 · 942134 · 932236) · 決済コールバック(950100 — 応答が 503 なので引っかかった **出力** のルール、リクエストの誤検知ではない)。遮断に進むならログイン · レビューのパスにそのルールの例外が先に要る — パスワード · レビュー本文は何でもありうる。
  - 🐛 port-forward の `Host: 127.0.0.1` がすべてのリクエストを 920350(数字 IP の Host)に引っかけた — テストは `Host: shop.lab` で送る。
  - **遅延**(同じ GET 200 回): 直接 p50 16.9 · p95 22.6ms → 経由 p50 22.3 · p95 27.4ms — **一層で約 5ms**。
- **判断**: 本番にクラスタ内 WAF は置かない — 前の Cloudflare が同じことをし(§5-2)、ここで見つけた誤検知三つ(ログイン · レビュー · 決済コールバック)をそちらのルールの例外に移す。
- 片付け: 実習のプロキシ(Deployment · Service)は試行の後に消した(2026-12-25、ユーザーの確認)。もう一度なら `ops/tools/waf-trial.sh apply`。

### 5-2. 本番の WAF — Cloudflare (ユーザー)

本番はすでに Cloudflare を通る。クラスタの中にもう一つ WAF を置くと遅延 · 誤検知の管理が増えるだけなので **Cloudflare の WAF を使う**。

1. ダッシュボード → ドメイン → **Security → WAF → Managed rules**: 無料プランでは `Cloudflare Free Managed Ruleset` が既定で有効 — 有効かを見る。
2. **Custom rules**(無料 5 個) — 実習で誤検知なしに引っかかったものだけ移す: 管理者パス(`/order-service/api/order/admin`)を国 · IP で絞る、スキャナーの User-Agent(`sqlmap` · `nikto` など)を止める。
3. **Rate limiting rules**(無料 1 個): ログイン(`/user-service/api/auth/public/signin` · `…/public/passkey/login`) — ゲートウェイの流入制限(docs/41)と重なるが、前で先に減らす。
4. 最初は動作を **Log**(有料)または **Managed Challenge** に — すぐ Block にしない。一週間 **Security → Events** で引っかかった正常なリクエストを見る(決済コールバック · 検索語の引用符 · レビューの HTML — 実習の誤検知候補と同じ)。
5. 決済代行のコールバック(Stripe の Webhook)はカスタムルールで **Skip** にして外す — 止まると決済の確定が遅れる。

## 参考

- security-lab の各フォルダの `RUNBOOK.md`(韓国語): DependencyCheck · dependency-track · DefectDojo · Nettacker · coraza · coreruleset · ASVS · Top10 · wstg · llm-top-10 · wrongsecrets
- [docs/27 セキュリティレビュー](27-security-review.md) · [docs/41 API セキュリティ点検](41-api-security-applied.md) · [docs/134 秘密の交換](134-secret-rotation-runbook.md) · [docs/133 合成顧客ジャーニー](133-daily-synthetic-customer-journey.md)
