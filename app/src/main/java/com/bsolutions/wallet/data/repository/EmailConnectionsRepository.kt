package com.bsolutions.wallet.data.repository

import com.bsolutions.wallet.core.network.EmailCandidateDto
import com.bsolutions.wallet.core.network.EmailConnectionDto
import com.bsolutions.wallet.core.network.EmailCandidateReviewRequest
import com.bsolutions.wallet.core.network.EmailSyncRequest
import com.bsolutions.wallet.core.network.EmailSyncDto
import com.bsolutions.wallet.core.network.WalletApi
import com.bsolutions.wallet.core.database.WalletOwnerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException

enum class EmailProvider(val apiValue: String) {
    GMAIL("gmail"),
    MICROSOFT("microsoft");

    companion object {
        fun fromApi(value: String): EmailProvider =
            entries.firstOrNull { it.apiValue == value.lowercase() }
                ?: throw IllegalArgumentException("Proveedor de correo no soportado: $value")
    }
}

enum class EmailConnectionStatus { CONNECTED, ERROR, DISCONNECTED }

data class EmailConnection(
    val provider: EmailProvider,
    val displayName: String,
    val status: EmailConnectionStatus,
    val email: String?,
    val configurationReady: Boolean,
    val connectedAt: String?,
    val expiresAt: String?,
    val syncFromAt: String? = null,
    val syncFromDate: String? = null
)

data class EmailSyncResult(
    val messagesDiscovered: Int,
    val messagesCreated: Int,
    val candidatesCreated: Int,
    val conversionsBackfilled: Int = 0
)

data class EmailCandidate(
    val id: String,
    val provider: EmailProvider,
    val merchant: String?,
    /** Ultimos cuatro digitos de la tarjeta que origino el movimiento, si el correo los trae. */
    val cardLastFour: String? = null,
    val amount: Long,
    val currency: String,
    val direction: String,
    val eventType: String? = null,
    val senderName: String? = null,
    val senderAddress: String? = null,
    val senderDomain: String? = null,
    val categorySuggestion: String?,
    val occurredAt: String,
    val confidence: Int,
    val status: String,
    val subject: String?,
    /** Id del candidato que se conserva cuando este quedo marcado como duplicado. */
    val duplicateOfId: String? = null,
    val convertedAmount: Long? = null,
    val convertedCurrency: String? = null,
    val exchangeRateMicros: Long? = null,
    val exchangeRateAt: String? = null,
    val exchangeRateSource: String? = null,
    val conversionKind: String? = null,
    val conversionStatus: String? = null
)

interface EmailConnectionsRepository {
    suspend fun getConnections(): List<EmailConnection>
    suspend fun getCandidates(): List<EmailCandidate>
    suspend fun getAuthorizationUrl(provider: EmailProvider): String
    suspend fun sync(provider: EmailProvider, syncFromAt: String? = null, syncFromDate: String? = null): EmailSyncResult
    suspend fun reviewCandidate(
        id: String,
        action: String,
        category: String?,
        duplicateOfId: String? = null
    ): EmailCandidate
    /**
     * Confirma el candidato en el servidor sin cerrar por su cuenta el grupo local.
     * La bandeja unificada confirma varias evidencias y debe decidir el estado del
     * grupo solo después de conocer cuáles llamadas fallaron.
     */
    suspend fun reviewCandidateRemotely(
        id: String,
        action: String,
        category: String?,
        duplicateOfId: String? = null
    ): EmailCandidate = reviewCandidate(id, action, category, duplicateOfId)
    suspend fun disconnect(provider: EmailProvider)
}

class EmailSessionExpiredException : Exception("La sesión venció.")

/**
 * El sync sigue en la cola del servidor y se agotó la espera. Se distingue del fallo
 * porque no hay nada roto: falta que un worker procese el trabajo. Antes se devolvía
 * el run con sus contadores en cero y la pantalla lo mostraba como un éxito sin
 * correos, que es justo lo contrario de lo que pasaba.
 */
class EmailSyncStillQueuedException : Exception("La sincronización sigue en cola en el servidor.")

