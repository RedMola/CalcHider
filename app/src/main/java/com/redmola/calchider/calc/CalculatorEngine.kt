package com.redmola.calchider.calc

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs

/**
 * Pure calculator logic. No Android dependencies, so it can run in JVM unit tests.
 * Supported operators: + - × ÷, postfix %, unary minus, and scientific notation results.
 */
object CalculatorEngine {

    const val ERROR = "Error"
    private const val MAX_PLAIN_LENGTH = 16

    fun evaluate(expression: String): Double {
        val normalized = expression.replace('−', '-').replace('–', '-')
        val parser = Parser(normalized)
        val result = parser.parseExpression()
        parser.expectEnd()
        return result
    }

    fun format(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return ERROR
        if (value == 0.0) return "0"
        val magnitude = abs(value)
        if (magnitude >= 1e13 || magnitude < 1e-9) {
            val formatted = String.format(Locale.US, "%.6e", value)
            val parts = formatted.split("e")
            val mantissa = BigDecimal(parts[0]).stripTrailingZeros().toPlainString()
            val exponent = parts[1].toIntOrNull() ?: return ERROR
            return "${mantissa}e$exponent"
        }
        val rounded = BigDecimal(value).setScale(8, RoundingMode.HALF_UP)
        if (rounded.compareTo(BigDecimal.ZERO) == 0) return "0"
        val plain = rounded.stripTrailingZeros().toPlainString()
        return if (plain.length > MAX_PLAIN_LENGTH) ERROR else plain
    }

    private class Parser(private val text: String) {
        private var position = 0

        fun parseExpression(): Double {
            var value = parseTerm()
            while (true) {
                when (peek()) {
                    '+' -> {
                        position++
                        value += parseTerm()
                    }
                    '-' -> {
                        position++
                        value -= parseTerm()
                    }
                    else -> return value
                }
            }
        }

        private fun parseTerm(): Double {
            var value = parseFactor()
            while (true) {
                when (peek()) {
                    '×', '*' -> {
                        position++
                        value *= parseFactor()
                    }
                    '÷', '/' -> {
                        position++
                        value /= parseFactor()
                    }
                    else -> return value
                }
            }
        }

        private fun parseFactor(): Double {
            var sign = 1.0
            while (true) {
                when (peek()) {
                    '-' -> {
                        position++
                        sign = -sign
                    }
                    '+' -> position++
                    else -> break
                }
            }
            var value = parseNumber()
            if (peek() == '%') {
                position++
                value /= 100.0
            }
            return sign * value
        }

        private fun parseNumber(): Double {
            val start = position
            var sawDigit = false
            while (peek()?.isDigit() == true) {
                position++
                sawDigit = true
            }
            if (peek() == '.') {
                position++
                while (peek()?.isDigit() == true) {
                    position++
                    sawDigit = true
                }
            }
            if (!sawDigit) throw IllegalArgumentException("Number expected at $start")
            if (peek() == 'e' || peek() == 'E') {
                val exponentStart = position
                position++
                if (peek() == '+' || peek() == '-') position++
                var exponentDigits = false
                while (peek()?.isDigit() == true) {
                    position++
                    exponentDigits = true
                }
                if (!exponentDigits) position = exponentStart
            }
            val numberText = text.substring(start, position)
            return numberText.toDoubleOrNull() ?: throw IllegalArgumentException("Bad number: $numberText")
        }

        fun expectEnd() {
            if (position != text.length) throw IllegalArgumentException("Unexpected input at $position")
        }

        private fun peek(): Char? = if (position < text.length) text[position] else null
    }
}
