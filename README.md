# SimpleTune

フォルダ名順で再生するシンプルな Android Auto 対応ミュージックプレイヤー。ID3タグは使いません。

## 機能
- フォルダ名/ファイル名の自然順(昇順/降順切替)で、ライブラリ全体を順番に演奏
- 1画面: 上部=現在フォルダ・1つ上へ・並び順・検索・音声 / 中央=フォルダ内一覧 / 下部=曲名・シークバー(タップでジャンプ)・時間・音量/前/巻戻/再生停止/早送り/次
- Bluetooth 切断で一時停止(位置保持)、再接続で続きから再生。最後の曲・位置は再起動後も復元
- 部分一致検索(空白区切りAND)。結果ごとに「再生」か「フォルダを表示」を選択
- Android Auto: ルート先頭の「再生中」フォルダ(現在曲から後ろ)をホームの「おすすめ」に表示、フォルダ階層ブラウズ、検索、Google アシスタント音声操作(「〇〇を再生」「次の曲」「一時停止」等)
- 表示設定(アプリ上部の調整ボタン): Android Auto のタブに出すフォルダを最大10個まで選択(開いているフォルダを追加)、除外フォルダ(配下ごとタブ・再生・検索から外す)。未設定のときは「再生中」だけがタブに出る
- Android Auto の再生画面: 「🟦 再生中 / 🟥 次 / 🟩 次の次」の3曲分を表示(ファイル名は全角14文字、サブ行は17文字で切って折り返しを防止)
- アプリ内マイクボタン: 「次の曲」「早送り」「音量を上げて」「上のフォルダ」など + 曲名検索

## ビルド
Android Studio で開くか、Gradle 8.9 で `gradle :app:assembleDebug`。

## Android Auto で試す
Android Auto 開発者設定で「提供元不明のアプリ」を有効にすると、サイドロードしたアプリが表示されます。

## Android Auto 開発メモ (ハマりどころ)

### DHU(Desktop Head Unit)での確認手順
1. SDK Manager で `extras;google;auto` を入れる (`%LOCALAPPDATA%\Android\Sdk\extras\google\auto\desktop-head-unit.exe`)。
2. スマホの Android Auto 開発者設定 →「⋮」→「ヘッドユニットサーバーを起動」。開発者モードはバージョン表示を10回タップで切替(再度タップすると無効に戻ることがある)。
3. `adb forward tcp:5277 tcp:5277` してから DHU を起動。
- `adb install -r` 後や AA 側の強制停止後は、サーバー/DHU の再起動が必要。AA を強制停止するとサーバーも止まる。
- DHU は古いプロセス/画面キャッシュを引きずる。ビルドを入れ替えたら `am force-stop dev.onboard.simpletune` してから開き直す。
- ログ: `adb logcat -s SimpleTune:V AndroidRuntime:E`。ANR は `adb logcat | grep -i ANR`。ホスト側の制限は `SectionedItemTemplateIn` を grep。

### 一覧が「ぐるぐる」のまま進まない (ANR / デッドロック)
- 症状: DHU/AA でアプリを開くと読み込み中のスピナーが回り続ける。`onGetChildren` のログも出ない。
- 原因: `MediaLibrarySession.Callback.onGetLibraryRoot` の中で `awaitLibrary()` (IO でのライブラリ読み込み完了待ち) をしていた。
  AA(レガシー MediaBrowser) 経由の `onGetRoot` は media3 (`MediaLibraryServiceLegacyStub.onGetRoot`) が **メインスレッドで `future.get()` と同期待ち**する。
  一方 `scope` は `Dispatchers.Main.immediate` で、IO 完了後はメインスレッドで再開しようとするため、メインが待機中で戻れず **デッドロック → ANR**
  (`ANR in ... executing service PlaybackService, waited 200004ms`, スタックに `JobListenableFuture.get` → `onGetRoot`)。
- 起きる条件: プロセスのコールドスタート直後など、ライブラリが未ロードのときにルート要求が先に来た場合(競合なので毎回ではない)。
- 対策: `onGetLibraryRoot` ではライブラリを待たず、固定のルート項目を即返す。**同期待ちされるコールバックの中で、メインスレッドに戻る必要のある suspend を待たないこと。**
  (`onGetChildren` などの非同期コールバックでは待ってよい)

### 1画面に表示されるのは 20 件まで (超過分は切り捨て)
- 症状: フォルダ一覧が途中(例: 20 件目)で終わり、それ以降が表示されない。サービスは全件を返している。
- 原因: AA のホストが表示件数を制限している。ログに
  `SectionedItemTemplateIn: The host is restricting the number of visible items to 20 from the given 46`。
  `pageSize` は `Int.MAX_VALUE` で来るためページ分割では解決しない。件数制限は車載機/AA 側が決める。
- 対象: フォルダ・曲の区別なく、表示する項目の合計(サブフォルダ+曲)が対象。
- 対策: 項目が `HOST_ITEM_LIMIT`(20) を超えるときは、先頭の 19 件をそのまま見せ、20 件目を「続き: 先頭名 〜 末尾名」という仮想フォルダ `g:<path>|<from>|<to>` にする。
  続きを開いたときも同じ規則で再帰的に分割する(`PlaybackService.layoutGroups`)。再生キューは仮想フォルダの影響を受けない(実フォルダ単位)。
- 検索結果(`onGetSearchResult`)も同じ規則で分割する(仮想フォルダ ID は `s:<query>|<from>|<to>`)。

### Android Auto のタブ
- ルート直下の項目がそのままタブになる。本アプリは、ユーザーが設定したフォルダをルート直下として返す(`Library.tabs`)。未設定なら「再生中」だけ。
- 4つ以上になると、AA が先頭の3つをタブにし、残りを右端の「その他」にまとめて一覧表示する(DHU で確認)。上限は `LibraryRepo.MAX_TABS`(10)。
- タブの内容も 1 画面 20 件制限の対象(上記の「続き」で分割)。

### Android Auto の再生画面の表示
- 再生画面に出る文字は、メタデータの曲名/アーティストだけ(アルバム名は出ない)。行数・折り返しは AA が決める。
- 曲名に改行(`
`)を入れると、AA は 2 行で表示した(DHU で確認)。そこで 1 行目(曲名)に「🟦 今 + 改行 + 🟥 次」、サブ行(アーティスト)に「🟩 次の次」を入れている。
- メタデータは `ForwardingPlayer.getMediaMetadata()` を上書きして動的に作る(`PlaybackService.nowNextPlayer`)。曲が変わるとセッションが再取得する。
- 折り返し防止のため、ファイル名は表示幅(全角=1、半角=0.5)で切る(`PlaybackService.crop`)。

### こういうこともできる (Android Auto の再生画面)
- 再生画面は「曲名」「アーティスト」の文字列を自由に作って出せる。曲名の中に改行を入れると 2 行で表示されるので、**1 行目の枠で 2 曲分(今・次)、サブ行で 3 曲目**まで見せられる。
- 絵文字もカラーのまま表示される(DHU で確認)。🟦/🟥/🟩 のように色を変えると、どの行が今・次・次の次かが一目で分かる。
- 折り返さずに収めるには、あらかじめ表示幅で切っておく(全角14文字 / サブ行は17文字で、DHU の標準画面にちょうど収まる)。実機の車載画面は幅が違うので、`NOW_NEXT_WIDE` / `SUB_WIDE` で調整する。
- ほかにも、曲名・アーティストに入れる文字列を変えれば、フォルダ名・残り曲数・時刻など任意の情報を同じ方法で出せる(`PlaybackService.nowNextPlayer` の組み立てを変えるだけ)。
