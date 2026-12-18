# SimpleTune

フォルダ名順で再生するシンプルな Android Auto 対応ミュージックプレイヤー。ID3タグは使いません。

## 機能
- フォルダ名/ファイル名の自然順(昇順/降順切替)で、ライブラリ全体を順番に演奏
- 1画面: 上部=現在フォルダ・1つ上へ・並び順・検索・音声 / 中央=フォルダ内一覧 / 下部=曲名・シークバー(タップでジャンプ)・時間・音量/前/巻戻/再生停止/早送り/次
- Bluetooth 切断で一時停止(位置保持)、再接続で続きから再生。最後の曲・位置は再起動後も復元
- 部分一致検索(空白区切りAND)。結果ごとに「再生」か「フォルダを表示」を選択
- Android Auto: ルート先頭の「再生中」フォルダ(現在曲から後ろ)をホームの「おすすめ」に表示、フォルダ階層ブラウズ、検索、Google アシスタント音声操作(「〇〇を再生」「次の曲」「一時停止」等)
- 表示設定(アプリ上部の調整ボタン): Android Auto のタブに出すフォルダを最大20個まで選択(開いているフォルダを追加)、除外フォルダ(配下ごとタブ・再生・検索から外す)。未設定のときは「再生中」だけがタブに出る
- Android Auto の再生画面: 「🟦 再生中 / 🟥 次 / 🟩 次の次」の3曲分を表示(ファイル名は全角14文字、サブ行は17文字で切って折り返しを防止)
- 初期設定チェック(表示設定 →「初期設定チェック・診断ログ」): 電池の最適化の除外・低電力モード・未使用時の一時停止・Xiaomi の自動起動・各種許可の状態を表示し、直せる画面へジャンプ。機種変更時に上から順に直せる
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
- **最初の応答(`getRoot`/`getChildren`)で5個以上のタブを返すと、AA が SimpleTune を認識しなくなることがある(下の「車で Android Auto が不完全に起動する」参照)。本アプリは最初は4つだけ返し、AA 接続の5秒後に残りを増やして `notifyChildrenChanged` で通知する(v1.0.14〜、既定)。**
- 4つ以上になると、AA が先頭の3つをタブにし、残りを右端の「その他」にまとめて一覧表示する(DHU で確認)。上限は `LibraryRepo.MAX_TABS`(20)。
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

### 車で Android Auto が不完全に起動する (アイコンが一覧に出ない)
- 症状: エンジンをかけると SimpleTune の再生バーは出て音も鳴るが、AA のアプリ一覧にアイコンが無く、押しても「スマートフォンで開きました」になる。約半数の頻度。エンジン入れ直しや放置で治ることがある。
- **原因(2026-12-18 に実機でほぼ確定): 起動時の最初の応答でタブが5個以上だと、AA が SimpleTune を「メディアアプリ」と認めず一覧から外すことがある。** v1.0.14 の対策(最初は4タブ→5秒後に全タブ)で安定した(結果は下の「v1.0.14 の実験結果」)。以下は、そこに至るまでの調査記録(多くの仮説は否定された)。
- 調査当初に疑った点(結果的にはいずれも原因ではなかった):
  1. AA 開発者設定の「提供元不明のアプリ」が OFF/リセットされている(開発者モード自体が勝手に OFF になっていたことがある)。サイドロードしたアプリは ON のときだけ一覧に出る。
  2. Xiaomi(HyperOS)の「自動起動」が OFF。**ADB の `appops set <pkg> 10008 allow` では数十秒〜数分で元に戻る**(セキュリティセンターが自前の管理表で上書きする)。セキュリティ → アプリ → 権限 → 自動起動 の画面で切り替える。
  3. 省電力(電池の最適化)、低電力モード、「未使用の場合はアプリのアクティビティを一時停止」。
- 2026-12-11 の実機調査(エンジン ON・USB 接続で adb ログ採取)で分かったこと:
  - 不具合中、AA は SimpleTune を `playbackOnly=true`・コンポーネント `dev.onboard.simpletune/`(クラス名が空)として扱い、`getRoot` を一度も呼ばなかった(`GH.MediaPackageInfo: Got a component that doesn't exist`、`GH.MediaBCConnection: onConnectionFailed` を繰り返す)。
  - 「提供元不明のアプリ」は ON のままだった。サービスは有効・生存・システムから `MediaBrowserService` として解決できる状態で、アプリ側のサービス不在ではない。
  - 約15分後に自然回復した日もあれば、60分走っても治らない日もある。USB/adb 接続が直接の原因ではない。
  - 起動時に `MediaSessionCompat: Couldn't find a unique registered media button receiver` が出ていた。v1.0.7 で `androidx.media3.session.MediaButtonReceiver` をマニフェストに登録した(AA がセッションからサービスを特定できない疑いへの対策。効果は未検証)。
