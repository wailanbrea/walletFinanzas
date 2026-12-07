package com.bsolutions.wallet.core.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletPaymentExtractorTest {

    private val google = NfcWalletApps.GOOGLE_WALLET
    private val samsung = NfcWalletApps.SAMSUNG_WALLET
    private val gms = NfcWalletApps.GOOGLE_PLAY_SERVICES

    @Test
    fun `google wallet - comercio en titulo y monto en pesos con tarjeta enmascarada`() {
        val parsed = WalletPaymentExtractor.parse(google, "Supermercados Nacional", "RD$1,234.56 con Visa •••• 4821")

        assertNotNull(parsed)
        parsed!!
        assertEquals("Supermercados Nacional", parsed.merchant)
        assertEquals(123_456L, parsed.amountMinor)
        assertEquals("DOP", parsed.currency)
        assertEquals("4821", parsed.last4Digits)
        assertEquals("expense", parsed.direction)
        assertEquals("CARD_PURCHASE_APPROVED", parsed.eventType)
    }

    @Test
    fun `google wallet - dolares en ingles`() {
        val parsed = WalletPaymentExtractor.parse(google, "Starbucks", "US$5.25 with Mastercard •••• 1029")!!

        assertEquals("Starbucks", parsed.merchant)
        assertEquals(525L, parsed.amountMinor)
        assertEquals("USD", parsed.currency)
        assertEquals("1029", parsed.last4Digits)
    }

    @Test
    fun `google wallet - sin monto informado igual se detecta para completar a mano`() {
        val parsed = WalletPaymentExtractor.parse(google, "Farmacia Carol", "Visa •••• 4821")!!

        assertEquals("Farmacia Carol", parsed.merchant)
        assertNull(parsed.amountMinor)
        assertEquals("DOP", parsed.currency)
        assertEquals("4821", parsed.last4Digits)
    }

    @Test
    fun `google wallet - titulo generico toma el comercio del cuerpo`() {
        val parsed = WalletPaymentExtractor.parse(
            google,
            "Google Wallet",
            "Jumbo Luperón\nRD$850.00\nMastercard ••4410"
        )!!

        assertEquals("Jumbo Luperón", parsed.merchant)
        assertEquals(85_000L, parsed.amountMinor)
        assertEquals("4410", parsed.last4Digits)
    }

    @Test
    fun `samsung wallet - pagaste monto en comercio`() {
        val parsed = WalletPaymentExtractor.parse(samsung, "Samsung Wallet", "Pagaste RD$500.00 en Farmacia Carol con tu tarjeta ****7788")!!

        assertEquals("Farmacia Carol", parsed.merchant)
        assertEquals(50_000L, parsed.amountMinor)
        assertEquals("7788", parsed.last4Digits)
    }

    @Test
    fun `samsung wallet - formato europeo de decimales`() {
        val parsed = WalletPaymentExtractor.parse(samsung, "Pago completado", "Pago de 1.250,75 DOP en Bravo")!!

        assertEquals(125_075L, parsed.amountMinor)
        assertEquals("DOP", parsed.currency)
        assertEquals("Bravo", parsed.merchant)
    }

    @Test
    fun `reembolso se registra como ingreso`() {
        val parsed = WalletPaymentExtractor.parse(google, "Amazon", "Reembolso de US$12.00 a Visa •••• 4821")!!

        assertEquals("income", parsed.direction)
        assertEquals(1_200L, parsed.amountMinor)
    }

    @Test
    fun `pago rechazado no se registra`() {
        assertNull(WalletPaymentExtractor.parse(google, "Pago rechazado", "RD$300.00 con Visa •••• 4821 no se pudo completar"))
        assertNull(WalletPaymentExtractor.parse(samsung, "Samsung Wallet", "Payment declined: $20.00"))
    }

    @Test
    fun `avisos de la wallet que no son pagos se ignoran`() {
        assertNull(WalletPaymentExtractor.parse(google, "Tarjeta agregada", "Visa •••• 4821 está lista para pagar"))
        assertNull(WalletPaymentExtractor.parse(google, "Tu pase de abordar", "Vuelo B6 510 a las 8:00"))
        assertNull(WalletPaymentExtractor.parse(samsung, "Samsung Wallet", "Gana 5% de recompensa en tu próxima compra"))
        assertNull(WalletPaymentExtractor.parse(google, "Google Wallet", "Configura el bloqueo de pantalla para pagar"))
    }

    @Test
    fun `play services exige mencion de tarjeta`() {
        // Play Services notifica de todo: sin tarjeta no se acepta aunque haya monto.
        assertNull(WalletPaymentExtractor.parse(gms, "Google Play", "Compra de RD$99.00 en Play Store"))

        val parsed = WalletPaymentExtractor.parse(gms, "La Sirena", "RD$2,100.00 con Visa •••• 4821")
        assertNotNull(parsed)
        assertEquals(210_000L, parsed!!.amountMinor)
    }

    @Test
    fun `play services hereda la autorizacion de google wallet`() {
        assertEquals(google, NfcWalletApps.authorizingPackage(gms))
        assertEquals(samsung, NfcWalletApps.authorizingPackage(NfcWalletApps.SAMSUNG_WALLET_FRAMEWORK))
        assertTrue(NfcWalletApps.displayLabel(gms).contains("NFC"))
    }

    @Test
    fun `parseo de montos con distintos separadores`() {
        assertEquals(123_456L, WalletPaymentExtractor.parseAmountMinor("1,234.56"))
        assertEquals(123_456L, WalletPaymentExtractor.parseAmountMinor("1.234,56"))
        assertEquals(50_000L, WalletPaymentExtractor.parseAmountMinor("500"))
        assertEquals(1_250L, WalletPaymentExtractor.parseAmountMinor("12.5"))
        assertEquals(1_000_000L, WalletPaymentExtractor.parseAmountMinor("10,000"))
    }
}
