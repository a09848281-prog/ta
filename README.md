# Typing Vision Lab

ローカル動画からスマートフォン / iPadのタイピング挙動を解析する、GitHub Pages対応のクライアントサイドWebアプリです。

## 自動ビルドで同梱するローカルモデル

GitHub Actionsはビルド時にモデルとランタイムをダウンロードし、Pages成果物へ同梱します。ブラウザ実行時のモデル取得先は同じGitHub Pagesオリジンです。不要なWASMバリエーションを除外し、dist全体が100MiBを超える場合はビルドを失敗させます。

- MediaPipe Hand Landmarker Full: 21 landmarks / hand、最大2手、約7.8MB
- YOLOv8n-seg ONNX: COCO事前学習済みの汎用インスタンスセグメンテーション（AGPL-3.0由来の重み）
- Depth Anything V2 Small quantized ONNX: 相対深度推定（Smallモデル Apache-2.0）
- Tesseract.js SIMD-LSTM core + eng / jpn traineddata: OCR（WebAssembly SIMD対応ブラウザ向け）
- ONNX Runtime Web: WASM専用エントリーポイントでCPU推論。ONNXモデルはgzip圧縮して配信し、推論時にブラウザ内で展開
- Browser audio onset analysis: Web Audio APIによる局所的な打鍵音アタック検出
- Temporal calibration head + local character N-gram: 正解ラベルを使ったローカル適応

## 重要な精度上の制約

YOLOv8n-segの標準COCOクラスは「スマートフォンの画面・ソフトウェアキーボード」専用に学習されたモデルではありません。携帯端末の候補検出や粗い領域推定には使えても、キー領域を正確に自動分割する保証はありません。4隅手動キャリブレーションとグリッド微調整を残しています。専用キーボード検出精度を求める場合は、本人が撮影・ラベル付けした端末映像データで専用YOLO-Segを学習・評価してください。

Depth Anything V2 Smallは単眼の相対深度です。物理的な接触 / 1cmのホバーを直接測るセンサーではないため、MediaPipeの指先軌跡・深度差・キーUI変化・音響アタックと統合します。実測データで閾値を調整してください。

モデルの容量合計・実行時メモリ・速度はビルドログに出力します。iPad 9 / iOS SafariではWebGPUが利用できない場合があるためWASMへフォールバックし、Depth / YOLOはユーザーが明示実行したときのみ初期化する設計です。すべてのモデルを同時常駐させる設計ではありません。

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
