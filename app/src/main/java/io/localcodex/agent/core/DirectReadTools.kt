package io.localcodex.agent.core

/**
 * Small, deterministic read-only fast path for unambiguous user requests.
 * It deliberately recognizes only exact, single-operation phrases. Everything else
 * must go through the normal model loop so this path never guesses user intent.
 */
object DirectReadTools {
    enum class Operation { LIST_WORKSPACE, READ_FILE }
    data class Request internal constructor(val operation: Operation, val path: String = "")
    data class Result(val operation: Operation, val text: String, val success: Boolean = true)

    /** Returns null when the wording is not an exact supported read-only request. */
    fun recognize(input: String): Request? {
        val value = normalize(input)
        if (value.lowercase(java.util.Locale.ROOT) in LIST_PHRASES) return Request(Operation.LIST_WORKSPACE)
        val match = READ_PATTERN.matchEntire(value) ?: return null
        val path = match.groupValues[1]
        // Keep this fast path deliberately narrow: one relative filename/path, no prose.
        if (path.isBlank() || path.length > 256 || path.startsWith(".") || path.startsWith("/") ||
            path.contains("..") || path.contains('\\') || path.any { it.isWhitespace() }) return null
        return Request(Operation.READ_FILE, path)
    }

    /** Executes only an already-recognized read. No model or mutation is involved. */
    fun run(input: String, workspace: WorkspaceTools, cancelled: () -> Boolean = { false }): Result? {
        val request = recognize(input) ?: return null
        check(!cancelled()) { "Operation cancelled" }
        return try {
            val result = when (request.operation) {
                Operation.LIST_WORKSPACE -> workspace.list("", cancelled)
                Operation.READ_FILE -> workspace.execute(WorkspaceAction.Read(request.path)) as ToolResult.Text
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
    private val READ_PATTERN = Regex("(?:прочитай файл|прочитать файл|прочитай|прочитать|read file|read) ([a-z0-9][a-z0-9._/-]{0,255})", RegexOption.IGNORE_CASE)
}