- v1.0.8 の切り分け用の変更: (1) セッション名(`MediaLibrarySession.setId`)をパッケージ名にした(Auxio と同じ。AA が `playbackOnly`・クラス名なしで扱う件の実験)。(2) 「表示設定」に「タブを4つに固定」スイッチ(ON で先頭4つだけ AA に出す。5つ目以降は保存したまま)。(3) 診断ログの `conn` に `auto=`(AA 補助コントローラーか)・`notif=` を追加。(4) メイン画面上部の虫アイコンで不具合発生時の状態を診断ログに記録。
- 不具合時に「最近使ったアプリ」を全消去して AA が作り直されると復帰した例がある(2026-12-12)。Auxio / Sazanami / Namida / Shuttle2 を調べたが同じ症状の既知報告は無かった(Namida・Shuttle2 に「AA を強制停止すると直る」例あり)。
- v1.0.9: Musicolet(Play 版で AA が安定)のマニフェストを調べ、AA 用メタデータ `com.google.android.gms.car.notification.SmallIcon`(車の画面の通知アイコン)を application と `PlaybackService` に追加した(効果は未検証)。Musicolet は自動起動 ignore・電池最適化の除外なしでも安定しているので、これらは原因ではなさそう。他の違い: Musicolet は一覧用サービス(`MediaBrowserServiceImpl`、FGS なし)と再生用サービス(`MusicService`)が別。
- 2026-12-14 の不具合(15:05)では、AA 起動の1.5秒後に lmkd が SimpleTune(キャッシュ状態)を終了していた。12/12 の不具合では終了は無く、全てを説明はしない。AA の内部ログ(`GH.*`)は、端末ログに 15:28 以降のみ出ていた(「デバッグログを強制」が不具合時に効いていなかった可能性)。
- v1.0.10: 画面上部の「載」「不」ボタン。車に乗る前に「載」(乗車前の状態を記録)、不具合を見つけたら「不」(状態を記録し、端末ログから AA の内部ログ `GH.*`/`CAR.*`・プロセスの起動/終了・lmkd・ワイヤレスデバッグの切断などを `files/saved/` に保存)。「初期設定チェック」画面にも「ここまでのログを保存」ボタンがある。端末ログを読むには `adb shell pm grant dev.onboard.simpletune android.permission.READ_LOGS` が必要(HyperOS ではシェルの権限付与が拒否されることがある。開発者向けオプションの「USBデバッグ(セキュリティ設定)」を ON にして再接続)。許可が無いときは自アプリのログだけ保存する。
- 調査用の端末設定(再起動で戻る): `adb tcpip 5555`(Wi-Fi が変わってもワイヤレスデバッグのように切れない)、`adb logcat -G 64M`。ワイヤレスデバッグは Wi-Fi の接続先が変わる(ワイヤレス AA が車の Wi-Fi に切り替える)と Android が自動で OFF にする(`AdbDebuggingManager: Detected wifi network change`)。
- 正常な接続では、AA の内部ログに `GH.AvailableAppFinder: App provider Media found available apps {…}` が出て、SimpleTune(`PlaybackService`)・Musicolet・YouTube Music などが並ぶ。不具合のときにこの一覧から SimpleTune が消えているかが、次の決め手。
- v1.0.13: 「不」ボタンは診断ログへの記録だけにした(端末ログの保存と許可ダイアログを廃止)。端末ログは帰宅後に PC から USB の `adb logcat -d -b all -v threadtime` で取る。アプリ内の「ここまでのログを保存」は、許可ダイアログ(`LogAccessDialogActivity`)の返事を待って最大 90 秒再試行するが、許可しても他アプリ(AA)のログが読めないことがあり(12/15 検証: 自アプリのプロセスのログのみ)、補助扱い。許可ダイアログの返事が遅れると logcat は 0 行で正常終了する(exit=0)ので、失敗に見えない点に注意。
- 12/15 18:47 の不具合(2回目): AA の `GH.DefaultAppManager: App validation failed for app=SimpleTune... reason=not available for category=MEDIA` → `getDefaultApp clearing invalid component`。保存済みの「前回のメディアアプリ」が、一覧に無いために無効と判断され消される。車載画面には SimpleTune のアイコンが無く、再生バーは YT Music が占有(写真は端末の `DCIM/Camera` にあった)。不具合の2回は AA の `:projection` プロセスが車の接続で冷間起動し、3〜4秒後に一覧を作っていた(正常の2回は先に起動済みで48秒・138秒後)。サンプルが少ない仮説。
- v1.0.11: 「載」「不」「ここまでのログを保存」が失敗していた不具合を修正(Media3 のプレイヤーをメインスレッド以外から読んでいた)。保存は完了まで約1分かかる。`READ_LOGS` は USB 接続で「USBデバッグ(セキュリティ設定)」を OFF→ON にした後の `pm grant` で通った(ワイヤレス経由では拒否された)。
- **12/14 17:04 の不具合で決定的な証拠が取れた**: AA の `GH.AvailableAppFinder: App provider Media found available apps` の一覧に **SimpleTune だけがなかった**(Musicolet・YouTube Music は有り)。同日 16:05・16:07 の正常な接続では SimpleTune が一覧に入っていた。AA は SimpleTune を「メディアアプリ」と認めておらず、再生セッションだけを見て `app=ComponentInfo{dev.onboard.simpletune/}`(空のクラス名)に接続しようとして失敗する(`Got a component that doesn't exist` / `Unable to start service ... cmp=dev.onboard.simpletune/ not found`)。アイコンが出ない・全画面プレイヤーに移れないのはその結果。
  - 端末の PackageManager には `PlaybackService` が正しく登録されていた。AA には `QUERY_ALL_PACKAGES` があり、可視性の制限ではない。
  - 不具合の接続では AA の `:projection` プロセスが 17:04:40 に新規起動しており、その直後(17:04:44)の一覧作成の時点で既に SimpleTune がなかった。それ以前のログに SimpleTune への接続失敗は無く、「過去の失敗を覚えて除外した」説はこのバッファの範囲では支持されない。
  - アプリの更新(インストール)直後に起きる、という説は否定(16:01 の更新の4分後は正常、12/11・12/12 の不具合は各日の更新より前)。
  - この時点のアプリ側は正常(サービス稼働、空きメモリ約2.7GB、lmkd の kill なし)。AA の設定は ON のまま(デバッグログを強制・提供元不明のアプリ)。