/** El sync de correos encolado terminó en estado 'failed'. */
class EmailSyncFailedException(val errorCode: String?) :
    Exception("La sincronización falló${errorCode?.let { " ($it)" } ?: ""}.")

// Sondeo con backoff exponencial y presupuesto temporal total. El comportamiento
// anterior (400 intentos × 1.5 s, sin backoff) significaba ~10 min de sondeo por
// sync y, cuando el run del servidor estaba atorado (worker caído), se apilaba
// encima de los reintentos del worker periódico y de los disparadores en primer
// plano: miles de requests por hora contra la propia API.
private const val SYNC_POLL_INITIAL_DELAY_MS = 1_500L
private const val SYNC_POLL_MAX_DELAY_MS = 15_000L
private const val SYNC_POLL_BUDGET_MS = 180_000L

// Red de seguridad absoluta; el presupuesto temporal corta el sondeo antes.
private const val MAX_SYNC_POLLS = 200

// Si otro sweep sincronizó el mismo proveedor hace segundos, se reutiliza ese
// resultado en vez de apilar un sondeo nuevo (disparador en primer plano + worker).
private const val SYNC_REUSE_WINDOW_MS = 60_000L

class DefaultEmailConnectionsRepository(
    private val api: WalletApi,
    private val session: WalletSessionStore,
    private val detectedMovementRepository: DetectedMovementRepository? = null,
    private val ownerScope: WalletOwnerScope? = null
) : EmailConnectionsRepository {
    private val syncLock = Mutex()
    private val syncCache = mutableMapOf<SyncCacheKey, SyncCacheEntry>()

    override suspend fun getConnections(): List<EmailConnection> =
        authenticatedCall { api.emailConnections().data.map(EmailConnectionDto::toDomain) }

    override suspend fun getCandidates(): List<EmailCandidate> = authenticatedCall {
        val candidates = api.emailCandidates().data.map(EmailCandidateDto::toDomain)
        if (detectedMovementRepository != null && ownerScope != null) {
            detectedMovementRepository.ingestEmailCandidates(candidates, ownerScope.currentOwnerId())
        }
        candidates
    }

    override suspend fun getAuthorizationUrl(provider: EmailProvider): String =
        authenticatedCall { api.emailAuthorizationUrl(provider.apiValue).data.authorizationUrl }

    /**
     * Single-flight: sincronizaciones concurrentes del mismo proveedor (y mismo
     * rango de fechas) dentro de una ventana corta reutilizan el resultado
     * anterior en vez de apilar sondeos. El mutex serializa a los llamantes;
     * la caché atiende de inmediato al que llega después.
     */
    override suspend fun sync(provider: EmailProvider, syncFromAt: String?, syncFromDate: String?): EmailSyncResult =
        syncLock.withLock {
            val key = SyncCacheKey(provider, syncFromAt, syncFromDate)
            val cached = syncCache[key]
            if (cached != null && System.currentTimeMillis() - cached.atMs < SYNC_REUSE_WINDOW_MS) {
                return@withLock cached.outcome.getOrThrow()
            }
            val outcome = runCatching { performSync(provider, syncFromAt, syncFromDate) }
            syncCache[key] = SyncCacheEntry(System.currentTimeMillis(), outcome)
            outcome.getOrThrow()
        }

    private suspend fun performSync(provider: EmailProvider, syncFromAt: String?, syncFromDate: String?): EmailSyncResult =
        authenticatedCall {
            // El backend encola el sync (202) y devuelve un run; sondeamos su estado hasta
            // que termine. Con QUEUE_CONNECTION=sync el run ya llega 'completed' sin sondeo.
            // El sondeo tiene backoff exponencial (1.5 s → 15 s) y un presupuesto total de
            // 3 minutos: un run atorado se abandona rápido en vez de girar 10 minutos.
            var run = api.syncEmailConnection(provider.apiValue, EmailSyncRequest(syncFromAt, syncFromDate)).data
            var delayMs = SYNC_POLL_INITIAL_DELAY_MS
            var waitedMs = 0L
            var attempts = 0
            while (run.status != "completed" && run.status != "failed" &&
                waitedMs < SYNC_POLL_BUDGET_MS && attempts < MAX_SYNC_POLLS
            ) {
                delay(delayMs)
                waitedMs += delayMs
                delayMs = (delayMs * 2).coerceAtMost(SYNC_POLL_MAX_DELAY_MS)
                run = api.emailSyncRun(provider.apiValue, run.syncRunId).data
                attempts++
            }
            if (run.status == "failed") {
                throw EmailSyncFailedException(run.errorCode)
            }
            if (run.status != "completed") {
                throw EmailSyncStillQueuedException()
            }
            run.toDomain()
        }

    override suspend fun reviewCandidate(
        id: String,
        action: String,
        category: String?,
        duplicateOfId: String?
    ): EmailCandidate = authenticatedCall {
        val reviewed = api.reviewEmailCandidate(
            id,
            EmailCandidateReviewRequest(action, category, duplicateOfId = duplicateOfId)
        ).data.toDomain()
        if (action == "categorize" && detectedMovementRepository != null && ownerScope != null) {
            detectedMovementRepository.markEmailCandidateApproved(reviewed, ownerScope.currentOwnerId())
        }
        reviewed
    }

    override suspend fun reviewCandidateRemotely(
        id: String,
        action: String,
        category: String?,
        duplicateOfId: String?
    ): EmailCandidate = authenticatedCall {
        api.reviewEmailCandidate(
            id,
            EmailCandidateReviewRequest(action, category, duplicateOfId = duplicateOfId)
        ).data.toDomain()
    }

    override suspend fun disconnect(provider: EmailProvider) {
        authenticatedCall { api.deleteEmailConnection(provider.apiValue) }
    }

    private suspend fun <T> authenticatedCall(request: suspend () -> T): T = try {
        request()
    } catch (exception: HttpException) {
        if (exception.code() == 401) {
            throw EmailSessionExpiredException()
        }
        throw exception
    }
}

