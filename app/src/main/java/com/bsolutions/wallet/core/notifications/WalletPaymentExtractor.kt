package com.bsolutions.wallet.core.notifications

import com.bsolutions.wallet.core.common.ExpenseCategorizer
import java.text.Normalizer
import java.util.Locale

/**
 * Wallets del teléfono que cobran por NFC (acercar el celular al datáfono).
 *
 * Google Wallet publica el aviso del pago a veces desde su propia app y a veces desde
 * Servicios de Google Play, según la versión. Play Services notifica muchas otras cosas,
 * así que nunca se trata como fuente propia: hereda la autorización que el usuario dio a
 * Google Wallet y solo se acepta lo que el extractor reconoce como un pago.
 */
object NfcWalletApps {
    const val GOOGLE_WALLET = "com.google.android.apps.walletnfcrel"
    const val GOOGLE_PLAY_SERVICES = "com.google.android.gms"
    const val SAMSUNG_WALLET = "com.samsung.android.spay"
    const val SAMSUNG_WALLET_FRAMEWORK = "com.samsung.android.spayfw"

    private val walletPackages = setOf(
        GOOGLE_WALLET,
        GOOGLE_PLAY_SERVICES,
        SAMSUNG_WALLET,
        SAMSUNG_WALLET_FRAMEWORK
    )

    fun isWalletPackage(packageName: String): Boolean = packageName in walletPackages

    /** Paquete cuya autorización gobierna los avisos de [packageName]. */
    fun authorizingPackage(packageName: String): String = when (packageName) {
        GOOGLE_PLAY_SERVICES -> GOOGLE_WALLET
        SAMSUNG_WALLET_FRAMEWORK -> SAMSUNG_WALLET
        else -> packageName
    }

    /** Nombre visible del movimiento: deja claro que fue un pago con el celular. */
    fun displayLabel(packageName: String): String = when (authorizingPackage(packageName)) {
        GOOGLE_WALLET -> "Google Wallet · NFC"
        SAMSUNG_WALLET -> "Samsung Wallet · NFC"
        else -> "Wallet · NFC"
    }

    /** Play Services comparte paquete con muchas otras notificaciones: se le exige más. */
    fun requiresStrictMatch(packageName: String): Boolean = packageName == GOOGLE_PLAY_SERVICES
}

/**
 * Lee los avisos de pago con el celular (Google Wallet, Samsung Wallet).
 *
 * Formatos observados:
 * - Google Wallet: título = comercio, texto = "RD$1,234.56 con Visa •••• 1234".
 *   Si el datáfono no envía el monto, el texto queda en "Visa •••• 1234".
 * - Samsung Wallet: "Pagaste RD$500.00 en Farmacia Carol" / "Payment of $5.00 at Store".
 *
 * El evento se marca como compra aprobada con tarjeta para que el deduplicador lo
 * empareje con el aviso que el banco manda de la misma compra y no se cuente dos veces.
 */
object WalletPaymentExtractor {

    const val EVENT_TYPE = "CARD_PURCHASE_APPROVED"

    private const val AMOUNT_NUMBER = """\d{1,3}(?:[.,\u00A0 ]\d{3})+(?:[.,]\d{1,2})?|\d+(?:[.,]\d{1,2})?"""

    private val amountPrefixed = Regex(
        """(?i)(RD\s?\$|US\s?\$|USD\s?\$?|DOP\s?\$?|EUR|€|\$)\s?($AMOUNT_NUMBER)"""
    )
    private val amountSuffixed = Regex(
        """(?i)($AMOUNT_NUMBER)\s?(RD\$|DOP|USD|US\$|EUR|€)(?![a-z])"""
    )
    private val maskedCard = Regex("""(?:[•·∙●◦*xX]\s?){2,}\s?(\d{4})\b""")
    private val trailingLast4 = Regex("""(?i)(?:terminada en|ending in|termina en)\s*(\d{4})\b""")
    private val cardNetwork = Regex(
        """(?i)\b(visa|mastercard|master card|amex|american express|discover|maestro|d[eé]bito|cr[eé]dito|debit|credit)\b"""
    )
    private val merchantAfterPreposition = Regex(
        """(?i)(?:\ben\b|\bat\b|\bto\b|\ba\b)\s+([\p{L}\p{N}][\p{L}\p{N}\s.'&*\-#/]{1,58}?)(?=\s+(?:con|with|usando|using|el|on|por)\b|[.,;!\n]|$)"""
    )

    private val paymentKeywords = listOf(
        "pago", "pagaste", "pagado", "pagada", "compra", "cobro", "transaccion",
        "payment", "paid", "purchase", "transaction", "charged", "tap to pay"
    )

    /** Avisos de la wallet que no son un pago realizado y no deben crear movimientos. */
    private val nonPaymentKeywords = listOf(
        "rechazad", "declin", "denegad", "no se pudo", "no pudimos", "fallid", "fallo", "failed",
        "couldn't", "could not", "unsuccessful", "error",
        "agregada", "agregaste", "anadida", "anadiste", "added", "configur", "set up", "setup",
        "verifica", "verify", "activa tu", "activate", "pase de abordar", "boarding pass",
        "boleto", "entrada para", "oferta", "promo", "recompensa", "reward", "cashback disponible",
        "vence", "expira", "expire", "saldo bajo", "low balance", "actualiza", "update",
        "desbloquea", "unlock", "bloqueo de pantalla", "screen lock", "cerca de ti", "nearby",
        "codigo", "code", "otp", "contrasena", "password"
    )

