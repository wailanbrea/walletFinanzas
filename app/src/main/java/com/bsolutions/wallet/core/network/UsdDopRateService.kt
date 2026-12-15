package com.bsolutions.wallet.core.network

import com.google.gson.annotations.SerializedName
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Tasas de cambio del día en micro-unidades (escala 10^6) derivadas de la misma consulta USD.
 * Soporta conversiones sin punto flotante entre USD, EUR y DOP.
 */
data class ExchangeRates(
    val usdToDopMicros: Long,
    val eurToUsdMicros: Long? = null,
    val eurToDopMicros: Long? = null,
    val date: String? = null,
    val source: String? = null,
    val attributionUrl: String? = null
) {
    fun rateMicros(fromCurrency: String?, toCurrency: String?): Long? {
        val from = fromCurrency?.trim()?.uppercase(Locale.ROOT) ?: return null
        val to = toCurrency?.trim()?.uppercase(Locale.ROOT) ?: return null
        if (from == to) return ONE_UNIT_MICROS
        return when ("$from->$to") {
            "USD->DOP" -> usdToDopMicros.takeIf { it > 0L }
            "DOP->USD" -> invertMicros(usdToDopMicros)
            "EUR->USD" -> eurToUsdMicros?.takeIf { it > 0L }
            "USD->EUR" -> eurToUsdMicros?.let(::invertMicros)
            "EUR->DOP" -> eurToDopMicros?.takeIf { it > 0L }
            "DOP->EUR" -> eurToDopMicros?.let(::invertMicros)
            else -> null
        }
    }

    fun convertMinor(amountMinor: Long, fromCurrency: String?, toCurrency: String?): Long? {
        val from = fromCurrency?.trim()?.uppercase(Locale.ROOT) ?: return null
        val to = toCurrency?.trim()?.uppercase(Locale.ROOT) ?: return null
        if (from == to) return amountMinor
        val rate = rateMicros(from, to) ?: return null
        return UsdDopRateService.convertMinorByRate(amountMinor, rate)
    }

    companion object {
        private const val RATE_SCALE = 6
        private const val ONE_UNIT_MICROS = 1_000_000L

        internal fun invertMicros(rateMicros: Long): Long? {
            if (rateMicros <= 0L) return null
            return BigDecimal.ONE
                .divide(BigDecimal.valueOf(rateMicros, RATE_SCALE), RATE_SCALE, RoundingMode.HALF_UP)
                .movePointRight(RATE_SCALE)
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
                .takeIf { it > 0L }
        }
    }
}

/** Obtiene las tasas del día (USD y EUR frente a DOP/USD) en una sola llamada con caché en memoria. */
@Singleton
class UsdDopRateService @Inject constructor(
    private val api: WalletApi?
) {
    @Volatile
    private var cachedRates: ExchangeRates? = null

    @Volatile
    private var cachedAtMillis: Long = 0L

    suspend fun currentRates(forceRefresh: Boolean = false): ExchangeRates? {
        val now = System.currentTimeMillis()
        val cached = cachedRates
        if (!forceRefresh && cached != null && (now - cachedAtMillis) < CACHE_TTL_MILLIS) {
            return cached
        }
        val fetched = runCatching {
            val dto = api?.currentUsdDopRate(BACKEND_RATES_URL) ?: return@runCatching null
            fromUsdMap(dto.usd, dto.date, dto.source ?: "Divisa.do", dto.attributionUrl ?: "https://divisa.do")
        }.getOrNull() ?: runCatching {
            val dto = api?.currentUsdDopRate(LATEST_URL) ?: return@runCatching null
            fromUsdMap(dto.usd, dto.date, dto.source, dto.attributionUrl)
        }.getOrNull()

        if (fetched != null) {
            cachedRates = fetched
            cachedAtMillis = now
            return fetched
        }
        return cached
    }

    suspend fun currentRateMicros(): Long? = currentRates()?.usdToDopMicros

    companion object {
        /** Endpoint principal del backend WalletFinanzas (respaldado por Divisa.do con caché). */
        const val BACKEND_RATES_URL = "exchange-rates"
        const val LATEST_URL =
            "https://cdn.jsdelivr.net/npm/@fawazahmed0/currency-api@latest/v1/currencies/usd.json"
        private const val RATE_SCALE = 6
        private const val CACHE_TTL_MILLIS = 30L * 60L * 1000L

        internal fun fromUsdMap(
            usd: Map<String, BigDecimal>?,
            date: String? = null,
            source: String? = null,
            attributionUrl: String? = null
        ): ExchangeRates? {
            val dopPerUsd = usd?.get("dop")?.takeIf { it > BigDecimal.ZERO } ?: return null
            val usdToDopMicros = dopPerUsd
                .movePointRight(RATE_SCALE)
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
                .takeIf { it > 0L } ?: return null

            val eurPerUsd = usd["eur"]?.takeIf { it > BigDecimal.ZERO }
            val eurToUsdMicros = eurPerUsd?.let {
                BigDecimal.ONE
                    .divide(it, RATE_SCALE, RoundingMode.HALF_UP)
                    .movePointRight(RATE_SCALE)
                    .setScale(0, RoundingMode.HALF_UP)
                    .longValueExact()
                    .takeIf { v -> v > 0L }
            }
            val eurToDopMicros = eurPerUsd?.let {
                dopPerUsd
                    .divide(it, RATE_SCALE, RoundingMode.HALF_UP)
                    .movePointRight(RATE_SCALE)
                    .setScale(0, RoundingMode.HALF_UP)
                    .longValueExact()
                    .takeIf { v -> v > 0L }
            }

            return ExchangeRates(
                usdToDopMicros = usdToDopMicros,
                eurToUsdMicros = eurToUsdMicros,
                eurToDopMicros = eurToDopMicros,
                date = date,
                source = source,
                attributionUrl = attributionUrl
            )
        }

        /** Convierte minor units aplicando una tasa en micro-unidades sin usar Double/Float. */
        fun convertMinorByRate(amountMinor: Long, rateMicros: Long): Long? {
            if (amountMinor == 0L || rateMicros <= 0L) return null
            val absolute = if (amountMinor == Long.MIN_VALUE) return null else abs(amountMinor)
            val converted = BigDecimal.valueOf(absolute, 2)
                .multiply(BigDecimal.valueOf(rateMicros, RATE_SCALE))
                .setScale(2, RoundingMode.HALF_UP)
                .movePointRight(2)
                .longValueExact()
            return if (amountMinor < 0L) -converted else converted
        }

        /** Convierte minor units USD a DOP sin usar Double/Float. */
        fun convertUsdMinorToDop(amountMinor: Long, rateMicros: Long): Long? =
            convertMinorByRate(amountMinor, rateMicros)
    }
}

data class CurrentUsdDopRateDto(
    val date: String? = null,
    val source: String? = null,
    @SerializedName("attribution_url") val attributionUrl: String? = null,
    @SerializedName("usd") val usd: Map<String, BigDecimal>? = null
)