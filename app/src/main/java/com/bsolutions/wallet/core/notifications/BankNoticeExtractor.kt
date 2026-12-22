package com.bsolutions.wallet.core.notifications

import com.bsolutions.wallet.core.common.ExpenseCategorizer
import java.text.Normalizer
import java.util.Locale

data class ParsedBankNotice(
    val merchant: String?,
    val amountMinor: Long?,
    val currency: String?,
    val last4Digits: String?,
    val suggestedCategoryId: String?,
    val direction: String = "expense",
    val eventType: String = "CARD_PURCHASE_APPROVED"
)

object BankNoticeExtractor {

    // Regex para detectar patrones bancarios comunes (Popular, Banreservas, BHD, Scotiabank, Qik, PayPal, etc.)
    private val patternAmountCurrency = Regex("""(?i)(RD\$\s*|USD\$\s*|US\$\s*|EUR\$\s*|€\s*|\$\s*|DOP\s*|USD\s*|EUR\s*)([\d,]+\.\d{2})""")
    private val patternLast4 = Regex("""(?i)(tarjeta|cta|cuenta|card|\*{2,4}|terminada en)\s*(\d{4})""")
    private val patternMerchantIn = Regex("""(?i)(?:en el comercio|en el establecimiento|comercio|en)\s+([A-Z0-9\s\.\*\-\&\']+?)(?=\s+(?:con|por|se|terminada|cta|cuenta|card|tarjeta|\*{2,4}|el|la|fecha)|\.|$)""")

    private val invalidMerchantPrefixes = listOf(
        "este ", "esta ", "estos ", "estas ",
        "su ", "sus ", "tu ", "tus ",
        "la ", "el ", "los ", "las ",
        "un ", "una "
    )

    private val invalidMerchantExact = setOf(
        "este comprobante", "este comprobant", "este correo", "esta notificacion",
        "sus cuentas", "su cuenta", "tu cuenta", "la cuenta", "cuenta",
        "linea", "el dia", "la fecha", "fecha", "cajero", "efectivo",
        "comprobante", "aviso", "transaccion", "notificaciones", "notificacion",
        "banco", "tarjeta", "credito", "debito", "contactarnos", "contacto"
    )

    fun parse(title: String, body: String): ParsedBankNotice? {
        val text = "$title $body"
        val normalizedText = normalize(text)

        // Si contiene palabras clave negativas (ej. preaprobado, estado de cuenta), ignorar
        if (normalizedText.contains("preaprobado") || normalizedText.contains("solicitud") || normalizedText.contains("clave dinamica")) {
            return null
        }

        // 1. Extracción de Monto y Moneda
        val amountMatch = patternAmountCurrency.find(text)
        var amountMinor: Long? = null
        var currency: String? = null

        if (amountMatch != null) {
            val currGroup = amountMatch.groupValues[1].uppercase(Locale.ROOT)
            val valGroup = amountMatch.groupValues[2].replace(",", "")

            currency = when {
                currGroup.contains("US") || currGroup.contains("USD") -> "USD"
                currGroup.contains("EUR") || currGroup.contains("€") -> "EUR"
                else -> "DOP"
            }

            val doubleVal = valGroup.toDoubleOrNull()
            if (doubleVal != null) {
                amountMinor = Math.round(doubleVal * 100)
            }
        }

        // Si no hay monto detectado, no es una notificación válida
        if (amountMinor == null || amountMinor <= 0L) {
            return null
        }

        // 2. Extracción de Últimos 4 dígitos
        val last4Match = patternLast4.find(text)
        val last4Digits = last4Match?.groupValues?.get(2)

        // 3. Detección de Banco de origen en el texto
        val detectedBank = detectBankName(normalizedText)

        // 4. Determinación de Dirección y Tipo de Evento
        val isCardPurchase = Regex("""\b(?:usaste|consumo|compra|cargo|compras)\b""").containsMatchIn(normalizedText)
        val isPayroll = Regex("""\b(nomina|salario|sueldo|quincena|honorarios|pension|jubilacion)\b""").containsMatchIn(normalizedText)
        val isIncome = !isCardPurchase && (isPayroll || Regex("""\b(deposito|acreditacion|recibiste|te transfirieron)\b|(?<!tarjeta\sde\s|tarjeta\s)\bcredito\b|\b(?:transferencia|pago)\s+(?:recibid[ao]|entrad[ao]|entrante|a favor)\b""").containsMatchIn(normalizedText))
        val isCardPayment = Regex("""\b(?:pago|abono)\s+(?:de|a)\s+(?:tu|su|la)?\s*tarjeta|\bpago\s+tarjeta\b""").containsMatchIn(normalizedText)
        val isTransferOut = Regex("""\b(?:transferencia|traspaso)\s+(?:enviad[ao]|saliente|a terceros)\b""").containsMatchIn(normalizedText)
        val isCashWithdrawal = Regex("""\b(?:retiro|cajero|atm|cash withdrawal)\b""").containsMatchIn(normalizedText)

        val direction: String
        val eventType: String
        val suggestedCategory: String?

        when {
            isPayroll -> {
                direction = "income"
                eventType = "DEPOSIT"
                suggestedCategory = "cat_salario"
            }
            isIncome -> {
                direction = "income"
                eventType = "DEPOSIT"
                suggestedCategory = "cat_otros"
            }
            isCardPayment -> {
                direction = "transfer"
                eventType = "CARD_PAYMENT"
                suggestedCategory = "cat_transferencias"
            }
            isTransferOut -> {
                direction = "transfer"
                eventType = "TRANSFER_OUT"
                suggestedCategory = "cat_transferencias"
            }
            isCashWithdrawal -> {
                direction = "transfer"
                eventType = "CASH_WITHDRAWAL"
                suggestedCategory = "cat_transferencias"
            }
            else -> {
                direction = "expense"
                eventType = "CARD_PURCHASE_APPROVED"
                suggestedCategory = null
            }
        }

        // 5. Extracción de Comercio
        var merchant: String? = null
        val merchantMatch = patternMerchantIn.find(text)
        if (merchantMatch != null) {
            val candidate = merchantMatch.groupValues[1].trim()
            if (isValidMerchant(candidate)) {
                merchant = candidate
            }
        }

        // Si no se encontró comercio y es ingreso, asignamos nombre apropiado
        if (merchant == null) {
            if (isPayroll) {
                merchant = if (detectedBank != null) "Nómina $detectedBank" else "Nómina"
            } else if (isIncome) {
                merchant = detectedBank ?: "Depósito / Transferencia"
            } else if (isCardPayment) {
                merchant = detectedBank?.let { "Pago Tarjeta $it" } ?: "Pago de Tarjeta"
            }
        }

        val finalCategory = suggestedCategory ?: if (merchant != null) {
            ExpenseCategorizer.inferCategoryId(merchant)
        } else {
            ExpenseCategorizer.inferCategoryId(text)
        }

        return ParsedBankNotice(
            merchant = merchant,
            amountMinor = amountMinor,
            currency = currency ?: "DOP",
            last4Digits = last4Digits,
            suggestedCategoryId = finalCategory,
            direction = direction,
            eventType = eventType
        )
    }

