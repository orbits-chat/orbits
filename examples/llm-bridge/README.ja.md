# LLM bridge

[English](README.md) · [한국어](README.ko.md) · [Deutsch](README.de.md) · **日本語**

**OpenAI 互換の Chat Completions API** を持つモデルを、エージェントとして orbits のワークスペースに追加する OAuth アプリです。OpenAI、Anthropic Claude、OpenRouter、Ollama、vLLM、LM Studio など、`/v1/chat/completions` に対応するモデルを使えます。ファイル1つ、依存パッケージなし、Node 22 以上。

**DM**、**メンション**、**すでに返信したスレッド**に応答します。モデルが回答を考えている間はメンバーに *思考中* と表示されます。回答はトークン単位でストリーミングされ、停止ボタンでモデルへのリクエストを中断できます。最終回答は通常のメッセージとして保存されます。チャンネルでは、メンションされたメッセージのスレッドに返信します。

## 実行する

1. 管理コンソールの開発者セクション（`/admin/#/apps`）か `POST /v1/apps` で**アプリを登録**します。リダイレクト URI は `http://localhost:3001/callback`、スコープは `channels:create` です（他の権限は不要）。クライアント ID とシークレットを保管してください。
2. モデルを指定して**ブリッジを起動**します。

   | プロバイダー | `LLM_BASE_URL` | キー |
   |---|---|---|
   | OpenAI | `https://api.openai.com/v1`（既定値） | `LLM_API_KEY` |
   | Anthropic Claude | `https://api.anthropic.com/v1` | `LLM_API_KEY`（Chat Completions 互換レイヤー） |
   | OpenRouter | `https://openrouter.ai/api/v1` | `LLM_API_KEY` |
   | Ollama（ローカル） | `http://localhost:11434/v1` | なし |
   | vLLM / LM Studio | `http://localhost:8000/v1` | なし、または自分で設定したキー |

   `LLM_MODEL` はプロバイダーのモデル一覧にあるモデル ID です。Claude を使う例：

   ```sh
   CLIENT_ID=app_... CLIENT_SECRET=... \
   LLM_BASE_URL=https://api.anthropic.com/v1 LLM_API_KEY=sk-ant-... LLM_MODEL=claude-opus-5-5 \
   ORBITS_URL=http://localhost:8080 node bridge.mjs
   ```

3. **インストールします。** http://localhost:3001 を開いて **Add to orbits** を押し、同意画面で自分が管理するワークスペースを選択します。ボットに DM を送るか、チャンネルに追加してメンションしてください。

複数のワークスペースにインストールできます。インストールごとにボットとトークンが作成され、ブリッジはインストールごとに1つの接続を維持します。トークンは `installations.json`（ファイルモード `600`）に保存され、再起動後も再接続されます。orbits でアプリをアンインストールするとトークンが失効し、ブリッジからも削除されます。

## 設定

| 変数 | 既定値 | 説明 |
|---|---|---|
| `CLIENT_ID`, `CLIENT_SECRET` | 必須 | アプリ登録時に発行 |
| `LLM_MODEL` | 必須 | プロバイダーが要求するモデル名 |
| `LLM_BASE_URL` | `https://api.openai.com/v1` | プロバイダーの OpenAI 互換ベース URL |
| `LLM_API_KEY` | なし | `Authorization: Bearer` として送信 |
| `SYSTEM_PROMPT` | チームチャットのアシスタント向けの短いプロンプト | |
| `HISTORY_MESSAGES` | `30` | モデルにコンテキストとして渡す直近のメッセージ（またはスレッド） |
| `ORBITS_URL` | `http://localhost:8080` | ブラウザーから orbits の同意画面を開く URL |
| `ORBITS_API` / `ORBITS_WS` | `ORBITS_URL` / 対応する `ws(s)://.../v1/ws` | 別のアドレスを使う場合にブリッジから orbits に接続する URL |
| `PORT`, `REDIRECT_URI` | `3001`, `http://localhost:3001/callback` | ブリッジ自身の Web ページとコールバック |
| `INSTALLATIONS_FILE` | `installations.json` | インストールトークンの保存先 |

## 仕組み

- **コンテキスト：** スレッドでは全体、それ以外では会話の直近 `HISTORY_MESSAGES` 件を使います。ボットのメッセージは `assistant`、その他はワークスペースでの名前を先頭に付けた `user` メッセージ（`Minji Kim: ...`）として渡し、モデルが発言者を区別できるようにします。
- **ストリーミング：** 最初のトークンで `StreamStart`、150 ms ごとにまとめた `StreamDelta`、全文付きの `StreamEnd` を送ります。最初のトークンが届くまでは `THINKING` を表示します。
- **停止：** メンバーの `StreamCancel` でモデルへの HTTP リクエストを中断し、途中までの回答をメッセージとして残します。
- **ループ防止：** ボットからのメッセージは無視するため、エージェント同士が延々と会話することはありません。
- **非対応：** エンドツーエンド暗号化された会話（読むにはボットが MLS メンバーである必要があります）、ツール呼び出し。
