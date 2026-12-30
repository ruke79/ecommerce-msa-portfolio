# 会員 · ログイン · セキュリティ

[← 機能のまとめ](README.md)

担当は user です。すべてのリクエストの身元は gateway がトークンを検証して決めます。

| 機能 | 内容 | 画面 | API | 状態 | 詳しくは |
|---|---|---|---|---|---|
| **会員登録 · メール確認** | 確認メールのリンクを押すとログインできる。7 日以内に確認しないアカウントは消す | `/register` | `POST /user-service/api/auth/public/register` | ✅ | [トランザクションメール](../29-transactional-email.md) |
| **パスワードログイン** | 5 回間違えると 15 分ロックする。漏えいしたパスワードなら変更を勧める | `/signin` | `POST /user-service/api/auth/public/signin` | ✅ | [多重ログインの判定](../46-multiple-login-detection.md) |
| **ソーシャルログイン** | Google · GitHub は有効。Facebook · Kakao · LINE はキーを入れていないのでボタンが出ない | `/signin` | `GET /user-service/api/auth/public/oauth2/providers` | 🔀 | — |
| **パスキー** | パスワードなしで、端末の生体認証などでログインする | `/signin` · `/profile/security` | `POST /user-service/api/auth/public/passkey/login` · `/user-service/api/user/passkeys` | ✅ | [管理者ログイン](../141-admin-two-factor-and-recent-login.md) |
| **2 段階認証 — SMS** | コードはそろっているが、SMS がまだ送れない(送信会社の承認待ち) | `/profile/security` | `POST /user-service/api/auth/sms-2fa/enable` | ⏸ | [SMS と 2 段階認証](../24-sms-notifications.md) |
| **2 段階認証 — 認証アプリ** | ログイン時に確かめる画面はあるが、**登録する画面がない** | — | `POST /user-service/api/auth/enable-2fa` · `/auth/verify-2fa` | 🔧 | [SMS と 2 段階認証](../24-sms-notifications.md) |
| **リカバリーコード** | 2 段階認証の端末をなくしたときに使う一回限りのコード。2 段階認証を有効にすると作れるが、今は画面から新しく有効にする方法がない | `/profile/security` | `POST /user-service/api/auth/2fa/recovery-codes` | 🔀 | [SMS と 2 段階認証](../24-sms-notifications.md) |
| **初めての端末の確認** | 初めての端末で、多くのアカウントを試すなど攻撃の兆しがあれば、メールで届くコードを尋ねる。兆しがなければ知らせるだけ | `/signin` | `POST /user-service/api/auth/public/verify-login-check` | ✅ | [リフレッシュトークンの回転](../68-refresh-token-rotation.md) |
| **端末一覧 · すべてログアウト** | ログイン中の端末を見て、一度にすべて切る。切ったトークンはすぐ拒否される | `/profile/security` | `GET /user-service/api/user/profile/devices` · `POST /user-service/api/user/profile/sessions/revoke-all` | ✅ | [リフレッシュトークンの回転](../68-refresh-token-rotation.md) · [多重ログインの判定](../46-multiple-login-detection.md) |
| **パスワードの再設定** | メールのリンクから変える。変えるとほかの端末のログインをすべて切る | `/forgot` · `/reset-password` | `POST /user-service/api/auth/public/forgot-password` | ✅ | [トランザクションメール](../29-transactional-email.md) |
| **プロフィール · 配送先** | 名前 · 写真(5MB まで) · 配送先 · 既定の決済手段 | `/profile` · `/profile/address` · `/profile/payment` | `PUT /user-service/api/user/profile/me` · `GET /user-service/api/user/profile/address` | ✅ | — |
| **会員ランク** | 直近 3 か月の購入額で毎日計算し直す。クーポンの対象を選ぶのに使う | `/profile` | `GET /user-service/api/user/profile/tier` | 🔀 | [お知らせ · 通知 · イベント](../44-notice-notification-event-gap.md) |
| **退会** | 7 日の猶予のあとに消す。その間は取り消せる | `/profile/security` | `POST` · `DELETE /user-service/api/user/withdrawal` | ✅ | — |
| **デモアカウント** | 登録なしで見て回るボタン。アカウント · セキュリティの変更は防ぎ、毎日初期化する。本番ではまだ有効にしていない | `/signin` | `POST /user-service/api/auth/public/demo-login` | ⏸ | [公開デモアカウント](../100-demo-accounts.md) |

## 知っておくこと

- ランクの基準(20 万 / 50 万 / 150 万)はウォンで決めたが、比べる購入額はストア通貨(既定は USD) — 既定の設定では 20 万ドル買わないとシルバーにならない。 → [お知らせ · 通知 · イベント](../44-notice-notification-event-gap.md)
