# 134. 秘密の交換ランブック — キーごとの替え方 · 替えてはいけないキー · 漏れたとき

> 🌐 日本語

作成 2026-12-23(ユーザー — 「文書を全部調べてランブックのないものを全部埋めて」) · 状態 ✅ §3-1 · §3-2 · §3-3 は実習で試したコマンド · ⚠️ は実習で未検証
関連: Secret を暗号文に — [docs/57 §24](57-remaining-priorities.md) · JWT キーリング — [docs/68 §17](68-refresh-token-rotation.md) · 履歴に漏れた秘密 — [docs/30](30-git-history-secret-exposure.md) · 決済プロバイダーのキー — [docs/49](49-payment-providers.md)

## 0. いつこの文書を開くか

| 状況 | すること | 節 |
|---|---|---|
| `./ops/62-secrets-sops.sh rotation` に ⏰(90 日) | そのキーの行を §2 の表で探してそのとおりに | §1 · §2 |
| 値が漏れた疑い(ログ · 会話 · コミット · 画面共有 · ノート PC の紛失) | **まず §4** — 替えてはいけないキーかを見る。違えば §1 · §2 をすぐに | §4 · §1 |
| プロバイダーがキーを失効 · 強制交換した | 旧値はもう死んでいる — 新しい値で §1 を急ぐ(その機能はすでに止まっている) | §1 |
| 運用者 · 機械が替わる(アクセスしていた人が去る) | age の受け取る人を替え(`ops/62 init` → `updatekeys`)、その人が見たことのある値を §2 の順に | docs/57 §24 · §2 |

**先に知っておくこと**

- 本番の Secret は `ecommerce/ecommerce-secrets` 一つ。Java サービス 14 個が `envFrom` で**キーを全部**環境変数として受ける — Secret を替えても**再起動するまでは旧値で動く**(起動時に読んだ値)。逆に、再起動していないポッドが残っていれば、そのポッドは旧値を持っている。
- リポジトリの原本は暗号文 `k8s/20-secret.enc.yaml`(SOPS + age, docs/57 §24)。本番に適用するのは **`ops/62 apply` だけ**で、本番ノードでユーザーが行う。`apply` は再起動しない — そのキーを使うサービスは別に再起動する。
- 値は画面 · 会話 · コミット · コマンドライン引数に置かない。スクリプト(ops/36 · 46 · 59 · 62)は長さ · 指紋の先頭 12 文字だけを出力する。

## 1. 共通の順序 — 外部 API キー · パスワードを一つ替える(本番ノード、ユーザー)

```bash
./ops/62-secrets-sops.sh drift                        # 0 = 暗号文と本番が同じ。違えば from-cluster から(docs/57 §24-2)
# ① プロバイダーのコンソールで新しい値を作る — 旧値はまだ消さない(両方通る間に替える)
./ops/62-secrets-sops.sh decrypt                      # 平文 k8s/20-secret.yaml(0600)
#   エディタでそのキーの一行だけ直す — 値を echo · cat しない。キーを足すときは stringData ブロックの中に(ファイル末尾 X, docs/57 §24-1)
./ops/62-secrets-sops.sh encrypt                      # 往復確認のあと暗号文を替える
EXPECT_CHANGED="STRIPE_SECRET_KEY" ./ops/62-secrets-sops.sh apply   # 変わるキーの名前を言わないと適用されない
kubectl -n ecommerce rollout restart deploy/order-service && kubectl -n ecommerce rollout status deploy/order-service
# ② その機能を実際に一度使う(決済テスト · メール一通 · アップロード一つ)。DB · Redis · Mongo なら ./ops/27-check-secret-drift.sh
# ③ プロバイダーのコンソールで旧値を失効させる → 暗号文をコミット · push → 平文は他の ops が読むときだけ残す
```

- 順序が大事な理由: **新しい値を作る → 適用 · 再起動 → 確認 → 旧値の失効**。旧値を先に消すと、再起動が終わるまでその機能が止まる。
- 旧値と新しい値が同時に通らないところ(§2 の「途切れ」列)は、替えた瞬間から再起動が終わるまでその機能が失敗する — 空いている時間に。

## 2. キーごと — 誰が使うか · 替え方 · 途切れ

「使うところ」は設定ファイルでそのキーを実際に読むサービス(`envFrom` なのでマニフェストだけ見ると 14 個全部が受ける)。このサービスだけ再起動すればよい。

