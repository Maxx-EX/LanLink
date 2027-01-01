# LanLink

**Android 専用の LAN 内ファイル転送アプリ。サーバーなし、クラウドなし、アカウントなし。**

Kotlin + C（NDK）で実装。データは同じ Wi-Fi 内の端末間を直接やり取りし、外部には一切送信しません。
受け取ったファイルは SHA-256 で全数検証し、一致しないものは破棄します。

[English](README.md) · [简体中文](README.zh-CN.md) · [한국어](README.ko.md) · [Русский](README.ru.md) · [Français](README.fr.md) · [Español](README.es.md)

## ダウンロード

**https://github.com/Maxx-EX/LanLink/releases/latest/download/LanLink.apk**

このリンクは固定です。リリースごとに同じ名前のファイルを差し替えるため、常に最新版を指します。

- 対応: Android 7.0（API 24）以上 / targetSdk 34
- ABI: arm64-v8a, armeabi-v7a, x86_64, x86
- 署名済み APK、約 2 MB

## 主な機能

- 同じ Wi-Fi の端末を自動検出（UDP ブロードキャスト、2 秒ごと、7 秒でタイムアウト）
- あらゆる形式のファイルを送信（動画・文書・書庫・アプリ）。ストレージ権限は不要
- テキスト送信、受信側はワンタップでコピー
- 進捗・速度・残り時間の表示、タスク単位のキャンセル
- **本物のレジューム**: 中断しても「そのバイト」から再開、最初からやり直しません
- **切断に強い**: 転送中に Wi-Fi が切れても最大 10 分・40 回まで待って自動再接続。相手の IP が変わっても追従します
- 手動開始: 自動起動を切り、必要なときだけ受信サービスを開けます
- 別サブネット: ブロードキャストが届かない場合は IP を手入力して接続
- **内蔵ダウンローダー**: HTTP Range による 1 / 4 / 8 / 16 スレッド分割ダウンロード、レジューム対応
- 受信ファイルは開く・共有・削除のほか、**システムの「ダウンロード」へ書き出し**（ギャラリーや WPS から見える）
- リキッドグラス UI。ぼかしは自前の C カーネルで計算するため、**Android 7/8/9 でも本物のぼかし**
- 診断ログ画面（エラーとクラッシュスタックを保存・共有）

## ビルド

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleRelease
```

AGP 8.4.2 / Kotlin 1.9.24 / Gradle 8.7 / JDK 17 / NDK 26.3、サードパーティ製ライブラリは未使用。

## ライセンス

MIT
