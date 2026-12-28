package io.localcodex.agent.core

/** Small dependency-free JSON value/parser used at the model boundary. */
internal sealed interface JsonValue {
    data class Obj(val fields: Map<String, JsonValue>) : JsonValue
    data class Arr(val values: List<JsonValue>) : JsonValue
    data class Str(val value: String) : JsonValue
    data class Num(val value: Double) : JsonValue
    data class Bool(val value: Boolean) : JsonValue
    data object Null : JsonValue
}

internal object Json {
    fun parse(source: String): JsonValue = Parser(source).parse()
    fun stringify(value: JsonValue): String = buildString { appendValue(value) }
    fun obj(vararg pairs: Pair<String, JsonValue>) = JsonValue.Obj(linkedMapOf(*pairs))
    fun str(value: String) = JsonValue.Str(value)
    fun arr(values: List<JsonValue>) = JsonValue.Arr(values)

    private fun StringBuilder.appendValue(v: JsonValue) {
        when (v) {
            is JsonValue.Obj -> { append('{'); v.fields.entries.forEachIndexed { i, e -> if (i > 0) append(','); appendQuoted(e.key); append(':'); appendValue(e.value) }; append('}') }
            is JsonValue.Arr -> { append('['); v.values.forEachIndexed { i, x -> if (i > 0) append(','); appendValue(x) }; append(']') }
            is JsonValue.Str -> appendQuoted(v.value)
            is JsonValue.Num -> append(v.value)
            is JsonValue.Bool -> append(v.value)
            JsonValue.Null -> append("null")
        }
    }
    private fun StringBuilder.appendQuoted(s: String) {
        append('"'); s.forEach { c -> when (c) { '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t"); else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c) } }; append('"')
    }

    private class Parser(private val s: String) {
        private var i = 0
        fun parse(): JsonValue { skip(); val v = value(0); skip(); require(i == s.length) { "Trailing JSON data" }; return v }
        private fun value(depth:Int): JsonValue { require(depth <= 64) { "JSON nesting limit exceeded" }; skip(); require(i < s.length) { "Unexpected end of JSON" }; return when (s[i]) {
            '{' -> obj(depth); '[' -> array(depth); '"' -> JsonValue.Str(string()); 't' -> { literal("true"); JsonValue.Bool(true) }; 'f' -> { literal("false"); JsonValue.Bool(false) }; 'n' -> { literal("null"); JsonValue.Null }; else -> number()
        } }
        private fun obj(depth:Int): JsonValue.Obj { i++; skip(); val m = linkedMapOf<String, JsonValue>(); if (take('}')) return JsonValue.Obj(m); while (true) { skip(); require(i < s.length && s[i] == '"') { "Object key expected" }; val k = string(); skip(); require(take(':')) { "Colon expected" }; require(!m.containsKey(k)) { "Duplicate JSON key" }; m[k] = value(depth+1); skip(); if (take('}')) break; require(take(',')) { "Comma expected" } }; return JsonValue.Obj(m) }
        private fun array(depth:Int): JsonValue.Arr { i++; skip(); val a = mutableListOf<JsonValue>(); if (take(']')) return JsonValue.Arr(a); while (true) { a += value(depth+1); skip(); if (take(']')) break; require(take(',')) { "Comma expected" } }; return JsonValue.Arr(a) }
        private fun string(): String { require(take('"')); val out = StringBuilder(); while (i < s.length) { val c = s[i++]; if (c == '"') return out.toString(); if (c != '\\') { require(c.code >= 0x20) { "Control character in string" }; out.append(c); continue }; require(i < s.length) { "Bad escape" }; when (val e = s[i++]) { '"', '\\', '/' -> out.append(e); 'b' -> out.append('\b'); 'f' -> out.append('\u000c'); 'n' -> out.append('\n'); 'r' -> out.append('\r'); 't' -> out.append('\t'); 'u' -> { require(i + 4 <= s.length); out.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }; else -> error("Bad escape") } }; error("Unclosed string") }
        private fun number(): JsonValue.Num { val start = i; if (s[i] == '-') i++; while (i < s.length && s[i].isDigit()) i++; if (i < s.length && s[i] == '.') { i++; while (i < s.length && s[i].isDigit()) i++ }; if (i < s.length && (s[i] == 'e' || s[i] == 'E')) { i++; if (i < s.length && (s[i] == '+' || s[i] == '-')) i++; while (i < s.length && s[i].isDigit()) i++ }; require(i > start); return JsonValue.Num(s.substring(start, i).toDouble()) }
        private fun literal(x: String) { require(s.startsWith(x, i)); i += x.length }
        private fun take(c: Char): Boolean { if (i < s.length && s[i] == c) { i++; return true }; return false }
        private fun skip() { while (i < s.length && s[i].isWhitespace()) i++ }
    }
}

internal fun JsonValue.asObject(): Map<String, JsonValue> = (this as? JsonValue.Obj)?.fields ?: error("JSON object expected")
internal fun JsonValue.asString(): String = (this as? JsonValue.Str)?.value ?: error("JSON string expected")
