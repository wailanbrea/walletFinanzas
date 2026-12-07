package com.bsolutions.wallet.core.network

import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UsdDopRateServiceTest {
    @Test
    fun `converts USD minor units to DOP minor units without floating point`() {
        assertEquals(25_000L, UsdDopRateService.convertUsdMinorToDop(400L, 62_500_000L))
        assertEquals(-25_000L, UsdDopRateService.convertUsdMinorToDop(-400L, 62_500_000L))
    }

    @Test
    fun `rejects zero and invalid rates`() {
        assertNull(UsdDopRateService.convertUsdMinorToDop(0L, 62_500_000L))
        assertNull(UsdDopRateService.convertUsdMinorToDop(400L, 0L))
    }

    @Test
    fun `derives USD and EUR rates from single USD response map`() {
        val rates = UsdDopRateService.fromUsdMap(
            mapOf(
                "dop" to BigDecimal("61.35"),
                "eur" to BigDecimal("0.9242")
            ),
            date = "2026-12-07"
        )

        assertNotNull(rates)
        assertEquals(61_350_000L, rates!!.usdToDopMicros)
        // 1 / 0.9242 = 1.082017 USD per EUR
        assertEquals(1_082_017L, rates.eurToUsdMicros)
        // 61.35 / 0.9242 = 66.381736 DOP per EUR
        assertEquals(66_381_736L, rates.eurToDopMicros)

        // 16.70 EUR -> USD (18.07) and DOP (1108.57)
        assertEquals(1807L, rates.convertMinor(1670L, "EUR", "USD"))
        assertEquals(110857L, rates.convertMinor(1670L, "EUR", "DOP"))
        assertEquals(6135L, rates.convertMinor(100L, "USD", "DOP"))
    }
}