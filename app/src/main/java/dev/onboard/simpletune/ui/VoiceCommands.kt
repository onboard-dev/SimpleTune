package dev.onboard.simpletune.ui

sealed class VoiceCommand {
    data object Play : VoiceCommand()
    data object Pause : VoiceCommand()
    data object Next : VoiceCommand()
    data object Previous : VoiceCommand()
    data object FastForward : VoiceCommand()
    data object Rewind : VoiceCommand()
    data object FolderUp : VoiceCommand()
    data object VolumeUp : VoiceCommand()
    data object VolumeDown : VoiceCommand()
    data object Search : VoiceCommand()
}

/** アプリ内マイクボタン用の簡易日本語/英語コマンド解釈。それ以外は検索語として扱う。 */
object VoiceCommands {
    private fun String.hasAny(vararg words: String) = words.any { contains(it, ignoreCase = true) }

    fun parse(raw: String): VoiceCommand {
        val t = raw.trim()
        return when {
            t.hasAny("フォルダ", "folder") && t.hasAny("上", "戻", "親", "up", "back") -> VoiceCommand.FolderUp
            t.hasAny("音量", "ボリューム", "volume") && t.hasAny("上げ", "大き", "アップ", "up") -> VoiceCommand.VolumeUp
            t.hasAny("音量", "ボリューム", "volume") && t.hasAny("下げ", "小さ", "ダウン", "down") -> VoiceCommand.VolumeDown
            t.hasAny("早送り", "早送", "fast forward", "forward") -> VoiceCommand.FastForward
            t.hasAny("巻き戻", "巻戻", "rewind") -> VoiceCommand.Rewind
            t.hasAny("次の曲", "次", "next", "skip") -> VoiceCommand.Next
            t.hasAny("前の曲", "前", "previous", "back") -> VoiceCommand.Previous
            t.hasAny("停止", "止め", "ストップ", "一時停止", "ポーズ", "stop", "pause") -> VoiceCommand.Pause
            t in setOf("再生", "再開", "プレイ", "play", "resume") -> VoiceCommand.Play
            else -> VoiceCommand.Search
        }
    }

    /** 「〇〇を再生」「〇〇をかけて」などから検索語 〇〇 を取り出す。 */
    fun searchTerm(raw: String): String =
        raw.trim()
            .replace(Regex("(を|の曲を?|を聞きたい|が聞きたい)?(再生|流して|かけて|検索|聞かせて)(して|してください|ください)?$"), "")
            .replace(Regex("^(play|search)\\s+", RegexOption.IGNORE_CASE), "")
            .trim()
}
