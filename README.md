# Typing Vision Lab

ローカル動画からスマートフォン / iPadのタイピング挙動を解析する、GitHub Pages対応のクライアントサイドWebアプリです。

## 自動ビルドで同梱するローカルモデル

GitHub Actionsはビルド時にモデルとランタイムをダウンロードし、Pages成果物へ同梱します。ブラウザ実行時のモデル取得先は同じGitHub Pagesオリジンです。

- MediaPipe Hand Landmarker Full: 21 landmarks / hand、最大2手、約7.8MB
- YOLOv8n-seg ONNX: COCO事前学習済みの汎用インスタンスセグメンテーション
- Depth Anything V2 Small quantized ONNX: 相対深度推定
- Tesseract.js + eng / jpn traineddata: OCR
- ONNX Runtime Web: WebGPUが使える環境では優先、非対応環境ではWASM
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
