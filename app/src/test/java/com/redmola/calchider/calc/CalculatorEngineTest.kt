package com.redmola.calchider.calc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CalculatorEngineTest {

    private fun eval(expression: String): String = CalculatorEngine.format(CalculatorEngine.evaluate(expression))

    @Test
    fun basicOperators() {
        assertEquals("5", eval("2+3"))
        assertEquals("1", eval("4-3"))
        assertEquals("12", eval("3×4"))
        assertEquals("3", eval("9÷3"))
        assertEquals("8", eval("2+3×2"))
        assertEquals("10", eval("2×3+4"))
        assertEquals("2.5", eval("5÷2"))
    }

    @Test
    fun decimalsAndPercent() {
        assertEquals("0.3", eval("0.1+0.2"))
        assertEquals("7", eval("1.5+5.5"))
        assertEquals("0.5", eval("50%"))
        assertEquals("25", eval("100×25%"))
    }

    @Test
    fun unaryMinus() {
        assertEquals("-5", eval("-5"))
        assertEquals("5", eval("5×-1+10"))
        assertEquals("15", eval("12--3"))
        assertEquals("5", eval("--5"))
    }

    @Test
    fun divisionByZeroShowsError() {
        assertEquals("Error", eval("1÷0"))
        assertEquals("Error", CalculatorEngine.format(Double.NaN))
    }

    @Test
    fun formatRoundingAndLimits() {
        assertEquals("3.33333333", eval("10÷3"))
        assertEquals("0", CalculatorEngine.format(-0.0))
        assertEquals("1234567890123", eval("1234567890123"))
    }

    @Test
    fun scientificNotation() {
        assertEquals("1e-10", CalculatorEngine.format(1e-10))
        assertEquals("1e15", CalculatorEngine.format(1e15))
        assertEquals("1e-10", eval("1e-10"))
        assertEquals("2e-10", eval("1e-10+1e-10"))
    }

    @Test
    fun malformedExpressionsThrow() {
        assertThrows(IllegalArgumentException::class.java) { CalculatorEngine.evaluate("") }
        assertThrows(IllegalArgumentException::class.java) { CalculatorEngine.evaluate("5+") }
        assertThrows(IllegalArgumentException::class.java) { CalculatorEngine.evaluate("5×÷2") }
        assertThrows(IllegalArgumentException::class.java) { CalculatorEngine.evaluate("abc") }
    }

    @Test
    fun largePlainResult() {
        assertEquals("1000000", eval("1000×1000"))
        assertEquals("998999999001", eval("999999999×999"))
    }
}
