package io.localcodex.agent.core

/**
 * Small, deterministic read-only fast path for unambiguous user requests.
 * It deliberately recognizes only exact, single-operation phrases. Everything else
 * must go through the normal model loop so this path never guesses user intent.
 */
object DirectReadTools {
    enum class Operation { LIST_WORKSPACE, READ_FILE, SHA256, COUNT_LINES, COUNT_BYTES, ZIP_INFO, APK_INFO }
    data class Request internal constructor(val operation: Operation, val path: String = "")
    data class Result(val operation: Operation, val text: String, val success: Boolean = true)

    /** Returns null when the wording is not an exact supported read-only request. */
    fun recognize(input: String): Request? {
        val value = normalize(input)
        if (value.lowercase(java.util.Locale.ROOT) in LIST_PHRASES) return Request(Operation.LIST_WORKSPACE)
        val command=TERMINAL_PATTERN.matchEntire(value)
        val match = READ_PATTERN.matchEntire(value)
        val operation=if(command!=null) when(command.groupValues[1].lowercase(java.util.Locale.ROOT)) {
            "sha256sum","вычисли sha-256 файла" -> Operation.SHA256
            "wc -l","посчитай строки в файле" -> Operation.COUNT_LINES
            "wc -c","посчитай байты в файле" -> Operation.COUNT_BYTES
            "zipinfo","проверь архив" -> Operation.ZIP_INFO
            "apkinfo","проверь apk" -> Operation.APK_INFO
            else -> return null
        } else if(match!=null) Operation.READ_FILE else return null
        val path = command?.groupValues?.get(2) ?: match!!.groupValues[1]
        // Keep this fast path deliberately narrow: one relative filename/path, no prose.
        if (path.isBlank() || path.length > 256 || path.startsWith(".") || path.startsWith("/") ||
            path.contains("..") || path.contains('\\') || path.any { it.isWhitespace() }) return null
        return Request(operation, path)
    }

    /** Executes only an already-recognized read. No model or mutation is involved. */
    fun run(input: String, workspace: WorkspaceTools, terminal: SafeTerminal? = null, cancelled: () -> Boolean = { false }): Result? {
        val request = recognize(input) ?: return null
        check(!cancelled()) { "Operation cancelled" }
        return try {
            val diagnostic=when(request.operation) {
                Operation.SHA256 -> SafeTerminal.Operation.SHA256
                Operation.COUNT_LINES -> SafeTerminal.Operation.COUNT_LINES
                Operation.COUNT_BYTES -> SafeTerminal.Operation.COUNT_BYTES
                Operation.ZIP_INFO -> SafeTerminal.Operation.ZIP_INFO
                Operation.APK_INFO -> SafeTerminal.Operation.APK_INFO
                else -> null
            }
            if(diagnostic!=null){
                val result=terminal?.execute(SafeTerminal.Request(diagnostic,request.path),cancelled)
                    ?: return Result(request.operation,"Терминальный инструмент недоступен.",false)
                return Result(request.operation,result.output,result.ok)
            }
            val result = when (request.operation) {
                Operation.LIST_WORKSPACE -> workspace.list("", cancelled)
                Operation.READ_FILE -> workspace.execute(WorkspaceAction.Read(request.path)) as ToolResult.Text
                else -> error("Unreachable diagnostic operation")
            }
            check(!cancelled() && !Thread.currentThread().isInterrupted) { "Operation cancelled" }
            val safe = result.text
            if (Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----").containsMatchIn(safe) ||
                safe.any { it.isISOControl() && it !in setOf('\n', '\r', '\t') }) {
                Result(request.operation, "Файл содержит неподдерживаемые или защищённые данные.", false)
            } else {
                val visible = safe.map { if(it.code in 0x202a..0x202e || it.code in 0x2066..0x2069) ' ' else it }.joinToString("")
                val limit = 8000
                val prefix = if (visible.length > limit && visible[limit - 1].isHighSurrogate()) visible.take(limit - 1) else visible.take(limit)
                Result(request.operation, prefix + if(visible.length > limit) "\n[Показана только первая часть файла]" else "")
            }
        } catch (_: IllegalArgumentException) {
            // Do not disclose whether a hidden, credential, or invalid path exists.
            Result(request.operation, "Не удалось безопасно прочитать запрошенный файл.", false)
        }
    }

    private fun normalize(raw: String): String = raw.trim().replace(Regex("\\s+"), " ")
        .removeSuffix(".")

    private val LIST_PHRASES = setOf(
        "покажи список файлов рабочей папки",
        "покажи список файлов в рабочей папке",
        "покажи файлы рабочей папки",
        "список файлов рабочей папки",
        "list files in workspace",
        "show workspace files",
        "show files in workspace",
        "list workspace files"
    )
    private val TERMINAL_PATTERN = Regex("(sha256sum|wc -l|wc -c|zipinfo|apkinfo|проверь архив|проверь apk|вычисли sha-256 файла|посчитай строки в файле|посчитай байты в файле) ([a-z0-9][a-z0-9._/-]{0,255})", RegexOption.IGNORE_CASE)
    private val READ_PATTERN = Regex("(?:прочитай файл|прочитать файл|прочитай|прочитать|read file|read) ([a-z0-9][a-z0-9._/-]{0,255})", RegexOption.IGNORE_CASE)
}
