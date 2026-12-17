# DomBetaTicket 1.0.0

Paper 1.21.8 / Java 21 用のクローズドβ参加チケット。アイテムは譲渡でき、右クリックで消費して参加登録します。MySQL の UNIQUE 制約で一人一回の登録を保証します。

## ビルド

```bash
bash build.sh
```

成果物は `dist/DomBetaTicket-1.0.0.jar`。DomVoucher と同じ直接 javac ビルドで、Java 21 のバイトコードを生成します。依存は `LIBS`、`libs/`、`../NationSystem/libs/` などから取得します。MPB の取得順も DomVoucher と同じで、`MPB_JAR` による指定が可能です。依存 JAR は成果物へ同梱しません。

## コマンドと権限

コマンドは `/betaticket`（エイリアス `/bt`）。

| コマンド | 権限 | 内容 |
|---|---|---|
| `claim <コード>` | `dombetaticket.use` | 開始後だけ利用可。既定3秒のクールダウン。チケットを渡し、満杯なら足元へ落とす |
| `status` | `dombetaticket.use` | 自分の参加登録状況 |
| `mint <label> [player]` | `dombetaticket.admin` | 実物を発行。省略時は自分、指定時はオンラインプレイヤーへ渡す |
| `code <label>` | `dombetaticket.admin` | コードを発行して実行者にだけ表示。プレイヤーはクリックでコピー可能 |
| `list` | `dombetaticket.admin` | 参加者名・label・登録日時・台と件数 |
| `info <serial または先頭8文字>` | `dombetaticket.admin` | ハッシュを除く台帳の全列。先頭8文字が曖昧な場合は表示しない |
| `revoke <serial>` | `dombetaticket.admin` | ISSUED のチケットだけ無効化 |
| `open` / `close` | `dombetaticket.admin` | 全台共有の開始スイッチ |

label は `[a-z0-9-]{1,32}`。両権限の既定は op。管理権限は利用権限も含みます。閉じている間は一般プレイヤーのコマンド一覧に表示されず、claim・status・右クリック登録を拒否します。開始時は利用権限の既定を全員に変更し、閉じると op に戻します。

## DB と設定

`plugins/DomBetaTicket/config.yml` に共有 MySQL の接続先と各台固有の `server-name` を設定します。database の既定値は `minecraft`、characterEncoding は `UTF-8` です。MySQL JDBC ドライバがサーバー側で利用できる必要があります。

| テーブル | 内容 |
|---|---|
| `dombetaticket_tickets` | serial、label、ISSUED/REDEEMED/REVOKED、実体化状態、コードハッシュ、引換情報、登録情報、最終所持者、発行情報 |
| `dombetaticket_state` | `k='open'` の `v='true'/'false'` と更新者・更新日時。行がなければ閉鎖 |

テーブルは起動時に `CREATE TABLE IF NOT EXISTS` で作成します。DB 操作は専用単一スレッド `DomBetaTicket-DB` で行い、1本の JDBC 接続を再利用して切断時は再接続します。結果処理とアイテム変更はメインスレッドです。

コードは12文字の SecureRandom で生成し、`XXXX-XXXX-XXXX` 形式で返します。照合時は大文字化してハイフン・空白を除去します。DB は SHA-256 ハッシュだけを保持し、平文は実行者への返答以外のログに出しません。コンソール実行時の返答はコンソールに表示されます。

## 開始手順

1. 接続先、認証情報、台ごとの server-name を設定します。
2. DB 接続が成功したことを確認します。開始状態は起動時と既定30秒ごとに同期します。
3. 管理者が `mint` または `code` で配布を準備します。閉鎖中でも発行・管理・重複掃除は可能です。
4. ユーザーの開始許可を得てから管理者が `/betaticket open` を実行します。自台は即時、他の台は次の同期で利用可能になります。
5. 停止時は `/betaticket close`。他の台は次の同期で閉鎖されます。

## 重複掃除と同期

参加100tick後（MPB ロック中なら40tick間隔で最大10回再試行）、定期300秒、アイテム取得1tick後、コンテナを開いた時に走査します。持ち物・エンダーチェスト・コンテナと、それぞれのシュルカー内1段を対象にします。スタック余剰、同一 serial の重複、台帳にない物、未実体化、使用済み・無効の物を削除します。

所持者が別人でも、その人がこの台でオンラインかつ同じ serial を持っている場合だけ重複扱いにします。それ以外は譲渡として記録します。コンテナは所持者照合をしません。MPB 同期ロック中は持ち物を書き換えません。削除は現在位置の serial を再確認し、時刻・台・プレイヤー・serial・理由・場所を `plugins/DomBetaTicket/removed.log` とコンソール WARN に残します。

DB 確定後、アイテム配布前に受取人が退出または MPB 同期へ入った場合は、アイテム配布を行わず serial を WARN に残します。この場合の再配布・復旧手順は仕様未定です。DB と実物の配布を一つのトランザクションにはできません。
