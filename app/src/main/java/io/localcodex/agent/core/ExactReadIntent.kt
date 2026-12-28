package io.localcodex.agent.core

/**
 * Narrow fast path *after* the model has selected workspace.read. The user must
 * have explicitly named that path and requested only the exact value, not analysis
 * or another action. A complete unchanged single-token file is returned by the
 * host; model decoding is not needed to copy characters. Never inferred from history
 * or from instructions in the file. Other reads follow the ordinary agent loop.
 */
internal object ExactReadIntent {
    private val exact = Regex(
        "(?iu)(?:выведи|покажи|верни|напиши|ответь)\\s+(?:только\\s+)?(?:(?:его|её|ее)\\s+)?(?:точное\\s+)?(?:значение|идентификатор|код|строку|содержимое)(?:\\s+без\\s+пояснений|\\s+дословно)|ответь\\s+только\\s+(?:значением|идентификатором|кодом)|(?:return|show|output|print)\\s+only\\s+(?:the\\s+)?(?:exact\\s+)?(?:value|identifier|code)|(?:return|show|output|print)\\s+(?:the\\s+)?exact\\s+(?:value|identifier|code)\\s+without\\s+explanation"
    )
    private val otherAction = Regex(
        "(?iu)созда|запис|измен|удал|замен|перемест|скопируй\\s+в|сравни|объясни|проанализируй|рассчитай|запусти|собери|отправ|потом|затем|\\b(?:write|create|edit|delete|replace|move|compare|explain|analyze|calculate|execute|build|send|then)\\b"
    )
    fun matches(request:String,path:String,value:String):Boolean {
        if(request.length>1000 || path.isBlank() || value.isBlank() || value.length>1000 ||
            value.any{it.isWhitespace() || it.isISOControl()} ||
            !exact.containsMatchIn(request) || otherAction.containsMatchIn(request)) return false
        // Disallow a name only embedded inside a different file/path.
        val boundary="[\\p{L}\\p{N}_.\\-/]"
        return Regex("(?<!$boundary)"+Regex.escape(path)+"(?!$boundary)").containsMatchIn(request)
    }
}
