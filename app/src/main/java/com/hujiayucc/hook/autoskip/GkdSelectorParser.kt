package com.hujiayucc.hook.autoskip

internal class GkdSelectorParser(private val source: String) {
    fun parse(): GkdSelectorExpression {
        return parseSelectorExpression(source.trim())
    }

    private fun parseSelectorExpression(text: String): GkdSelectorExpression {
        val orParts = splitTopLevel(text, "||")
        if (orParts.size > 1) return GkdOrExpression(orParts.map { parseSelectorExpression(it) })
        val andParts = splitTopLevel(text, "&&")
        if (andParts.size > 1) return GkdAndExpression(andParts.map { parseSelectorExpression(it) })
        val trimmed = text.trim()
        if (trimmed.startsWith("!(") && trimmed.endsWith(")") && enclosesWhole(trimmed, 1)) {
            return GkdNotExpression(parseSelectorExpression(trimmed.substring(2, trimmed.length - 1)))
        }
        val unwrapped = if (trimmed.startsWith("(") && trimmed.endsWith(")") && enclosesWhole(trimmed, 0)) {
            trimmed.substring(1, trimmed.length - 1).trim()
        } else {
            trimmed
        }
        return parseSequence(unwrapped)
    }

    private fun parseSequence(text: String): GkdSelectorExpression {
        val tokens = splitSelectorTokens(text)
        val attributes = ArrayList<GkdAttributeSelector>()
        val relations = ArrayList<GkdRelationSelector>()
        var index = 0
        attributes.add(parseAttribute(tokens.getOrNull(index) ?: error("Missing selector")))
        index += 1
        while (index < tokens.size) {
            val token = tokens[index]
            val relation = parseRelation(token)
            if (relation == null) {
                relations.add(GkdRelationSelector(GkdRelationOperator.ANCESTOR, GkdRelationExpression.parse("n")))
                attributes.add(parseAttribute(token))
                index += 1
            } else {
                relations.add(relation)
                index += 1
                attributes.add(parseAttribute(tokens.getOrNull(index) ?: error("Missing selector after relation")))
                index += 1
            }
        }
        return GkdSequenceExpression(attributes, relations)
    }

    private fun parseAttribute(raw: String): GkdAttributeSelector {
        var text = raw.trim()
        val target = text.startsWith("@")
        if (target) text = text.drop(1)
        val firstBracket = text.indexOf('[').takeIf { it >= 0 } ?: text.length
        val className = text.substring(0, firstBracket).trim().ifBlank { null }
        val conditions = ArrayList<GkdBoolExpression>()
        var index = firstBracket
        while (index < text.length) {
            if (text[index] != '[') error("Invalid attribute selector")
            val end = findClosing(text, index, '[', ']')
            conditions.add(GkdBoolParser(text.substring(index + 1, end)).parse())
            index = end + 1
        }
        return GkdAttributeSelector(target, className, conditions)
    }

    private fun parseRelation(raw: String): GkdRelationSelector? {
        val text = raw.trim()
        val pairs = listOf(
            "<<" to GkdRelationOperator.DESCENDANT,
            "->" to GkdRelationOperator.PREVIOUS_CONTEXT,
            "+" to GkdRelationOperator.PREVIOUS_SIBLING,
            "-" to GkdRelationOperator.NEXT_SIBLING,
            ">" to GkdRelationOperator.ANCESTOR,
            "<" to GkdRelationOperator.CHILD
        )
        val pair = pairs.firstOrNull { text.startsWith(it.first) } ?: return null
        val exprText = text.removePrefix(pair.first)
        val expr = if (exprText.isBlank()) {
            GkdRelationExpression.defaultFor(pair.second, false)
        } else {
            GkdRelationExpression.parse(exprText)
        }
        return GkdRelationSelector(pair.second, expr)
    }

