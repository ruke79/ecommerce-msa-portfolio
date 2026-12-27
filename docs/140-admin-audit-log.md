# 140. 管理者監査ログ — 誰が · いつ · 何を · 結果

> 🌐 日本語

作成 2026-12-27(セキュリティ監査 D1)· 状態 ✅ コード · テスト完了 — 本番反映は次のデプロイ。ガード B-128 `AdminAuditGuardTest`。

## 1. 問題

返金 · 入金確認 · 返品入庫 · 在庫の修正 · クーポンの発行と削除 · 全体告知 · ロール変更は、管理者ロールだけを確かめて実行していた。**どの管理者が行ったかはどこにも残っていなかった。** 管理者アカウントが二つ以上ある場合や、アカウントを一つ奪われた場合、誤った返金が誰のものか判別できない。`return-received` と `deposit-confirmed` は要求者の id を読んでもいなかった。

アプリのログでは足りない。保存期間を過ぎれば消え、操作ごとに文言が違い、黙って抜けた箇所を見つけられない。

## 2. 何を残すか

サービスごとに、自分のスキーマに `admin_audit` テーブルが一つある。

| サービス | テーブル | 残す操作 |
|---|---|---|
| order | `orders.admin_audit` | 返金 · 返品入庫 · 入金確認 · 銀行振込の取り消し |
| coupon | `coupon.admin_audit` | クーポンの発行 · 削除 · 修正 |
| catalog | `product.admin_audit` | 商品 · カテゴリー · 在庫 · バナー · お知らせ · 特集 · ホームセクション · 取り込み · 再インデックス · 検索語のブロック |
| delivery | `delivery.admin_audit` | 送り状の登録 · 配送の復旧 |
| notification | `notification.admin_audit` | 全体告知の送信 · 削除 |
| user | `users.admin_audit` | ロール · ロック · 期限切れ · 有効化 · パスワードの変更 |

| 列 | 意味 |
|---|---|
| `occurred_at` | DB の時刻 |
| `request_id` · `phase` | 一つの操作 = 同じ id の二行(`ATTEMPT` → `RESULT`) |
| `actor_id` | 管理者のユーザー id(メールアドレスや名前ではない) |
| `action` · `target` · `detail` | 操作名 · 対象の id · 短い値(新しいロール、数量) |
| `outcome` | `OK`(2xx · 3xx) · `REJECTED`(4xx) · `FAILED`(5xx · 例外) |
| `http_status` · `error` | ステータスコード。例外で終わった場合は空で、例外のクラス名だけを残す |
| `trace_id` | ログ · トレースとつなぐ id |

**残さないもの**: パスワード · メールアドレス · 電話番号 · IP · 振込名義 · 自由入力の理由 · リクエスト本文。消せないテーブルなので最初から入れない。パスワード変更は「誰が誰のパスワードを変えた」までしか残らない。

## 3. 仕組み — 実行前に一行、終わってから一行

コントローラーのメソッドに `@AdminAudited(action, target, detail)` を付けると、共通モジュールの `AdminAuditAspect` が処理する。

1. 管理者かどうかを見る。客が自分の注文を返金するリクエスト(同じエンドポイント)と、サービス間の内部呼び出しは残さない。
2. **試行(`ATTEMPT`)を先に書く。** 書けなければ業務を始めず 503 を返す。
3. 業務を実行する。
4. **結果(`RESULT`)を書く。** 書けなければ応答はそのまま返し、ERROR ログを残す。既に終わった返金を失敗と答えると、管理者がもう一度押してしまう。

二行に分けたのは、返金のように外部の決済会社を呼ぶ操作があるためだ。呼んだ後に Pod が落ちると、結果を書く主体がいない。結果のない試行が「ここで切れた」という証拠として残る。二行とも業務とは別の接続で即コミットするので、業務がロールバックしても試行は残る。

身元はゲートウェイが書いたヘッダー(`User-Id` · `User-Role`)から読む。user-service の管理者 API はゲートウェイを通らずトークンを自分で検証するため、`SecurityContextAdminActor` が代わりを務める。

## 4. 書き換えられないテーブル

トリガーが `UPDATE` · `DELETE` · `TRUNCATE` をすべて拒否する。アプリのバグや手で打った SQL では記録を変えられない。

⚠️ **DB の所有者権限を持つ人は防げない。** トリガーを止めたりテーブルを消したりできる。アプリも今は同じ所有者アカウントで接続する。そこまで防ぐには、別の場所へ送るコピーが要る(下の §7)。

## 5. 調べ方

直近一週間に一人の管理者が行ったこと:

```sql
SELECT occurred_at, action, target, detail, outcome, http_status, error, trace_id
  FROM orders.admin_audit
 WHERE phase = 'RESULT' AND actor_id = '<管理者 id>' AND occurred_at > now() - interval '7 days'
 ORDER BY occurred_at DESC;
```

一つの注文に触れた管理者:

```sql
SELECT occurred_at, actor_id, action, outcome FROM orders.admin_audit
 WHERE target = '<trackingId>' ORDER BY occurred_at;
```

途中で切れた操作(試行だけで結果がない — 決済会社側の状態を直接確かめる):

```sql
SELECT a.occurred_at, a.actor_id, a.action, a.target FROM orders.admin_audit a
 WHERE a.phase = 'ATTEMPT' AND a.occurred_at < now() - interval '5 minutes'
   AND NOT EXISTS (SELECT 1 FROM orders.admin_audit r WHERE r.request_id = a.request_id AND r.phase = 'RESULT');
```

取り込み · 再インデックスのように、受け付けだけして裏で動く操作の `OK` は「始めた」という意味だ。終わったかどうかは各状態画面で見る。

## 6. 新しい管理者機能を作るとき

- 状態を変える管理者ハンドラーに `@AdminAudited` を付ける。忘れると B-128 がビルドを止める。
- メソッドは `public` で、式の変数はそのメソッドの引数名。
- 新しいサービスなら、`admin-audit.table` の設定とテーブルを作るマイグレーションも一緒に入れる。

B-128 が管理者ハンドラーとみなすもの: 書き込みのマッピングで、パスに `/admin` がある、`InternalCallGuard.isAdmin` を呼ぶ、またはクラスに `ROLE_ADMIN` の `@PreAuthorize` があるもの。catalog の書き込みは例外リスト以外すべて管理者のものとする。

## 7. 範囲外

- **照会画面** — 今は §5 の SQL で見る。
- **読み取りの記録** — 管理者が客の情報を開いたことは残さない。
- **サポート担当(`ROLE_SUPPORT`)の操作** — 相談の割り当て · メモは管理者の操作ではないので入れていない。
- **コントローラーを通らない変更** — 運用スクリプトや DB に直接打った SQL はここに残らない。
- **ノード外のコピー** — DB のバックアップには入る。所有者でも書き換えられないコピーは別途決める。

## 8. テスト

- `AdminAuditAspectTest` 9 — 順序 · 管理者だけ · 試行の失敗は 503 · 結果の失敗 · 例外メッセージを残さない
- `AdminAuditGuardTest` 5(B-128) — 抜けたハンドラー · 引数名の誤字 · 個人情報の式 · 設定とテーブル
- `AdminAuditTablePostgresTest`(コンテナ) — 六つのマイグレーションが本物の PostgreSQL で追記専用になるか
- 六つのサービスの起動テスト(コンテナ) — 実際のアプリへ管理者と客で同じリクエストを送り、管理者の分だけ二行残るか
- 変異 13 個を一つずつ入れ、すべて失敗することを確認した。