private data class SyncCacheKey(val provider: EmailProvider, val syncFromAt: String?, val syncFromDate: String?)

private data class SyncCacheEntry(val atMs: Long, val outcome: Result<EmailSyncResult>)

private fun EmailConnectionDto.toDomain() = EmailConnection(
    provider = EmailProvider.fromApi(provider),
    displayName = displayName,
    status = when (status.lowercase()) {
        "connected" -> EmailConnectionStatus.CONNECTED
        "disconnected", "not_connected", "pending" -> EmailConnectionStatus.DISCONNECTED
        else -> EmailConnectionStatus.ERROR
    },
    email = email,
    configurationReady = configurationReady,
    connectedAt = connectedAt,
    expiresAt = expiresAt,
    syncFromAt = syncFromAt,
    syncFromDate = syncFromDate
)

private fun EmailSyncDto.toDomain() = EmailSyncResult(
    messagesDiscovered = messagesDiscovered,
    messagesCreated = messagesCreated,
    candidatesCreated = candidatesCreated,
    conversionsBackfilled = conversionsBackfilled
)

private fun EmailCandidateDto.toDomain() = EmailCandidate(
    id = id,
    provider = EmailProvider.fromApi(provider),
    merchant = merchant,
    cardLastFour = cardLastFour,
    amount = amount,
    currency = currency,
    direction = direction,
    eventType = eventType,
    senderName = senderName,
    senderAddress = senderAddress,
    senderDomain = senderDomain,
    categorySuggestion = categorySuggestion,
    occurredAt = occurredAt,
    confidence = confidence,
    status = status,
    subject = subject,
    duplicateOfId = duplicateOfId,
    convertedAmount = convertedAmount,
    convertedCurrency = convertedCurrency,
    exchangeRateMicros = exchangeRateMicros,
    exchangeRateAt = exchangeRateAt,
    exchangeRateSource = exchangeRateSource,
    conversionKind = conversionKind,
    conversionStatus = conversionStatus
)
