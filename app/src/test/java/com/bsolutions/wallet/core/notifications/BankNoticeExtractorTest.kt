package com.bsolutions.wallet.core.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BankNoticeExtractorTest {

    @Test
    fun `parse Banreservas Dominican Republic purchase notice`() {
        val title = "Aviso de Consumo"
        val body = "Compra por RD$ 2,450.00 en SUPERMERCADO BRAVO con tu tarjeta **5678"

        val parsed = BankNoticeExtractor.parse(title, body)

        assertNotNull(parsed)
        assertEquals("SUPERMERCADO BRAVO", parsed?.merchant)
        assertEquals(245000L, parsed?.amountMinor)
        assertEquals("DOP", parsed?.currency)
        assertEquals("5678", parsed?.last4Digits)
        assertEquals("expense", parsed?.direction)
        assertEquals("CARD_PURCHASE_APPROVED", parsed?.eventType)
        // SUPERMERCADO BRAVO va a Supermercado desde que esa categoria existe aparte.
        assertEquals("cat_supermercado", parsed?.suggestedCategoryId)
    }

    @Test
    fun `parse Banco Popular USD purchase notice`() {
        val title = "Consumo con Tarjeta"
        val body = "Consumo por US$ 14.99 en NETFLIX terminada en 1234"

        val parsed = BankNoticeExtractor.parse(title, body)

        assertNotNull(parsed)
        assertEquals("NETFLIX", parsed?.merchant)
        assertEquals(1499L, parsed?.amountMinor)
        assertEquals("USD", parsed?.currency)
        assertEquals("1234", parsed?.last4Digits)
        assertEquals("cat_entretenimiento", parsed?.suggestedCategoryId)
    }

    @Test
    fun `parse Uber transport purchase notice`() {
        val title = "Notificación de Pago"
        val body = "Se ha realizado un pago por RD$ 350.00 en UBER TRIP con la tarjeta **9988"

        val parsed = BankNoticeExtractor.parse(title, body)

        assertNotNull(parsed)
        assertEquals(35000L, parsed?.amountMinor)
        assertEquals("DOP", parsed?.currency)
        assertEquals("cat_transporte", parsed?.suggestedCategoryId)
    }

    @Test
    fun `ignores non-financial marketing notifications`() {
        val title = "Prestamo Preaprobado"
        val body = "Tienes un prestamo preaprobado por RD$ 50,000.00 en Banco Popular"

        val parsed = BankNoticeExtractor.parse(title, body)

        assertNull(parsed)
    }

    @Test
    fun `parse Banreservas payroll deposit notice correctly as income`() {
        val title = "Notificaciones"
        val body = "Banreservas le notifica que se ha acreditado un pago de nomina por RD$ 22,173.10 en su cuenta **4321. Conserve este comprobante para sus registros."

        val parsed = BankNoticeExtractor.parse(title, body)

        assertNotNull(parsed)
        assertEquals(2217310L, parsed?.amountMinor)
        assertEquals("DOP", parsed?.currency)
        assertEquals("4321", parsed?.last4Digits)
        assertEquals("income", parsed?.direction)
        assertEquals("DEPOSIT", parsed?.eventType)
        assertEquals("cat_salario", parsed?.suggestedCategoryId)
        assertEquals("Nómina Banreservas", parsed?.merchant)
    }

    @Test
    fun `does not treat este comprobante as merchant`() {
        val title = "Aviso Banreservas"
        val body = "Crédito a cuenta por RD$ 15,000.00 en este comprobante favor revisar"

        val parsed = BankNoticeExtractor.parse(title, body)

        assertNotNull(parsed)
        assertEquals(1500000L, parsed?.amountMinor)
        assertEquals("income", parsed?.direction)
        // No debe ser "este comprobante"
        org.junit.Assert.assertNotEquals("este comprobante", parsed?.merchant)
        org.junit.Assert.assertNotEquals("este comprobant", parsed?.merchant)
    }

    @Test
    fun `parse PayPal EUR purchase notice`() {
        val title = "Su compra en CONTABO GmbH"
        val body = "Se completó su pago de €16.70. Toque para obtener más información."

        val parsed = BankNoticeExtractor.parse(title, body)

        assertNotNull(parsed)
        assertEquals("CONTABO GmbH", parsed?.merchant)
        assertEquals(1670L, parsed?.amountMinor)
        assertEquals("EUR", parsed?.currency)
        assertEquals("expense", parsed?.direction)
    }

    @Test
    fun `parse EUR prefix without symbol`() {
        val title = "Pago PayPal"
        val body = "Compra por EUR 25.50 en HETZNER ONLINE"

        val parsed = BankNoticeExtractor.parse(title, body)

        assertNotNull(parsed)
        assertEquals("HETZNER ONLINE", parsed?.merchant)
        assertEquals(2550L, parsed?.amountMinor)
        assertEquals("EUR", parsed?.currency)
    }
}