| キー | 使うところ | 替え方 | 途切れ · 注意 |
|---|---|---|---|
| `LOCAL_DB_PASSWORD` | cart · catalog · chat · coupon · delivery · notification · order · pay · user | `ops/01-rotate-db-password.sh`(docs/13 §1) → §1 の apply → 再起動 | 替えたあと新しい接続だけ新しい値 — 旧接続はそのまま。再起動前のポッドが接続を新しく張ると失敗。Redis とは 2026-11 に分離済み |
| `SPRING_DATA_REDIS_PASSWORD`(+ `redis/redis-auth`) | Redis を使うサービス 12 個 | **`ops/36-rotate-redis-password.sh`** — クラスタに直接書く。終わったら `from-cluster` → `encrypt` で暗号文にも | サービスの再起動は途切れなし(Redis が両方の値を受ける)。最後の Redis 再起動で数秒。§3-2 |
| `JWT_SIGNING_KEYS` · `JWT_ACTIVE_KID` | user · gateway · chat | **`ops/46-rotate-jwt-key.sh`** add → activate → 30 日後 retire(docs/68 §17)。終わったら `from-cluster` → `encrypt` | ログアウトなし(§3-1)。⚠️ 本番の暗号文にはまだこの二つのキーがない — 本番は legacy(`JWT_SECRET_KEY`)一つで署名中。最初の `add` がリングを初めて作る |
| `JWT_SECRET_KEY` · `TOTP_ENCRYPTION_KEY` · `SMS_CODE_PEPPER` | user · gateway · chat / user / notification | **替えない** — §4 | 替えると 2FA · 復旧コード · 電話番号の確認が壊れる |
| `LOCAL_KEY_STORE_PASSWORD` · `LOCAL_KEY_PASSWORD` · `KAFKA_SSL_*_PASSWORD` | Java サービス全部(ストアを開く) | **`ops/59-rotate-store-password.sh`** check → apply → 一日後 cleanup | 本番に一度適用した(2026-10-25、コピーの整理 10-26 — docs/57 の冒頭)。実習チェックリスト ⑨(docs/96 §14)はまだ。戻しは `rollback` |
| `AMAZON_ACCESS_KEY` · `AMAZON_SECRET_KEY` | catalog · user(画像アップロード) | IAM ユーザーに**二つ目のアクセスキー**を作って §1 → 確認後に旧キーを無効化 → 数日後に削除 | なし(IAM ユーザーはキーを二つまで持てる) |
| `STRIPE_SECRET_KEY` | order | ダッシュボードで新しいキー(旧キーをすぐ消さない) → §1 | なし |
| `STRIPE_WEBHOOK_SECRET` | order | ダッシュボードでエンドポイントの秘密を交換(roll)し、**旧秘密の期限を遅らせる** → §1 | なし — 交換中 Stripe は v1 署名を複数送り、検証器は一つ合えば通す(`StripeWebhookVerifier`) |
| `PORTONE_V2_API_SECRET` · `PORTONE_V2_WEBHOOK_SECRET` | order | コンソールで新しいキー → §1 → 旧キーの失効 | ⚠️ 実習で未検証 |
| `PORTONE_V2_WEBHOOK_SECRET` | order | コンソールで新しい秘密 → §1 | ⚠️ 検証器は秘密を一つしか受けない — 替えた瞬間から order の再起動が終わるまで届く Webhook は署名失敗(プロバイダーが再送すればそのとき通る)。決済の少ない時間に |
| `PAYPAL_CLIENT_SECRET` | order | アプリ設定で新しい秘密 → §1 | ⚠️ 実習で未検証 |
| `OAUTH2_*_CLIENT_SECRET` | user(ソーシャルログイン) | 各プロバイダーのコンソールで新しい秘密 → §1 | そのプロバイダーでログインする人だけ、再起動の間 |
| `MAIL_USERNAME` · `MAIL_PASSWORD` | notification | メールアカウントのアプリパスワードを新しく → §1 → 旧いものを失効 | 再起動の間のメール送信だけ |
| `SOLAPI_API_KEY` · `SOLAPI_API_SECRET` | notification | コンソールで新しいキー → §1 | `SMS_PROVIDER=solapi` のときだけ使われる |
| `DELIVERY_17TRACK_API_KEY` | delivery | コンソールで新しいキー → §1 | 再起動の間の追跡照会だけ |
| `SPRING_DATA_MONGODB_PASSWORD` · `SPRING_DATA_MONGODB_CLIENT` | chat · Mongo バックアップ CronJob | Mongo でユーザーのパスワードを替えて §1 → `ops/27` | DB と同じ — 旧接続はそのまま、新しい接続だけ新しい値 |
| `LOCAL_ELASTICSEARCH_*` | catalog | ES ユーザーのパスワード → §1 | 本番(OCI)には ES がない(実習 · デモだけ) |
| `DELIVERY_KOREAPOST_SERVICE_KEY` | **なし** | 本番の暗号文にだけあり、読むコードがない — 交換ではなく削除の候補(§7) | — |