    private fun isValidMerchant(candidate: String): Boolean {
        val clean = candidate.trim()
        if (clean.length !in 3..40) return false
        val normalized = normalize(clean)
        if (invalidMerchantExact.contains(normalized)) return false
        if (invalidMerchantPrefixes.any { normalized.startsWith(it) }) return false
        if (!normalized.any { it.isLetter() }) return false
        return true
    }

    private fun detectBankName(normalizedText: String): String? {
        return when {
            normalizedText.contains("banreservas") || normalizedText.contains("reservas") -> "Banreservas"
            normalizedText.contains("popular") -> "Banco Popular"
            normalizedText.contains("bhd") -> "Banco BHD"
            normalizedText.contains("qik") -> "Qik"
            normalizedText.contains("scotiabank") || normalizedText.contains("scotia") -> "Scotiabank"
            normalizedText.contains("santa cruz") -> "Banco Santa Cruz"
            normalizedText.contains("promerica") -> "Banco Promerica"
            normalizedText.contains("apap") -> "APAP"
            normalizedText.contains("paypal") -> "PayPal"
            else -> null
        }
    }

    private fun normalize(str: String): String {
        val normalized = Normalizer.normalize(str, Normalizer.Form.NFD)
        return normalized.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").lowercase(Locale.ROOT)
    }

    private val externalRefPatterns = listOf(
        Regex("""(?i)(?:id\.?\s*(?:de\s*)?transacci[oó]n|transaction\s*id)\s*[:#]?\s*([A-Z0-9]{10,24})\b"""),
        Regex("""(?i)\b(?:no\.?\s*)?(?:ref\.?|referencia|comprobante)\s*[:#]?\s*([A-Z0-9\-]{6,24})\b"""),
        Regex("""(?i)\b(?:autorizaci[oó]n|aprobaci[oó]n|aut\.?|approval(?:\s+code)?|auth(?:\s+code)?)\s*[:#]?\s*([A-Z0-9]{4,16})\b""")
    )

    /** Extrae la referencia real bancaria o PayPal para evitar duplicados o falsas fusiones. */
    fun extractExternalReference(text: String?): String? {
        if (text.isNullOrBlank()) return null
        for (pattern in externalRefPatterns) {
            val match = pattern.find(text) ?: continue
            val ref = match.groupValues[1].trim().uppercase(Locale.ROOT)
            if (ref.isNotEmpty() && ref.any { it.isDigit() }) {
                return ref.take(120)
            }
        }
        return null
    }
}
