# 129. 決済元帳ランブック — 埋め戻し · 照合アラート · 反対仕訳

> 🌐 日本語

作成 2026-12-22(ユーザー — 「文書を全数調査してランブックのないものを全部埋めて」) · 状態 ✅ ツール · テスト完了 · **本番の埋め戻し完了**(2026-12-31、51 件 — §5)
設計: [docs/127](127-double-entry-ledger-plan.md)(元帳 — 勘定 · 仕訳 · 照合) · アラートの最初の行: [docs/124 §4 · §5](124-alert-runbook.md) · デプロイ: [docs/85](85-release-deploy-runbook.md)

## 0. いつ開くか

| 状況 | 節 |
|---|---|
| V31(元帳)を初めてデプロイした後 — 古い注文を元帳に埋める | §1 |
| アラート `LedgerEntriesMissing` · `LedgerReconcileMismatch` · `LedgerUnbalanced` · `LedgerReconcileStale` | §2 |
| 元帳の仕訳が一つ間違っている — 消さずに正す | §3 |

**変えないルール** — 元帳は積むだけ。`UPDATE` · `DELETE` · トリガーの無効化(`session_replication_role` · `ALTER TABLE … DISABLE TRIGGER`)はしない(ガード B-125、DB トリガーが拒否)。間違えたら**反対仕訳**(§3)だけで。客のお金は提供者のコンソールが真実 — 元帳はそれに従う。

**ツール** — `ops/sql/ledger/` の SQL 五つ(すべて `psql` で。本番は `kubectl -n postgres exec -i deploy/postgres -c postgres -- psql -X -U postgres -d orderdb < …`)。以下ではこの前半を `PSQL` と略す。

| ファイル | すること | 書き込み |
|---|---|---|
| `check.sql` | ずれ · 元帳なし · 均衡が崩れた取引の**数** | 読み取りのみ |
| `list.sql` | ずれた注文の先頭 50 件(id · 期待額 · 元帳のお金 · 前受金 · 配送完了) | 読み取りのみ |
| `show.sql` | 注文一つの取引 · 行 · 勘定別残高 | 読み取りのみ |
| `reverse.sql` | 取引一つを反対仕訳 | `-v apply=on` のときだけコミット、なければプレビューして戻す |
| `post.sql` | 訂正仕訳一つ | 同じ |

`check` · `list` の質疑は order-service の毎日の照合(`LedgerReconciliation`)と**同じ文字列**だ — `LedgerRunbookSqlTest` が突き合わせ、ずれればビルドが壊れる。だから SQL の 0 は次の照合の 0 と同じ意味だ。書き込む二つは Testcontainers(PostgreSQL 16 + V31)でプレビュー · 適用 · 二度目の適用の拒否 · 反対仕訳の反転の拒否 · 不均衡の拒否をテストしている(`LedgerRunbookSqlIntegrationTest`)。

---

## 1. 古い注文の埋め戻し — V31 デプロイ直後に一度

元帳は V31 デプロイ後のお金だけをリアルタイムで積む。それ以前の決済済み注文は元帳がないので、デプロイ直後に `LedgerEntriesMissing`(warning)が鳴る — **埋め戻せという合図**だ(docs/127 §9-2)。

| 段階 | すること | 次へ進む条件 · 止める条件 |
|---|---|---|
| ① デプロイ | V31 を含む order-service をデプロイ(`ops/72` デプロイ前バックアップ → `ops/28`) | Flyway が V31 を適用(order ログ) · Pod Ready |
| ② 今を数える | `PSQL < ops/sql/ledger/check.sql` → 三つの数を作業記録に | 予想: `missing` = 元帳以前の決済済み注文の数 · `mismatch` 0 · `unbalanced_tx` 0。**`mismatch` · `unbalanced_tx` が 0 でなければ止める** — デプロイ後の数分でリアルタイム仕訳が間違ったということなので、埋め戻しよりその原因が先(§2) |
| ③ スイッチを入れる | `k8s/10-configmap.yaml` に `LEDGER_BACKFILL_ENABLED: "true"` を一行 → `./ops/28-deploy.sh local --config-only --restart order-service` | 再起動完了 |
| ④ 見守る | 1 分後に order ログ `원장 채우기 — {FILLED=…, ALREADY=…, NOT_PAID=…, NO_PROVIDER=…}`。10 分ごとに次の 200 件 | `원장 채우기 실패` が見えたらその orderId を記録(その注文だけ戻され、次の回にもう一度試す)。**同じ注文が毎回失敗するならスイッチを切る**(③ を戻す) — その注文のデータがルールの外だ |
| ⑤ もう一度数える | ログの `FILLED` が 0 になった後に `check.sql` | `missing` = `NO_PROVIDER` の数(決済提供者が空の古い注文 — 埋められない) · `mismatch` 0 · `unbalanced_tx` 0。残った `missing` は `list.sql` で id を出して一つずつ見る(§2 の「元帳なし」) |
| ⑥ スイッチを切る | ③ の行を消して同じ `--config-only --restart` | 入れたままでもコストは 10 分ごとの質疑一回だが、残しておく理由がない |