## 3. 実習で試した交換(2026-12-23, server-node · アプリ 17 個)

### 3-1. JWT 署名キー — `ops/46` (✅)

```bash
./ops/46-rotate-jwt-key.sh status                      # 署名 demo1 · 知っているキー legacy demo1
./ops/46-rotate-jwt-key.sh add k20261223              # 1 分 12 秒 — 三サービスを再起動、署名はそのまま
sleep 30; ./ops/46-rotate-jwt-key.sh status            # ✅ が出るまで(下の落とし穴)
./ops/46-rotate-jwt-key.sh activate k20261223         # 1 分 17 秒
./ops/46-rotate-jwt-key.sh retire demo1               # 拒否: 「切り替え後 30 日が経たなければならない」 — 正しい
./ops/46-rotate-jwt-key.sh retire demo1 --force       # 実習なので強制(キーが漏れたときだけ) — 1 分 12 秒
```

- **ログアウトなし**: 交換前に受け取ったトークンで 1 秒ごとに API を呼んだ — `add` · `activate` の間 **314 回すべて 200**。`activate` 後の新しいログインは新しいキー(`kid=k20261223`)で署名され、旧キーのトークンも 200 のまま。
- **強制退役**: 旧キーのトークンが 401 に変わった。gateway のポッドが旧 · 新に混ざった **22 秒**の間は 401 · 200 が交互に出て、その後はずっと 401。新キーのトークン · 新しいログインは 200。
- 🐛 **落とし穴 — `add` 直後の `status` が ⚠️**: 「今の Secret をまだ読んでいないサービス: gateway-server user-service」。`rollout status` は新しいポッドが準備できたら終わるが、旧ポッドは終了猶予(30 秒)の間一覧に残る — スクリプトはそのポッドも数える。このとき `activate` は**拒否する**(安全な側)。30 秒ほど後に `status` が ✅ になってから `activate`。

### 3-2. Redis のパスワード — `ops/36` (✅、修正)

