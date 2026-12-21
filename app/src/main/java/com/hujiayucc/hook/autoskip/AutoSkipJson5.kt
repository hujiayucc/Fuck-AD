package com.hujiayucc.hook.autoskip

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import li.songe.json5.Json5
import org.json.JSONArray
import org.json.JSONObject

internal object AutoSkipJson5 {
    private const val MAX_DEPTH = 128
    private const val MAX_STRUCTURE_TOKENS = 250_000

    fun parse(raw: String): Any {
        require(raw.length <= MAX_RULE_BYTES) { "Rule document is too large" }
        val text = raw.trimStart().removePrefix("\uFEFF")
        return Json5.parseToJsonElement(checkAndNormalize(text)).toOrgJson()
    }

    private fun JsonElement.toOrgJson(depth: Int = 0): Any {
        require(depth <= MAX_DEPTH) { "Rule document nesting exceeds $MAX_DEPTH levels" }
        return when (this) {
            is JsonObject -> JSONObject().also { obj ->
                for ((key, value) in this) obj.put(key, value.toOrgJson(depth + 1))
            }
            is JsonArray -> JSONArray().also { array ->
                for (value in this) array.put(value.toOrgJson(depth + 1))
            }
            JsonNull -> JSONObject.NULL
            is JsonPrimitive -> {
                if (isString) content
                else booleanOrNull ?: longOrNull ?: doubleOrNull?.takeIf { it.isFinite() } ?: content
            }
        }
    }

    // Older rule imports accepted backticks as an additional string delimiter.
    private fun checkAndNormalize(text: String): String {
        val backtick = '`'
        val result = if (backtick in text) StringBuilder(text.length) else null
        var quote: Char? = null
        var depth = 0
        var structureTokens = 0
        var index = 0
        while (index < text.length) {
            val c = text[index++]
            when {
                quote != null -> when {
                    c == '\\' && index < text.length -> {
                        val escaped = text[index++]
                        if (quote != backtick || escaped != backtick) result?.append(c)
                        result?.append(escaped)
                        if (quote == backtick && escaped == '\r' && text.getOrNull(index) == '\n') {
                            result?.append(text[index++])
                        }
                    }
                    c == quote -> {
                        result?.append(if (quote == backtick) '"' else c)
                        quote = null
                    }
                    quote == backtick -> when (c) {
                        '"' -> result?.append("\\\"")
                        '\n' -> result?.append("\\n")
                        '\r' -> result?.append("\\r")
                        else -> result?.append(c)
                    }
                    else -> result?.append(c)
                }
                c == '"' || c == '\'' || c == backtick -> {
                    quote = c
                    result?.append(if (c == backtick) '"' else c)
                }
                c == '/' && text.getOrNull(index) == '/' -> {
                    val start = index - 1
                    while (index < text.length && text[index] !in "\r\n\u2028\u2029") index++
                    result?.append(text, start, index)
                }
                c == '/' && text.getOrNull(index) == '*' -> {
                    val start = index - 1
                    val end = text.indexOf("*/", index + 1)
                    if (end == -1) return result?.append(text, start, text.length)?.toString() ?: text
                    index = end + 2
                    result?.append(text, start, index)
                }
                else -> {
                    when (c) {
                        '{', '[' -> {
                            require(++depth <= MAX_DEPTH) { "Rule document nesting exceeds $MAX_DEPTH levels" }
                            structureTokens++
                        }
                        '}', ']' -> if (depth > 0) depth--
                        ',' -> structureTokens++
                    }
                    require(structureTokens <= MAX_STRUCTURE_TOKENS) { "Rule document has too many values" }
                    result?.append(c)
                }
            }
        }
        return result?.toString() ?: text
    }
}