- アラートを待ちたくなければ、⑥ の再起動で毎日の照合が 5 分後に前倒しになる — その回で `LedgerEntriesMissing` が消える(残りが `NO_PROVIDER` だけなら、その数だけは残る — §2)。
- 埋め戻しは客のリクエストと同じ注文行を `FOR UPDATE` でロックする(注文一つずつ短く)。昼間でもできるが、初回は客の少ない時間を勧める。
- **戻し方** — 埋めた仕訳は消さない。埋め戻しが間違っていたら §3 の反対仕訳で。

## 2. アラートが鳴った

docs/124 の最初の行(意味 · 確認)を見てからここに来る。どのアラートでも最初にすることは同じ:

```
PSQL -At < ops/sql/ledger/check.sql     # mismatch · missing · unbalanced_tx
PSQL < ops/sql/ledger/list.sql          # ずれた注文の先頭 50 件
```

### LedgerEntriesMissing — お金が動いたのに元帳がない

| `list.sql` で | 意味 | すること |
|---|---|---|
| V31 デプロイ前の注文が多数 | 埋め戻し前 | §1 |
| 決済提供者が空の古い注文(§1 ⑤ の `NO_PROVIDER`) | どの勘定で受け取ったか分からない | 提供者のコンソール · 振込の記録から実際に受け取った先を探し、`post.sql` で決済仕訳(§3-2、キー `fix:pay:<注文>`)。見つからなければ作業記録に「元帳の外」と残し、アラートのしきい値からその数を引くか決める(コード変更 — docs/127 §8) |
| V31 後の注文 | **元帳を呼ばないお金の経路がある** | バグだ。その注文の決済経路(ログ `orderId`)を探して B-125 のお金の経路一覧と比べる → コード修正 · デプロイ → その注文は `post.sql` で |

### LedgerReconcileMismatch — 注文表と元帳の金額が違う(critical)

1. `list.sql` のその注文: `expected`(注文表の `total − refunded_amount`) · `cash`(元帳の受け取ったお金) · `deferred`(前受金) · `delivered`。
2. **提供者のコンソール**でその注文の実際の決済 · 返金の合計。これが真実だ。
3. 三つを突き合わせる。

| コンソールと合う側 | 意味 | すること |
|---|---|---|
| 元帳(`cash`) | 注文表だけが変わった — 元帳を通らない書き込み | 注文表を変えた経路を探す(最近の手 SQL · 新しいコード経路)。元帳はそのまま。注文表を直すのは order の別の手順(docs/76 — 状態は `OrderStatusChanger` だけで) |
| 注文表(`expected`) | 元帳の仕訳が間違っている | §3 — 間違った取引を反対仕訳 → 正しい金額をもう一度 |
| どちらでもない | 客のお金が実際に少なく · 多く戻った | **docs/124 §4 の返金手順が先**(客)。元帳はその後、実際の動きに合わせる |
| 前受金だけが違う(`delivered` なのに `deferred` ≠ 0) | 配送完了の売上認識が抜けた | `show.sql` で `deliver:<注文>` の取引があるか。なければ `post.sql` で認識仕訳(§3-2) |

### LedgerUnbalanced — 借方 ≠ 貸方 · 行のない取引(critical)

V31 のトリガーがコミット時に防ぐので、**トリガーを切って入れた人 · ツールがある**(復元ツールの `session_replication_role = replica` · 手 SQL)。

1. `check.sql` の `unbalanced_tx` の数 · `show.sql` でその取引を含む注文を見る。最近の復元(`ops/29`) · 手 SQL · データ移動があったか作業記録で。
2. その取引を `reverse.sql` で反対仕訳 — **不均衡な取引の反転も不均衡**なのでトリガーが拒否する。だから不均衡な取引は反対仕訳ではなく、**足りない側だけを埋める仕訳**を `post.sql` で(借方が足りなければ借方一行 + 同額の貸方を「調整」の相手勘定に — 相手勘定は会計担当と決める。決まるまでは止めて記録だけ)。
3. 原因(トリガーを切った経路)を塞ぐのが先だ。同じことがまた起きればアラートがまた鳴る。

### LedgerReconcileStale — 照合が 26 時間回っていない

order ログ `원장 대사 실패 — … (例外名)`。DB 接続 · タイムアウトがよくある。照合が止まっている間、上の三つは**最後の値に留まる** — その間は `check.sql` で直接数える。直した後に order を再起動すると 5 分後に照合。