- **一回目(13 分 17 秒) — 見つけたもの**: サービス 17 個の再起動 · Redis の再起動 · `ops/27 --only redis` 通過。ところが同じ `redis-auth` を読む **`redis-ha-a` · `redis-ha-s` · `cache-redis-0` は Secret の新しい値を拒否した**(`WRONGPASS`)。スクリプトが旧 `redis` 一つにだけ新しいパスワードを足し、それだけを再起動していた — 残りは起動時に受けた旧値で動き続ける。サービスを redis-ha に移すか、キャッシュシャードを有効にした瞬間、またはそのポッドが再起動した瞬間に認証が壊れる(本番の k8s/90 にも `cache-redis-0` がある)。
- **修正**: `redis` 名前空間で `redis-auth` を読む Deployment · StatefulSet を**すべて**探す。① データのポッドごと(StatefulSet はポッドごと)に新しいパスワードを足し、新しい値で PING — 一つでもだめなら Secret を替えない。④ データの Redis を再起動し、センチネルは最後(再起動した側は新しい値だけ、まだの側は両方受けるので複製 · 監視が続く)。レプリカ 0 は飛ばす。テスト `RedisPasswordRotationScriptTest` 7。
- **二回目(13 分 25 秒)**: 四つの Redis すべてが Secret の新しい値で `OK PONG`。ところが今度は**お客様の検索が 42 秒間 404 · 503** — eureka-server の再起動の約 26 秒後から。eureka が一つだけなので再起動直後は登録が空になり、それを取得した gateway が経路を失った(サービスが再登録して 67 秒で回復)。一回目はたまたま避けた。
- **修正**: Redis を使わないもの(eureka-server · config-server · frontend · metrics-agent · carrier-mock)は再起動しない(`SKIP_DEPLOYS`、空にすれば全部)。再起動は 17 → 12 個。
- **三回目(12 分 34 秒)**: 再起動 12 個、検索の途切れは最後の Redis 再起動の瞬間の 2 回(1,546 回中)だけ · 四つの Redis すべて新しい値で OK。
- **四回目 — Sentinel(2026-12-25、実習を切り替え後の状態にして)**: 直す前に考えていた「主の二重切り替え」より大きな問題が先に見えた。
  - 🐛 **アプリが Sentinel につながれないところだった** — アプリは Sentinel にも同じパスワードで聞く(`SPRING_DATA_REDIS_SENTINEL_PASSWORD`)。旧版は Sentinel に新しい値を足さず、③ で再起動したサービスが新しい値で聞いて拒まれるところだった(Sentinel は最後に再起動)。**修正**: ① で Sentinel 三つにも `ACL SETUSER default >新しい値` · `SENTINEL SET ecommerce auth-pass` · `SENTINEL CONFIG SET sentinel-pass`(Redis 7.4 で確認) — 一つでもだめなら Secret を替えない。結果: ③ の 12 個の再起動後、アプリ 7 個の Redis エラー **0**。
  - **主の二重切り替えの修正**: Sentinel が主を知れば ④ を 複製の再起動 → 複製がつながったか → `SENTINEL FAILOVER` → 旧主の再起動 → Sentinel を一つずつ。実習: 主の切り替え **一回**(a-0 → s-0、二つの Redis の役割を 1 秒ごとに見た記録)、④ 39 秒、アプリのエラー 0、`ops/27` 通過。最後に主は s-0 — 戻すなら静かな時間に `ops/75 failback`。
  - 🐛 再起動直後の複製を Sentinel が **10 秒ほど** 受けず、最初の FAILOVER が `NOGOODSLAVE` で拒まれた → 受けるまで聞き直す(`FAILOVER_WAIT`、既定 90 秒)。拒まれたまま止まれば主は再起動しない — `--finish` で続ける(実習ではそうして終えた)。
  - 🐛 切り替え後に複製として残った旧 `redis` を再起動すると **古いデータの主(old-master)** になった(docs/136 §3 の予測どおり) → Sentinel モードでは旧 `redis` を再起動しない(旧 · 新の値を両方受けたまま引退を待つ)。本番の旧 `redis` はもう 0 レプリカなので対象外。
  - テスト `RedisPasswordRotationScriptTest` 10(Sentinel の三つ +3)。

### 3-3. 資格情報が実際に通るか — `ops/27` (✅)

`./ops/27-check-secret-drift.sh --only redis` — 二回の実行後どちらも「通過 1 · 失敗 0」。値を比べず、その値で実際に接続してみる。

### 3-4. 本番で(2026-12-25) — 旧版が動き、復旧した

- **何が起きたか**: 本番ノードで「チェックアウトを上げてから `ops/36`」を一行ずつ(つなげずに)実行した。本番のチェックアウトは切り離した HEAD(detached)なので `git pull` が失敗したが、次の行がそのまま動いて**旧版の `ops/36`** が実行された(§5 の最後から二行目が禁じている、まさにその場合)。
- **結果**: Secret は新しい値に替わり、三つの Sentinel は新しい値を受け取らなかった。③ で cart · catalog · chat · order · user のロールアウトが失敗した — 新しいポッドが Sentinel に新しい値で聞いて拒まれた。**古いポッドが受け続けたので、お客様の経路は途切れなかった**(ローリングは新しいポッドが Ready になるまで古いポッドを落とさない)。
- **復旧**(ユーザー、本番ノード): ① 三つの Sentinel に新しい値を足す — ポッドの中で `ACL SETUSER default ">新しい値"`、値は標準入力で(コマンドライン · 画面に残さない)。`OK` が三回 → 待っていた新しいポッドが上がった。② チェックアウトを `git fetch` → `git checkout --detach origin/<デプロイ用ブランチ>` で上げる(切り離した HEAD では `git pull` ではない)。③ 新版の `ops/36` を `--dry-run` の後に最初から — すべて ✅。
- **学んだこと**
  - 本番に渡すコマンドのまとまりは **`&&` でつなぐ** — 前の段が失敗したら後ろが動かないように。この事故はスクリプトではなく、渡したコマンドの形から起きた。
  - 旧版が Secret だけ替えて止まったときの応急処置は上の ① 一つ(Sentinel に新しい値を受けさせる)。その後に新版を最初から回せば残り(`auth-pass` · `sentinel-pass` · 再起動の順)がそろう。
