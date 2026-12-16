package com.hujiayucc.hook.autoskip

internal object AutoSkipJson5 {
    private val JSON5_KEY_PATTERN_REGEX = Regex("""(?m)^\s*[_A-Za-z$][_A-Za-z0-9$]*\s*:""")

    fun normalize(raw: String): String {
        if (raw.isBlank()) return raw
        val withoutComments = stripJson5Comments(raw.removePrefix("\uFEFF"))
        if (!looksLikeJson5(withoutComments)) return withoutComments.trim()
        val normalizedStrings = normalizeJson5Strings(withoutComments)
        val quotedKeys = quoteJson5Keys(normalizedStrings)
        return removeTrailingCommas(quotedKeys).trim()
    }

    private fun looksLikeJson5(value: String): Boolean {
        val trimmed = value.trimStart()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return true
        return JSON5_KEY_PATTERN_REGEX.containsMatchIn(value)
    }

    private fun stripJson5Comments(value: String): String {
        val out = StringBuilder(value.length)
        var quote: Char? = null
        var index = 0
        while (index < value.length) {
            val c = value[index]
            if (quote != null) {
                out.append(c)
                if (c == '\\' && index + 1 < value.length) {
                    index += 1
                    out.append(value[index])
                } else if (c == quote) {
                    quote = null
                }
            } else {
                when {
                    c == '\'' || c == '"' || c == '`' -> {
                        quote = c
                        out.append(c)
                    }
                    c == '/' && value.getOrNull(index + 1) == '/' -> {
                        index += 2
                        while (index < value.length && value[index] != '\n' && value[index] != '\r') index += 1
                        if (index < value.length) out.append(value[index])
                    }
                    c == '/' && value.getOrNull(index + 1) == '*' -> {
                        index += 2
                        while (index + 1 < value.length && !(value[index] == '*' && value[index + 1] == '/')) index += 1
                        index += 1
                    }
                    else -> out.append(c)
                }
            }
            index += 1
        }
        return out.toString()
    }

    private fun normalizeJson5Strings(value: String): String {
        val out = StringBuilder(value.length)
        var quote: Char? = null
        var index = 0
        while (index < value.length) {
            val c = value[index]
            if (quote == null) {
                if (c == '\'' || c == '`') {
                    quote = c
                    out.append('"')
                } else {
                    if (c == '"') quote = c
                    out.append(c)
                }
            } else if (quote == '"') {
                out.append(c)
                if (c == '\\' && index + 1 < value.length) {
                    index += 1
                    out.append(value[index])
                } else if (c == '"') {
                    quote = null
                }
            } else {
                when (c) {
                    '\\' -> {
                        if (index + 1 < value.length) {
                            index += 1
                            val escaped = value[index]
                            when (escaped) {
                                quote -> out.append(escaped)
                                '"' -> out.append("\\\"")
                                else -> out.append('\\').append(escaped)
                            }
                        } else {
                            out.append('\\')
                        }
                    }
                    '"' -> out.append("\\\"")
                    quote -> {
                        out.append('"')
                        quote = null
                    }
                    else -> out.append(c)
                }
            }
            index += 1
        }
        return out.toString()
    }

    private fun quoteJson5Keys(value: String): String {
        val out = StringBuilder(value.length)
        var quote: Char? = null
        var index = 0
        var expectingKey = false
        while (index < value.length) {
            val c = value[index]
            if (quote != null) {
                out.append(c)
                if (c == '\\' && index + 1 < value.length) {
                    index += 1
                    out.append(value[index])
                } else if (c == quote) {
                    quote = null
                }
            } else {
                when {
                    c == '"' -> {
                        quote = c
                        out.append(c)
                    }
                    c == '{' || c == ',' -> {
                        expectingKey = true
                        out.append(c)
                    }
                    c == ':' -> {
                        expectingKey = false
                        out.append(c)
                    }
                    expectingKey && c.isWhitespace() -> out.append(c)
                    expectingKey && isJson5IdentifierStart(c) -> {
                        val start = index
                        index += 1
                        while (index < value.length && isJson5IdentifierPart(value[index])) index += 1
                        val key = value.substring(start, index)
                        var cursor = index
                        while (cursor < value.length && value[cursor].isWhitespace()) cursor += 1
                        if (value.getOrNull(cursor) == ':') {
                            out.append('"').append(key).append('"')
                        } else {
                            out.append(key)
                        }
                        index -= 1
                        expectingKey = false
                    }
                    else -> out.append(c)
                }
            }
            index += 1
        }
        return out.toString()
    }

    private fun removeTrailingCommas(value: String): String {
        val out = StringBuilder(value.length)
        var quote: Char? = null
        var index = 0
        while (index < value.length) {
            val c = value[index]
            if (quote != null) {
                out.append(c)
                if (c == '\\' && index + 1 < value.length) {
                    index += 1
                    out.append(value[index])
                } else if (c == quote) {
                    quote = null
                }
            } else if (c == '"') {
                quote = c
                out.append(c)
            } else if (c == ',') {
                var cursor = index + 1
                while (cursor < value.length && value[cursor].isWhitespace()) cursor += 1
                if (value.getOrNull(cursor) != '}' && value.getOrNull(cursor) != ']') out.append(c)
            } else {
                out.append(c)
            }
            index += 1
        }
        return out.toString()
    }

    private fun isJson5IdentifierStart(c: Char): Boolean {
        return c == '_' || c == '$' || c.isLetter()
    }

    private fun isJson5IdentifierPart(c: Char): Boolean {
        return isJson5IdentifierStart(c) || c.isDigit()
    }

}