## 3. 正す — 反対仕訳と訂正仕訳

元帳は直さず**足して**正す: ① 間違った取引を丸ごと反転する反対仕訳(REVERSAL) → ② 正しい金額で積み直す仕訳。どちらも**プレビュー → 適用**の順。

### 3-1. 反対仕訳 — `reverse.sql`

```
PSQL -v order=<注文 id> < ops/sql/ledger/show.sql                # 反転する transaction_id を選ぶ
PSQL -At -v tx=<transaction_id> < ops/sql/ledger/reverse.sql             # プレビュー — 入れてみて戻す
PSQL -At -v tx=<transaction_id> -v apply=on < ops/sql/ledger/reverse.sql # 適用
```

- 元の取引の行を借方 ↔ 貸方に反転して新しい取引一つ(`kind = REVERSAL` · `reverses = <tx>` · キー `reversal:<tx>`)。元の取引はそのまま残る。
- **同じ取引は一度だけ**反転される(キーが一つ) — 二度目の適用は冪等キーの一意制約が拒否する(`… already exists`) · 何も残らない。
- **反対仕訳をもう一度反転しない**(検査が `reverse check failed` で拒否)。間違えて反転したら、元の取引と同じ仕訳を `post.sql` で積み直す。
- 理由は表にメモ列がないので**作業記録**(§4)に — 誰が · いつ · どの tx · なぜ。

### 3-2. 訂正仕訳 — `post.sql`

```
# post.sql の VALUES 行をその仕訳に合わせて書き換える(勘定コード · D/C · 金額 — 店舗通貨 · 常に正)
PSQL -At -v order=<注文 id> -v key=fix:<何>:<注文>:<YYYYMMDD> -v currency=<店舗通貨> < ops/sql/ledger/post.sql             # プレビュー
PSQL -At -v order=<注文 id> -v key=fix:<何>:<注文>:<YYYYMMDD> -v currency=<店舗通貨> -v apply=on < ops/sql/ledger/post.sql # 適用
```

- 種類は `BACKFILL`、キーは **`fix:` で始める** — リアルタイム仕訳の `pay:` · `refund:` · `deliver:` と重ならないように。同じキーで二度入れると二度目は拒否される。
- 借方合計 ≠ 貸方合計なら COMMIT でトリガー(`ledger_entry_balanced`)が拒否する — プレビューで先に見える。
- 勘定 · 金額は docs/127 §4-2 の事象別仕訳表にそのまま従う(決済 E1 · 振込 E2 · 認識 E3 · 返金 E4 〜 E7)。

### 3-3. 終わりの条件

`check.sql` の三つの数がすべて 0(または §2 で「元帳の外」と決めた数だけ) → 次の毎日の照合でアラートが消える(order 再起動なら 5 分後)。

## 4. 作業記録

金銭の記録を手で変えたことは必ず残す(docs/124 §7 の記録と一緒に):

- 時刻(UTC) · 人 · アラート名または §1
- `check.sql` の前 · 後の三つの数
- 手を入れた注文 id · transaction_id · 新しいキー · 金額(個人情報なしで)
- 理由と根拠(提供者コンソールのどの取引)
- 原因の経路と塞いだ方法(コード · 手順)

## 5. テスト · 検証の状態

| 何を | どこで | 結果 |
|---|---|---|
| `check` · `list` の質疑がアプリの照合と同じ | `LedgerRunbookSqlTest`(単体) | 合格 — 質疑を変えると壊れる |
| SQL 五つに `UPDATE` · `DELETE` · トリガー無効化なし · 書き込む二つは `BEGIN` · プレビューが既定 · `ROLLBACK` | 同じ | 合格 |
| プレビューは残さない · 適用 · 二度目の適用の拒否 · 反転の反転の拒否 · 不均衡の拒否 · 訂正後に三つの数が 0 | `LedgerRunbookSqlIntegrationTest`(Testcontainers PostgreSQL 16 + V31、`-PcontainersOnly`) | 合格 |
| 埋め戻し(§1)のルール · 冪等 · ロック | `LedgerBackfillIntegrationTest` · `LedgerReconcileIntegrationTest`(docs/127 §9-2 · §9-3) | 合格 |
| **本番** | — | §1 を 2026-12-31 に実行 — 前 `mismatch` 0 · `missing` 51 · `unbalanced_tx` 0(すべて 2026-12-03 以前の注文)→ 後は三つとも 0。埋め戻しは再起動の 1 分後、照合は 5 分後なので、**一度の再起動でアラートまで消えた**(⑥ の二度目の再起動は不要 — ConfigMap だけ戻した)。かかった時間 · `FILLED` の数のログは残せなかった。⚠️ このアラートが鳴っている間、`ops/80`(合成の旅)はスキップする |