- **直後に `ops/27` が失敗**した(「Redis に届かない」)。`ops/75 status` では Redis は正常で、手で六回聞くと毎回答えが返った。探査ポッドの**最初の接続だけ**が拒まれたと見て(立ち上がったばかりのポッドのアドレスを NetworkPolicy がまだ知らない瞬間 — 確かめてはいない、実習では再現しなかった)、接続拒否なら 3 秒おきに五回まで聞き直し、失敗したら最後の原文を出すように直した。直した後は 通過 1 · 失敗 0 — 聞き直しが通したのかは分からない。
- **予定外の主の切り替えが一回**: `--dry-run` のとき主は `redis-ha-a-0` だったが、④ を始めるときは `redis-ha-s-0` だった(① ~ ③ の間に一度移った)。④ の切り替えで最後は `redis-ha-a-0`。原因は不明 — 実習で再現を試みた(§3-5)。

### 3-5. 予定外の主の切り替えを探す(2026-12-29 実習) — 再現せず、別のバグが見つかった

二つの Redis の役割と応答を 1 秒ごとに、Sentinel の記録とともに残しながら ① 〜 ④ を回した。

| したこと | 主 | 最も遅い応答 |
|---|---|---|
| ① 〜 ③(`--keep-old`)、ノード負荷 最大 4.1 | そのまま | 0.02 秒 |
| 直した版で ① 〜 ④ 全体(10 分 35 秒) | ④ の予定された一度だけ | 0.03 秒 |
| CPU 飽和 3 分(4 コアに負荷 31) | そのまま | 0.03 秒未満 |
| ディスク fsync 書き込み飽和 3 分 | そのまま | 0.03 秒未満 |

- **原因は依然として不明。** 「パスワードを入れる瞬間」も「再起動の負荷」もここでは主を動かせなかった。本番はノード構成 · CPU の種類が違うので、なかったこととは見なせない。再び起きたら `ops/36` が ③ の終わりに Sentinel の記録をその場で見せる。
- 🐛 **見つけたバグ — ① が Sentinel 同士の接続を切っていた。** Sentinel を一つずつ「新しい値を受ける + 新しい値でつなぐ」まで一度に替えたため、先に替わった側がまだ新しい値を知らない側に拒まれた。5 秒後に互いを `+sdown` と見なし、23 分以上戻らなかった(エラー応答は来続けるので接続を張り直さなかった)。`redis-sentinel-a-0` は `NOQUORUM`、Redisson を使う cart · chat · order は `SENTINEL SENTINELS command returns less than 2 nodes` で新しい Pod が起動できなかった(旧 Pod が受け続けた)。
- **修正**: 三つすべてが新しい値を受けるようにしてからだけ `auth-pass` · `sentinel-pass` を替え、三つが互いに見えるか(`SENTINEL CKQUORUM` 3)を確かめた後に Secret を替える。`--finish` も同じことをするので、すでに互いを見失った状態を戻せる(実習で三つがすぐ起動した)。試験 +3。
- 本番の 12-25 の交換は ④ で Sentinel をすべて再起動して終わったので、この状態は残っていないはず(本番で確認したわけではない)。⚠️ **この修正がない版の `ops/36` は回さない。**

## 4. 替えてはいけないキー — 漏れたとき

この三つは**何かを封じる根**である。値を替えると、それで封じたデータをもう開けない。定期交換の対象ではない(docs/57 §24-1)。

| キー | それで封じたもの | 替えると | 漏れたとき |
|---|---|---|---|
| `JWT_SECRET_KEY` | legacy 署名(本番はまだこれで署名) · 復旧コードの鍵(`auth.recovery-code.pepper` がなければ) · TOTP 専用キーがないときの TOTP 暗号化(`enc:j1:`) | すべての復旧コードが無効 · `enc:j1:` の TOTP を開けない | **値はそのままにして使わないようにする**: `ops/46 add` → `activate` → `retire legacy --force`(`JWT_ACCEPT_LEGACY=false` — legacy で署名されたトークンを拒否)。偽造トークンを防ぐのはこれ。復旧コードは DB のハッシュと一緒に漏れて初めて役に立つ — DB も漏れたならユーザーに復旧コードの再発行を案内 |
| `TOTP_ENCRYPTION_KEY` | DB の TOTP 秘密(`enc:k1:`, AES-256-GCM) | **2FA(TOTP)を有効にしたユーザー全員がログインできない** — 復号に失敗したら大きく失敗するようにした(`TotpSecretCipher`)。キーは一つしか受けない(キーリングなし) | キーだけ漏れて DB が安全なら替える必要はない(暗号文がなければ役に立たない)。**DB も漏れたなら**ユーザーに 2FA の再登録を案内する。キー自体を替えるには、先にコードが旧キー · 新キーを一緒に受けるようにする必要がある(§7) |
| `SMS_CODE_PEPPER` | 認証番号のハッシュ · user-service に保存された**電話番号の結合値**(HMAC(pepper, 番号)) | 進行中の認証番号が無効(数分) · **SMS 2FA を登録したユーザーの番号確認がすべて食い違う** | pepper だけでは番号はわからない(結合値と一緒に漏れて初めて逆算を試せる)。DB も漏れたなら SMS 2FA の再登録を案内 |