    private fun splitSelectorTokens(text: String): List<String> {
        val tokens = ArrayList<String>()
        var start = 0
        var quote: Char? = null
        var bracketDepth = 0
        var parenDepth = 0
        var index = 0
        while (index < text.length) {
            val c = text[index]
            if (quote != null) {
                if (c == '\\') index += 1 else if (c == quote) quote = null
            } else {
                when (c) {
                    '\'', '"', '`' -> quote = c
                    '[' -> bracketDepth += 1
                    ']' -> bracketDepth -= 1
                    '(' -> parenDepth += 1
                    ')' -> parenDepth -= 1
                    ' ', '\n', '\r', '\t' -> if (bracketDepth == 0 && parenDepth == 0) {
                        val token = text.substring(start, index).trim()
                        if (token.isNotEmpty()) tokens.add(token)
                        start = index + 1
                    }
                }
            }
            index += 1
        }
        val tail = text.substring(start).trim()
        if (tail.isNotEmpty()) tokens.add(tail)
        return tokens
    }

    private fun splitTopLevel(text: String, operator: String): List<String> {
        val parts = ArrayList<String>()
        var start = 0
        var quote: Char? = null
        var bracketDepth = 0
        var parenDepth = 0
        var index = 0
        while (index <= text.length - operator.length) {
            val c = text[index]
            if (quote != null) {
                if (c == '\\') index += 1 else if (c == quote) quote = null
            } else {
                when (c) {
                    '\'', '"', '`' -> quote = c
                    '[' -> bracketDepth += 1
                    ']' -> bracketDepth -= 1
                    '(' -> parenDepth += 1
                    ')' -> parenDepth -= 1
                }
                if (bracketDepth == 0 && parenDepth == 0 && text.startsWith(operator, index)) {
                    parts.add(text.substring(start, index).trim())
                    start = index + operator.length
                    index += operator.length - 1
                }
            }
            index += 1
        }
        if (parts.isEmpty()) return listOf(text)
        parts.add(text.substring(start).trim())
        return parts.filter { it.isNotEmpty() }
    }

    private fun enclosesWhole(text: String, openIndex: Int): Boolean {
        var quote: Char? = null
        var depth = 0
        for (index in openIndex until text.length) {
            val c = text[index]
            if (quote != null) {
                if (c == '\\') continue else if (c == quote) quote = null
            } else {
                when (c) {
                    '\'', '"', '`' -> quote = c
                    '(' -> depth += 1
                    ')' -> {
                        depth -= 1
                        if (depth == 0 && index != text.lastIndex) return false
                    }
                }
            }
        }
        return depth == 0
    }

    private fun findClosing(text: String, openIndex: Int, open: Char, close: Char): Int {
        var quote: Char? = null
        var depth = 0
        for (index in openIndex until text.length) {
            val c = text[index]
            if (quote != null) {
                if (c == '\\') continue else if (c == quote) quote = null
            } else {
                when (c) {
                    '\'', '"', '`' -> quote = c
                    open -> depth += 1
                    close -> {
                        depth -= 1
                        if (depth == 0) return index
                    }
                }
            }
        }
        error("Unclosed selector")
    }
}

private class GkdBoolParser(private val source: String) {
    private var index = 0

    fun parse(): GkdBoolExpression {
        val expression = parseOr()
        skipWhitespace()
        if (index != source.length) error("Unexpected token")
        return expression
    }

    private fun parseOr(): GkdBoolExpression {
        var left = parseAnd()
        while (match("||")) left = GkdLogicalBoolExpression("||", left, parseAnd())
        return left
    }

    private fun parseAnd(): GkdBoolExpression {
        var left = parseUnary()
        while (match("&&")) left = GkdLogicalBoolExpression("&&", left, parseUnary())
        return left
    }

    private fun parseUnary(): GkdBoolExpression {
        skipWhitespace()
        if (match("!")) {
            expect("(")
            val inner = parseOr()
            expect(")")
            return GkdNotBoolExpression(inner)
        }
        if (match("(")) {
            val inner = parseOr()
            expect(")")
            return inner
        }
        return parseComparison()
    }

    private fun parseComparison(): GkdBoolExpression {
        val left = parseValue()
        val operator = readOperator()
        val right = operator?.let { parseValue() }
        return GkdComparisonExpression(left, operator, right)
    }