    private val refundKeywords = listOf("reembolso", "devolucion", "refund", "reversado", "reverso")

    private val genericTitles = setOf(
        "google wallet", "google pay", "wallet", "samsung wallet", "samsung pay", "gpay",
        "servicios de google play", "google play services", "pago realizado", "pago completado",
        "pago exitoso", "pago aprobado", "compra realizada", "compra aprobada", "payment complete",
        "payment completed", "payment made", "payment successful", "payment approved",
        "pago", "payment", "compra", "purchase", "transaccion", "transaction", "nfc"
    )

    fun parse(packageName: String, title: String, text: String, bigText: String = ""): ParsedBankNotice? {
        val body = listOf(text, bigText).filter(String::isNotBlank).distinct().joinToString("\n")
        val full = listOf(title, body).filter(String::isNotBlank).joinToString("\n")
        if (full.isBlank()) return null
        val normalized = normalize(full)

        if (nonPaymentKeywords.any { normalized.contains(it) }) return null

        val amount = findAmount(full)
        val last4 = maskedCard.find(full)?.groupValues?.get(1)
            ?: trailingLast4.find(full)?.groupValues?.get(1)
        val hasCardMention = last4 != null || cardNetwork.containsMatchIn(full)
        val hasPaymentWord = paymentKeywords.any { normalized.contains(it) }

        val looksLikePayment = if (NfcWalletApps.requiresStrictMatch(packageName)) {
            hasCardMention && (amount != null || hasPaymentWord)
        } else {
            (amount != null && (hasCardMention || hasPaymentWord)) ||
                (last4 != null && amount == null)
        }
        if (!looksLikePayment) return null

        val isRefund = refundKeywords.any { normalized.contains(it) }
        val merchant = findMerchant(title, body)
        val category = merchant?.let(ExpenseCategorizer::inferCategoryId)

        return ParsedBankNotice(
            merchant = merchant,
            amountMinor = amount?.first,
            currency = amount?.second ?: "DOP",
            last4Digits = last4,
            suggestedCategoryId = if (isRefund) "cat_otros" else category,
            direction = if (isRefund) "income" else "expense",
            eventType = if (isRefund) "DEPOSIT" else EVENT_TYPE
        )
    }

    private fun findAmount(text: String): Pair<Long, String>? {
        amountPrefixed.find(text)?.let { match ->
            val minor = parseAmountMinor(match.groupValues[2]) ?: return@let
            if (minor > 0) return minor to currencyOf(match.groupValues[1])
        }
        amountSuffixed.find(text)?.let { match ->
            val minor = parseAmountMinor(match.groupValues[1]) ?: return@let
            if (minor > 0) return minor to currencyOf(match.groupValues[2])
        }
        return null
    }

    private fun currencyOf(symbol: String): String {
        val s = symbol.uppercase(Locale.ROOT).replace(" ", "")
        return when {
            s.startsWith("US") -> "USD"
            s == "EUR" || s == "€" -> "EUR"
            else -> "DOP"
        }
    }

    /**
     * Acepta "1,234.56", "1.234,56", "1 234,56", "500" y "12.5".
     * El último separador seguido de 1-2 dígitos es el decimal; el resto son miles.
     */
    internal fun parseAmountMinor(raw: String): Long? {
        val compact = raw.trim().replace(" ", "").replace("\u00A0", "")
        if (compact.isEmpty()) return null
        val lastSep = compact.indexOfLast { it == '.' || it == ',' }
        val (integerPart, decimalPart) = if (lastSep >= 0 && compact.length - lastSep - 1 in 1..2) {
            compact.substring(0, lastSep) to compact.substring(lastSep + 1)
        } else {
            compact to ""
        }
        val digits = integerPart.filter(Char::isDigit)
        if (digits.isEmpty()) return null
        val cents = decimalPart.padEnd(2, '0').take(2)
        return (digits + cents).toLongOrNull()
    }

    private fun findMerchant(title: String, body: String): String? {
        val cleanTitle = title.trim()
        if (cleanTitle.isNotEmpty() && !isGeneric(cleanTitle) && !containsAmountOrCard(cleanTitle)) {
            clean(cleanTitle)?.let { return it }
        }

        merchantAfterPreposition.find(body)?.groupValues?.get(1)?.let { candidate ->
            clean(candidate)?.takeUnless { isGeneric(it) || containsAmountOrCard(it) }?.let { return it }
        }

        return body.lines()
            .map(String::trim)
            .firstOrNull { line ->
                line.isNotEmpty() && !isGeneric(line) && !containsAmountOrCard(line) &&
                    paymentKeywords.none { normalize(line).contains(it) }
            }
            ?.let(::clean)
    }

    private fun containsAmountOrCard(value: String): Boolean =
        amountPrefixed.containsMatchIn(value) || amountSuffixed.containsMatchIn(value) ||
            maskedCard.containsMatchIn(value) || cardNetwork.containsMatchIn(value)

    private fun isGeneric(value: String): Boolean {
        val n = normalize(value).trim().trimEnd('.', '!', ':')
        return n in genericTitles || genericTitles.any { n == "$it ·" || n.startsWith("$it:") }
    }

    private fun clean(value: String): String? {
        val trimmed = value.trim().trim('.', ',', ';', ':', '-', '·').trim()
        if (trimmed.length !in 2..60) return null
        if (!trimmed.any(Char::isLetter)) return null
        return trimmed
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .lowercase(Locale.ROOT)
}