## 5. しないこと

- **平文の `kubectl apply -f k8s/20-secret.yaml`** — docs/49 の古い手順(SOPS 以前)。last-applied 注釈によって**クラスタにだけあるキーを消しうる**(2026-11-20、`SPRING_DATA_REDIS_PASSWORD` が消えかけた — docs/57 §24-1)。適用は `ops/62 apply` だけで。
- `sops -d … | kubectl apply` を手で — 同じ理由。`ops/62 apply` は先にクラスタと比べ、変わるキーの名前を求める。
- `TOTP_ENCRYPTION_KEY` · `SMS_CODE_PEPPER` を「定期交換」で替える · `JWT_SECRET_KEY` の値を消す · 替える(§4)。
- `ops/46 retire --force` を普段に — そのキーでログインしたユーザー全員が即ログアウトする。漏れたときだけ。
- 古い `ops/36`(2026-12-23 より前の版) — `redis-ha` · `cache-redis` があるクラスタでは、それらの Redis を旧値のまま残す。
- 2026-12-25 より前の版の `ops/36` を **Sentinel に切り替えたクラスタ(今の本番)** で — Sentinel に新しい値を入れないので ③ で再起動したサービスが主を見つけられない(§3-2 の四回目)。本番で回す前に本番のチェックアウトをこの版以上に。
- 値を会話 · コミット · コマンドライン引数 · `echo` で。確認は長さ · 指紋で。

## 6. 実習の記録(2026-12-23)

| 何を | 結果 |
|---|---|
| `ops/46` add · activate · retire(拒否の確認) · retire --force | 1 分 12 秒 · 1 分 17 秒 · 1 分 12 秒。旧トークン 314/314 が 200(交換中)、強制退役後 401(22 秒混在)。`add` 直後の `status` ⚠️ → 30 秒後 ✅ |
| `ops/36` 一回目(旧版) | 13 分 17 秒、途切れ: 最初の画面 2 回(frontend の再起動)。**redis-ha 二つ · cache-redis-0 が新しい値を拒否** → 修正 |
| `ops/36` 二回目(Redis 全部) | 13 分 25 秒、四つの Redis すべて新しい値で OK。**検索 42 秒 404 · 503**(eureka の再起動) → 修正 |
| `ops/36` 三回目(eureka などを飛ばす) | 12 分 34 秒、再起動 12 個。お客様経路のプローブ 1,546 回のうち検索 2 回が無応答 — 最後の Redis 再起動の瞬間(予定の数秒)。四つの Redis すべて新しい値で OK |
| `ops/27 --only redis` | 通過 1 · 失敗 0 |
| 別に見たもの | 実習の `redis-ha-a` · `redis-ha-s` が**両方 master**(複製が切れ、センチネル 0) — サービスはまだ旧 `redis` を使うので影響なし。状態層の仕上げで扱う |

## 7. 残り

- **TOTP キーリング** — `TotpSecretCipher` が `enc:k1:` 一つしか受けない。`enc:k2:` を足し、起動時のバックフィルが新しいキーで封じ直すようにすれば、キーを替えても誰も締め出されない(JWT と同じ方式)。
- **PortOne V2 Webhook の秘密を二つ** — 交換の間、旧 · 新の秘密を一緒に受けるようにすれば §2 の途切れがなくなる。
- **本番の最初の JWT リング切り替え** — 本番はまだ legacy 一つ。`ops/46 add` → `activate` を一度しておけば、キーが漏れたときにログアウトなしで替えられる(ユーザー — 本番デプロイ)。
- **残ったキー** — `DELIVERY_KOREAPOST_SERVICE_KEY`(読むコードなし)を本番の Secret · 暗号文から消す。例のテンプレート `k8s/20-secret.example.yaml` には `OAUTH2_*` キーがない(マニフェストは読む)。
- **`ops/59` の実習チェックリスト**(docs/96 §14 ⑨) — 本番には 2026-10-25 に一度適用した。