- v1.0.12: AA と同じ問い合わせ(`MediaBrowserService` を持つサービス)を自分で行い、結果(自分が含まれるか・他のアプリ・更新日時・installer・サービスの有効状態)を診断ログの `pm:` 行に記録する(サービス起動時、Bluetooth 出力追加時、AA 接続時、「載」「不」押下時)。診断用に `<queries>` を追加。
  - 次の不具合で `pm: 自分=★含まない` なら端末(PackageManager)側の原因、`自分=含む` なのに AA の一覧に無ければ AA 内部の判断(アプリ側では直せない可能性が高い)。
  - 12/14 17:27〜17:29 の3回の始動は全て正常で、`pm: 自分=含む`、`getRoot`、`getChildren 5/5` を確認。これが比較の基準。
  - 不具合が出たら: 乗る前に「載」→ 不具合で「不」(1分待つ)→ AA のアプリ一覧をスクリーンショット → 可能ならエンジンをかけたまま(AA を終了させない)USB で PC に接続して `dumpsys` を確認。
- 切り分け用に診断ログを持つ(アプリ内ファイル `files/diag.log`。「初期設定チェック・診断ログ」画面で共有/クリア)。記録内容: プロセス起動時の端末設定の状態(`env`)、サービスの起動/終了(`service`)、AA など接続元のパッケージ名(`conn`)、`getRoot`/`getChildren`(`browse`)、Bluetooth 接続での自動再開(`bt`)、再生状態(`player`)。
- 不具合が出たら、まずエンジンを切る前に診断ログを共有する。サービスが起動していなければ `service: onCreate` が無く、AA が接続していなければ `conn: connect pkg=com.google.android.projection.gearhead` が無い。

### v1.0.14 の実験結果と結論 (安定版)
- 仮説: 起動時の最初の応答でタブが5個以上だと AA が SimpleTune を認識しない(「タブを4つに固定」が ON なら以前から問題なしだった)。
- 実験: `getRoot`/`getChildren` は必ず4タブで返し、AA の `getRoot` から N 秒後に登録済みタブ(最大20)へ増やして `notifyChildrenChanged("d:")`(`PlaybackService.scheduleTabExpansion`)。設定は「表示設定」の「タブを4つに固定」+「5個以上のタブの挿入タイミング」(なし/5/10/15秒)。
- 結果: 挿入を40・20・10・5秒のどれにしても不具合は出ず、12/17〜12/18 で計12回前後が連続して正常だった(ログでも毎回 `getChildren -> 4/4` の後に `-> 6/6`)。従来は約50%の頻度で出ていたので、偶然ではまず説明できない。5秒で問題が無いので既定を「4つに固定 ON・5秒」にした。
- 仕組み(なぜ最初の応答が5個以上だと外れるか)は未解明。AA 内部の判断で、アプリ側でできるのは「最初に4つで返す」回避まで。
- 否定された仮説: インストール元の偽装(`adb install -i com.android.vending` でも朝の不具合が出た)/ 提供元不明の扱い(Musicolet 方式のダミーも同様に消えたが、タブ数が原因なら説明がつく)/ アプリ構造(Media3 か従来方式か)/ AA 開発者設定の夜間リセット(12/17 朝に AA のデバッグログが無くても正常だった)/ PackageManager が返さない(自己照会は常に「含む」)/ AA プロセスの冷間起動の競合。
- 注意: 5個以上のタブは AA 接続の5秒後に出るので、起動直後は4つ(5つ目以降は「その他」)。「その他」にまとまるのは3つ目以降なので、AA の画面上では先頭3タブ+その他の見た目は変わらない。
