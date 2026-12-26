package dev.aquino.officeviewer.xlsx

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class NumberFormatTest {
    private fun us(code: String, value: Double) = NumberFormat(code, Locale.US).format(value)

    @Test
    fun numbers() {
        assertEquals("1,234.50", us("#,##0.00", 1234.5))
        assertEquals("1.01", us("0.00", 1.005))
        assertEquals("007", us("000", 7.0))
        assertEquals("12.5%", us("0.0%", 0.125))
        assertEquals("1.23E+04", us("0.00E+00", 12345.0))
        assertEquals("5", us("#,##0,", 5000.0))
        assertEquals("-3.5", us("0.0", -3.5))
        assertEquals("0", us("0", -0.2))
    }

    @Test
    fun general() {
        assertEquals("0.3", us("General", 0.1 + 0.2))
        assertEquals("42", us("General", 42.0))
        assertEquals("-1.5", us("General", -1.5))
        assertEquals("1.23457E+15", us("General", 1234567890123456.0))
    }

    @Test
    fun sectionsAndCurrencies() {
        val accounting = "_(\"$\"* #,##0.00_);_(\"$\"* (#,##0.00);_(\"$\"* \"-\"??_);_(@_)"
        assertEquals(" $1,200.00 ", us(accounting, 1200.0))
        assertEquals(" $(1,200.00)", us(accounting, -1200.0))
        assertEquals("(5)", us("0;[Red](0)", -5.0))
        assertEquals("cero", us("0;-0;\"cero\"", 0.0))
        assertEquals("10.00 €", us("0.00 [$€-407]", 10.0))
        assertEquals("S/ 10.00", us("[\$S/ -280A]0.00", 10.0))
    }

    @Test
    fun datesAndTimes() {
        assertEquals("25/12/2026", us("dd/mm/yyyy", 46381.0))
        assertEquals("Dec 25, 26", us("mmm d, yy", 46381.0))
        assertEquals("2026-12-25 18:30", us("yyyy-mm-dd hh:mm", 46381.770833333336))
        assertEquals("6:30 PM", us("h:mm AM/PM", 0.7708333333333334))
        assertEquals("05:07", us("mm:ss", 307.0 / 86400))
        assertEquals("49:30:00", us("[h]:mm:ss", 2.0625))
        assertEquals("1/1/1900", us("d/m/yyyy", 1.0))
        assertEquals("2/1/1904", NumberFormat("d/m/yyyy", Locale.US, date1904 = true).format(1.0))
    }

    @Test
    fun usesTheLocale() {
        assertEquals("1.234,50", NumberFormat("#,##0.00", Locale.GERMANY).format(1234.5))
        assertEquals("diciembre", NumberFormat("mmmm", Locale.forLanguageTag("es-ES")).format(46381.0))
    }

    @Test
    fun unsupportedPatternsFallBackToThePlainNumber() {
        assertEquals("0.5", us("# ?/?", 0.5))
    }
}
