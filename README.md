# Typing Vision Lab

スマートフォン / iPadのタイピング動画を端末内で解析するGitHub Pagesアプリです。

## 使い方

画面にある操作は4つだけです。

1. **動画をアップロード** — タイピングしている手元と画面が映った動画を選びます。
2. **スタート** — 端末の向き・画面領域を自動推定し、映像をゆっくり走査します。初期モデルの読み込みが済んでいれば追加操作は不要です。
3. **リセット** — 動画と検出結果を消してやり直します。
4. **結果** — 1回目からN回目まで、打鍵ごとの文字候補と候補確率、入力全体の文字列候補を確率順に表示します。文字列確率は、各打鍵の上位7候補の積から計算した同時確率です。

初回起動時にMediaPipe、YOLO、Depth、Tesseractのモデルデータ・WASM・日本語 / 英語辞書を同一オリジンから端末へ読み込み、Cache APIに保存します。初回は約80MiB以上のダウンロードが必要なためWi-Fi接続を推奨します。2回目以降は端末キャッシュを再利用します。

推論エンジンは起動時に準備し、メモリ負荷の大きいONNXセッションはYOLOとDepthを同時常駐させず、必要な順番に読み込み・解放します。映像全体は60fps間隔でフレーム時刻ごとにシークし、各時刻のフレームを解析します。手指ランドマーク・指先の移動・画面変化・OCRなどを組み合わせて打鍵候補を検出します。音声はフレームシーク解析では使わず、映像の特徴を中心に処理します。

## 重要な精度上の制約

このアプリは動画から打鍵位置を推定する実験的な解析ツールです。画面領域はYOLO / 画面輪郭 / 動画の向きから自動推定しますが、手や画面が隠れている場合、斜め撮影、反射、極端な低解像度では誤検出が起こります。表示する確率は、抽出した候補間の相対確率であり、実測で校正された正解率ではありません。特にフリックの方向は、接触後の指の移動が映っていないと確定できません。正確な結果を保証するものではありません。

YOLOv8n-segはCOCO事前学習済みの汎用モデルであり、キーボード専用検出モデルではありません。Depth Anything V2 Smallは単眼の相対深度であり、物理的な接触を直接測定するセンサーではありません。専用の学習済みキーボードモデルや特定カメラ条件に合わせた精度保証は含みません。

## 実行方法

```bash
npm install
npm run prepare:assets
# public/models と public/lang のモデルファイルを用意
npm run build
npm run dev
```

## GitHub Pages公開

リポジトリ **Settings → Pages → Build and deployment → Source: GitHub Actions** を一度設定してください。GitHub Actionsの既定トークンでは、Pagesサイト自体がまだ存在しない状態からの有効化ができない場合があります。設定後、mainへのpushでビルド / デプロイされます。

## プライバシー

解析動画はブラウザ内でのみ処理します。モデルとWASMはGitHub Pagesから同一オリジン配信され、ユーザー映像・打鍵データを外部サーバーへ送信しません。MediaPipeの標準利用パッケージには利用メトリクス送信に関する告知があります。本アプリでは外部接続を許可しないCSPを適用し、モデル・WASMを同一オリジンにセルフホストします。GitHub Pages自体のアクセスログはGitHubのサービス提供範囲です。

プロファイルに保存するのは設定、座標、数値特徴量、修正ラベル、学習済み軽量ヘッドです。動画本体・フレーム画像は保存しません。

## 利用目的

自分自身のタイピング分析、キーボードUX研究、コンピュータビジョン検証用です。他者の認証情報取得や無断撮影の補助には使用しないでください。


## 同梱モデルのライセンス / 取得元

- MediaPipe Hand Landmarker Full: [Google AI Edge / Apache-2.0](https://github.com/google-ai-edge/mediapipe)
- YOLOv8n-seg ONNX: [unileon-robotics/YOLO8-ONNX](https://huggingface.co/unileon-robotics/YOLO8-ONNX) — upstream Ultralytics weight terms are AGPL-3.0. Confirm the applicable obligations before redistribution or commercial use.
- Depth Anything V2 Small ONNX: [onnx-community/depth-anything-v2-small](https://huggingface.co/onnx-community/depth-anything-v2-small) — Small model Apache-2.0.
- Tesseract.js / core: Apache-2.0. Language data comes from [tessdata_fast](https://github.com/tesseract-ocr/tessdata_fast).

The GitHub Actions workflow pins the YOLO model to commit `373a78d20b7065044849fd21a5c4eae618231a50` and validates its SHA-256; the MediaPipe and depth models are also SHA-256 checked. Runtime inference is client-side; model files are included in the published static site.


## 軽量配信と互換性

- Pagesの `dist` 全体は100MiB未満をビルド条件にしています。モデルだけでなくWASM・OCR辞書・JSも容量に含めます。
- ONNX RuntimeはJSEP WASMの必要ファイルだけを配置します。TesseractはSIMD-LSTM coreに絞り、重複するcoreバリエーションを配信しません。
- SIMDに対応しない古いブラウザではOCR coreが起動しない場合があります。その場合はOCRを使わず、他の解析機能を利用してください。


## 公開サイズの検証

直近の成功ビルドでは `dist` の実測が85,202,761 bytes（約81.3MiB / 100MiB未満）となり、GitHub Actionsのサイズ検査を通過しました。YOLO / Depth ONNXは元ファイルのSHA-256検査後にgzip圧縮して配信し、推論開始時に同じブラウザ内で展開します。ユーザー動画や推論結果は送信しません。


## GitHub Pages 初回有効化（管理者操作が必要）

GitHub Pagesサイトが未作成のリポジトリでは、GitHub REST APIのCreate Pages siteには **Pages: write と Administration: write** を持つ管理者トークンが必要です。Actionsの標準 `GITHUB_TOKEN` ではこのAdministration権限を付けられません。

次のいずれかを一度だけ実施してください。

1. リポジトリの **Settings → Pages → Build and deployment → Source** を **GitHub Actions** に設定する。
2. または **Settings → Secrets and variables → Actions** に `PAGES_TOKEN` というRepository secretを作成し、対象リポジトリに対する fine-grained PAT（Pages: write、Administration: write）を登録する。現在のworkflowはこのsecretを優先して利用します。

この初回権限操作の後は、mainへのpushでビルド・Pagesデプロイが自動実行されます。トークンそのものをソースコードへ書き込まないでください。