    private fun parseValue(): GkdValueExpression {
        skipWhitespace()
        if (peek() == '(') {
            index += 1
            val inner = parseValue()
            expect(")")
            return inner
        }
        if (peek() == '\'' || peek() == '"' || peek() == '`') return GkdLiteralExpression(GkdValue.StringValue(readString()))
        val number = readNumber()
        if (number != null) return GkdLiteralExpression(GkdValue.IntValue(number))
        val identifier = readIdentifier()
        return when (identifier) {
            "null" -> GkdLiteralExpression(GkdValue.NullValue)
            "true" -> GkdLiteralExpression(GkdValue.BoolValue(true))
            "false" -> GkdLiteralExpression(GkdValue.BoolValue(false))
            else -> parseIdentifierTail(identifier)
        }
    }

    private fun parseIdentifierTail(identifier: String): GkdValueExpression {
        var expression: GkdValueExpression = if (match("(")) {
            GkdCallExpression(null, identifier, readArgumentsAfterOpenParen())
        } else {
            GkdIdentifierExpression(identifier)
        }
        while (match(".")) {
            val member = readIdentifier()
            expression = if (match("(")) {
                GkdCallExpression(expression, member, readArgumentsAfterOpenParen())
            } else {
                GkdMemberExpression(expression, member)
            }
        }
        return expression
    }

    private fun readArgumentsAfterOpenParen(): List<GkdValueExpression> {
        val args = ArrayList<GkdValueExpression>()
        skipWhitespace()
        if (match(")")) return args
        while (true) {
            args.add(parseValue())
            skipWhitespace()
            if (match(")")) return args
            expect(",")
        }
    }

    private fun readOperator(): String? {
        skipWhitespace()
        val operators = listOf("!~=", "!*=", "!^=", "!$=", "==", "!=", ">=", "<=", "^=", "*=", "$=", "~=", "=", ">", "<")
        val operator = operators.firstOrNull { source.startsWith(it, index) } ?: return null
        index += operator.length
        return operator
    }

    private fun readIdentifier(): String {
        skipWhitespace()
        val start = index
        if (index < source.length && (source[index] == '_' || source[index].isLetter())) {
            index += 1
            while (index < source.length && (source[index] == '_' || source[index].isLetterOrDigit())) index += 1
        }
        if (start == index) error("Expected identifier")
        return source.substring(start, index)
    }

    private fun readNumber(): Int? {
        skipWhitespace()
        val start = index
        if (index < source.length && source[index] == '-') index += 1
        while (index < source.length && source[index].isDigit()) index += 1
        if (start == index || (source[start] == '-' && start + 1 == index)) {
            index = start
            return null
        }
        return source.substring(start, index).toIntOrNull()
    }

    private fun readString(): String {
        val quote = source[index]
        index += 1
        val builder = StringBuilder()
        while (index < source.length) {
            val c = source[index]
            index += 1
            if (c == quote) return builder.toString()
            if (c == '\\' && index < source.length) {
                val escaped = source[index]
                index += 1
                builder.append(
                    when (escaped) {
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'b' -> '\b'
                        'x' -> readHexEscape(2)
                        'u' -> readHexEscape(4)
                        else -> escaped
                    }
                )
            } else {
                builder.append(c)
            }
        }
        error("Unclosed string")
    }

    private fun readHexEscape(length: Int): Char {
        if (index + length > source.length) return ' '
        val hex = source.substring(index, index + length)
        val value = hex.toIntOrNull(16) ?: return ' '
        index += length
        return value.toChar()
    }

    private fun match(token: String): Boolean {
        skipWhitespace()
        if (!source.startsWith(token, index)) return false
        index += token.length
        return true
    }

    private fun expect(token: String) {
        if (!match(token)) error("Expected $token")
    }

    private fun peek(): Char? {
        skipWhitespace()
        return source.getOrNull(index)
    }

    private fun skipWhitespace() {
        while (index < source.length && source[index].isWhitespace()) index += 1
    }
}
