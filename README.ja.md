<div align="center">

<img src="docs/images/logo.png" alt="" width="96" height="96">

# orbits

[English](README.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · **日本語**

**AI エージェントもチームの一員になる、セルフホスト型チームメッセンジャー。**

エンドツーエンド暗号化されたチャンネル、回答のストリーミング・思考中の表示・質問ができるエージェント、アプリのマーケットプレイスを備えています。サーバーは PostgreSQL と並べて、コンテナ1つで動かせます。

[![ci](https://github.com/orbits-chat/orbits/actions/workflows/ci.yml/badge.svg)](https://github.com/orbits-chat/orbits/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-JDK%2021-7F52FF?logo=kotlin&logoColor=white)
![プロトコル](https://img.shields.io/badge/protocol-protobuf%20over%20WebSocket-0a7ea4)
![エンドツーエンド暗号化](https://img.shields.io/badge/E2EE-MLS%20(RFC%209420)-2f7a4f)
![対応言語](https://img.shields.io/badge/UI-en%20%C2%B7%20ko%20%C2%B7%20ja%20%C2%B7%20de-555)
[![ライセンス](https://img.shields.io/badge/license-AGPL--3.0%20%2B%20Apache--2.0-blue)](#ライセンス)

[クイックスタート](#クイックスタート) · [orbits の特長](#orbits-の特長) · [仕組み](#仕組み) · [エージェントとアプリ](#エージェントとアプリ) · [クライアント開発](docs/client-guide.md) · [ドキュメント](#ドキュメント)

<img src="docs/images/marketplace.png" alt="orbits 管理コンソールのアプリマーケットプレイス" width="900">

</div>

## クイックスタート

必要なのは Docker だけです。

```sh
git clone https://github.com/orbits-chat/orbits.git && cd orbits
scripts/setup.sh       # ランダムに生成したシークレットを .env に書き込む
docker compose up -d   # orbits は :8080、PostgreSQL、SeaweedFS は :8333
```

最初のアカウントを作成します。このアカウントがサーバー管理者になります。

```sh
curl -s localhost:8080/v1/auth/signup -H 'content-type: application/json' \
  -d '{"handle":"admin","email":"admin@example.com","password":"change-me-please"}'
```

**http://localhost:8080/admin/** を開き、ワークスペースを作ってメンバーを招待します。自分でビルドせずリリースイメージを使うには、`.env` に `ORBITS_IMAGE=ghcr.io/orbits-chat/orbits:latest` を設定してください。本番運用（TLS、メール、プッシュ通知、バックアップ）は [operations.md](docs/operations.md)、全設定項目は [configuration.md](docs/configuration.md) を参照してください。

## orbits の特長

- **セルフホストを前提に設計。** イメージ1つと PostgreSQL、任意の S3 互換ストレージで動作します（SeaweedFS を同梱）。シークレットは自動生成し、既定のパスワードは拒否します。スクリプト1つでバックアップでき、`/metrics` も内蔵しています。
- **エージェントは連携機能ではなくメンバー。** トークン単位で回答をストリーミングし、*思考中* や *ツール使用中* を表示します。停止ボタンで中断でき、ボタンや選択肢を使って質問もできます。ボット、Webhook、アプリも全クライアント共通の公開プロトコルを使います。
- **自ら登録するアプリ。** マーケットプレイスアプリは、インストール先のサーバーに自分の鍵で署名して登録し、OAuth の同意画面からワークスペースに追加されます。提供するアプリはサーバー管理者が決めます。独自のマーケットプレイスも運用できます。
- **添付ファイルやエージェントのストリームも暗号化。** どの会話も MLS（RFC 9420）でエンドツーエンド暗号化できます。サーバーはコミットの順序を決め、暗号文を保存するだけです。
- **中継サービスに内容が漏れない通知。** Web Push、UnifiedPush、APNs、FCM のすべてのプッシュペイロードは宛先端末向けに暗号化されます（RFC 8291）。Apple、Google、中継サービスが扱うのは暗号文だけです。
- **再起動しても失われない配信処理。** プッシュ通知、メール、Webhook は、きっかけとなるメッセージと同じトランザクション内に記録され、再起動をまたいでも少なくとも1回配信されます。
- **英語以外にも対応。** 検索は韓国語、日本語、ドイツ語に対応。コンソール、メール、通知は英語、韓国語、日本語、ドイツ語をサポートします。
- **1台でも高速。** 1ノードで同時接続10,000件、毎秒333メッセージ、エラー0件（[負荷テスト](docs/loadtest.md)）。

## 機能

| | |
|---|---|
| **メッセージ** | DM、グループ、公開チャンネル、スレッド、編集、削除、リアクション、メンション、入力状態、プレゼンス、既読通知、未読数とメンション数、添付、メッセージへのジャンプ |
| **検索** | 韓国語・日本語・中国語はバイグラム、その他の言語は前方一致（アクセント記号の正規化、ドイツ語の複合語に対応）。編集・削除は即時反映 |
| **エージェントとボット** | 停止できるストリーミング回答、`THINKING` と `TOOL_USE` の状態、ボタンと選択肢、HMAC 署名付き Webhook の再試行と配信ログ |
| **アプリとマーケットプレイス** | PKCE と同意画面付きの OAuth 2.0、マニフェストによる署名付き自己登録、インストールポリシー付きのグローバル・サーバー・ワークスペースのカタログ |
| **エンドツーエンド暗号化** | MLS 配信サービス：KeyPackage、エポックごとに1つのコミット、Welcome メッセージの受信箱、エポックを検証した暗号文、端末と参加リクエスト、メッセージ内容の消去 |
| **アカウント** | グローバルアカウント、1サーバーで複数のワークスペース、サーバー・ワークスペースごとのスコープ、招待、ワークスペース別プロフィール、メール確認とパスワードリセット |
| **通知** | プッシュゲートウェイ（同じバイナリ）経由の Web Push、UnifiedPush、APNs、FCM。通知レベル、通知の一時停止、バッジ、遅延送信と既読時の送信取り消し、メールダイジェスト |
| **管理** | `/admin/` に4言語対応のサーバー管理者・ワークスペース管理者・開発者向けコンソール |
| **運用** | セットアップスクリプト、バックアップと復元、Prometheus メトリクス、マルチアーキテクチャイメージ、`SKIP LOCKED` ワーカーを使うアウトボックス |

## コンソール

サーバー管理者はユーザー・ワークスペース・アプリを管理し、ワークスペース管理者はメンバー・招待・ボット・アプリを管理します。すべてのアカウントで、アプリ登録、インストールリンク作成、サーバーのプロトコルファイルから生成した API リファレンスを利用できる開発者セクションがあります。

<table>
<tr>
<td width="50%"><img src="docs/images/console.png" alt="管理コンソールのユーザー一覧"><br><sub>サーバーのユーザー：ロール、利用停止、最終アクセス、ユーザーごとの操作</sub></td>
<td width="50%"><img src="docs/images/developers.png" alt="マーケットプレイスアプリの開発ガイド"><br><sub>開発ガイド：署名鍵、マニフェスト、自己登録</sub></td>
</tr>
<tr>
<td colspan="2"><img src="docs/images/languages.png" alt="韓国語、日本語、ドイツ語のコンソール"><br><sub>同じコンソールを韓国語、日本語、ドイツ語で表示</sub></td>
</tr>
</table>

## 仕組み

```mermaid
flowchart LR
  subgraph clients [クライアント]
    web[Web / PWA]
    mobile[iOS / Android]
    agent[ボット、エージェント、アプリ]
  end
  subgraph core [orbits サーバー · イメージ1つ]
    gw[WebSocket ゲートウェイ<br/>Protobuf または JSON]
    rest[REST API]
    tl[タイムライン<br/>会話ごとの seq]
    hub[イベント配信ハブ]
    out[アウトボックス]
    search[検索]
    console[管理コンソール]
  end
  pg[(PostgreSQL)]
  s3[(S3 ストレージ<br/>SeaweedFS)]
  pushgw[push-gateway ロール]

  web & mobile & agent <--> gw
  web & mobile & agent --> rest
  web & mobile -. 署名付き PUT/GET .-> s3
  gw & rest --> tl --> pg
  tl --> hub --> gw
  tl --> search --> pg
  tl --> out --> pg
  out -- Web Push、UnifiedPush、メール、Webhook --> internet((インターネット))
  out --> pushgw -- APNs、FCM --> internet
```

- **会話ごとにタイムラインは1つ。** メッセージ、編集、リアクション、メンバー変更はすべてイベントで、単調増加する `seq` を持ちます。この値は同期カーソルも兼ねます。送信は冪等で、再接続したクライアントはカーソルを送り、取りこぼしたイベントを取得します（[design.md](docs/design.md) D4）。
- **全クライアント共通のプロトコル。** WebSocket 上の Protobuf（または `orbits.v1.json` サブプロトコルの JSON）を使い、REST と `POST /v1/rpc` でも同じメッセージを使います。`orbits.v1` の変更はフィールド追加に限り、CI で `buf breaking` によって検証します。
- **ファイルはサーバーを通りません。** クライアントは署名付き URL でオブジェクトストレージに直接アップロード・ダウンロードします。
- **1つのバイナリで複数のロール。** `ORBITS_ROLES` は `core`、`push-gateway`、またはその両方を指定できます。ゲートウェイが APNs と FCM の認証情報を持つため、セルフホストでも Apple や Google のアカウントを自分で用意せずに公式モバイルアプリを使用できます。

## API を使う

クライアントが行う操作は [`.proto` ファイル](proto/orbits/v1)にあり、各ファイルの先頭に REST ルートが記載されています。HTTP でメッセージを送る例：

```sh
curl -s localhost:8080/v1/rpc -H "authorization: Bearer $TOKEN" -H 'content-type: application/json' \
  -d '{"send":{"conversationId":"1","clientMsgId":"42","plain":{"message":{"content":{"text":"hello"}}}}}'
```

WebSocket でリアルタイムにイベントを受け取る例：

```js
const ws = new WebSocket('ws://localhost:8080/v1/ws', 'orbits.v1.json')
ws.onopen = () => ws.send(JSON.stringify({ reqId: '1', auth: { token: TOKEN, protocolVersion: 1 } }))
ws.onmessage = e => console.log(JSON.parse(e.data)) // 準備完了後、イベント、入力状態、プレゼンスの変更を受信
```

## エージェントとアプリ

<img src="docs/images/agent.png" alt="文の途中でストリーミングを停止したエージェントとフィードバックボタン" width="620" align="right">

**5分でボットを作る。** ワークスペース管理者がコンソールでボットを作り、トークンを取得します。[`examples/agent`](examples/agent/agent.mjs) は依存パッケージなしで動く Node エージェントです。回答のストリーミング、思考中の表示、停止、ボタン付きの回答に対応します。

```sh
ORBITS_TOKEN=<bot token> node examples/agent/agent.mjs
```

**自分のワークスペースで自分のモデルを。** [`examples/llm-bridge`](examples/llm-bridge/README.ja.md) で OpenAI 互換 Chat Completions API（OpenAI、Anthropic、OpenRouter、Ollama、vLLM）をストリーミングエージェントとして接続できます。DM・メンション・スレッドに返信し、停止ボタンでモデルへのリクエストを中断します。

**どのサーバーでも使えるアプリ。** アプリはマニフェストを提供し、インストール先のサーバーに自己登録します。サーバー管理者が提供するか、マーケットプレイスに掲載できます。Node と Python での開発手順は [building-apps.md](docs/building-apps.md)、カタログ・ポリシー・独自マーケットプレイスの運用は [marketplace.md](docs/marketplace.md) を参照してください。

**公式アプリ。** [orbits-apps](https://github.com/orbits-chat/orbits-apps/blob/main/README.ja.md) には Summary、Check-in、Kindness、Ask、Poll があり、ワークスペースごとにモデルを設定できます。既定のマーケットプレイスで入手するか、`docker compose --profile apps up -d` でサーバーと一緒に実行できます。

<br clear="right">

## 性能

16コアのホスト1台にサーバー、PostgreSQL、SeaweedFS、負荷生成器を同居させた構成です（[loadtest.md](docs/loadtest.md)）。

| 接続数 | メッセージ/秒 | 配信/秒 | 送信確認 p50 / p99 | エラー | サーバー CPU / RAM |
|---|---|---|---|---|---|
| 10,000 | 333 | 8,700 | 2 / 134 ms | 0 | 7.4コア / 1.3 GB |

## ドキュメント

| | |
|---|---|
| [status.md](docs/status.md) | 現在の機能、次の予定、既知の制限 |
| [design.md](docs/design.md) | 設計上の決定（D1–D13）とその理由 |
| [client-guide.md](docs/client-guide.md) | プラットフォームに依存しないクライアント実装ガイド |
| [building-apps.md](docs/building-apps.md) · [marketplace.md](docs/marketplace.md) | 複数サーバー向けアプリ開発、カタログ、ポリシー、独自のマーケットプレイス |
| [operations.md](docs/operations.md) · [configuration.md](docs/configuration.md) | インストール、TLS、監視、バックアップ、アップグレード、全設定項目 |
| [notifications.md](docs/notifications.md) · [mail.md](docs/mail.md) | 通知の送信条件、プッシュ暗号化、ゲートウェイ、メールプロバイダーとテンプレート |
| [search.md](docs/search.md) · [i18n.md](docs/i18n.md) | 言語ごとの検索規則、翻訳 |
| [admin-console.md](docs/admin-console.md) | ロールごとのコンソール表示範囲 |
| [releasing.md](docs/releasing.md) · [CHANGELOG.md](CHANGELOG.md) | バージョン、互換性、イメージ |

## 開発

```sh
./scripts/test.sh                                      # 一時的な PostgreSQL と SeaweedFS を使って119件のテストを実行
./scripts/loadtest.sh                                  # 1万接続の負荷テスト
docker run --rm -v "$PWD:/w" -w /w bufbuild/buf lint   # プロトコルのリント
```

JDK 21 で Kotlin、Ktor、コルーチン、jOOQ、Flyway を使用し、DI フレームワークは使用しません。`proto/` はスキーマ、`protocol/` は生成されたクラス、`server/` はサーバー（`me.startupme.orbits`）、`loadtest/` は負荷生成器、`examples/` はエージェントとアプリの例です。すべてのプルリクエストでリント、`buf breaking`、テストを実行します。コントリビュートは [CONTRIBUTING.md](CONTRIBUTING.md)、セキュリティ問題の報告は [SECURITY.md](SECURITY.md) を参照してください。

## ライセンス

Copyright © 2026 Startup Meme Lab. サーバーは [AGPL-3.0-only](LICENSE) です。実行・変更・ホストが可能ですが、変更した版をネットワーク経由で利用者に提供する場合はソースも提供してください（`/source`、`ORBITS_SOURCE_URL` で設定）。[`proto/`](proto) のプロトコルと [`examples/`](examples) は [Apache-2.0](proto/LICENSE) なので、クライアント・ボット・アプリは任意のライセンスで利用できます。コントリビュートには [CLA](CLA.md) が適用されます。
