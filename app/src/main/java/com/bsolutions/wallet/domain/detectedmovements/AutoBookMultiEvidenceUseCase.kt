package com.bsolutions.wallet.domain.detectedmovements

import com.bsolutions.wallet.core.common.CustomCategoryRule
import com.bsolutions.wallet.core.common.EmptyCategoryRules
import com.bsolutions.wallet.core.common.ExpenseCategorizer
import com.bsolutions.wallet.core.common.CategoryRuleRepository
import com.bsolutions.wallet.core.database.WalletOwnerScope
import com.bsolutions.wallet.core.network.ExchangeRates
import com.bsolutions.wallet.core.network.UsdDopRateService
import com.bsolutions.wallet.data.local.entity.DetectedMovementEntity
import com.bsolutions.wallet.data.repository.DetectedMovementRepository
import com.bsolutions.wallet.data.repository.EmailConnectionsRepository
import com.bsolutions.wallet.domain.model.Account
import com.bsolutions.wallet.domain.model.Category
import com.bsolutions.wallet.domain.model.Transaction
import com.bsolutions.wallet.domain.repository.AccountRepository
import com.bsolutions.wallet.domain.repository.CategoryRepository
import com.bsolutions.wallet.domain.repository.TransactionRepository
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Registra automáticamente los movimientos detectados con múltiples evidencias.
 *
 * Se ejecuta en tres puntos: al abrir la app (foreground), en el worker periódico de
 * correos (15 min) y en la pantalla de movimientos. Antes solo corría en la pantalla,
 * así que un consumo con varias evidencias quedaba esperando un toque del usuario.
 */
@Singleton
class AutoBookMultiEvidenceUseCase @Inject constructor(
    private val detectedMovementRepository: DetectedMovementRepository,
    private val accountRepository: AccountRepository,
    private val categoryRepository: CategoryRepository,
    private val transactionRepository: TransactionRepository,
    private val emailConnectionsRepository: EmailConnectionsRepository,
    private val ownerScope: WalletOwnerScope,
    private val categoryRules: CategoryRuleRepository
) {
    @Inject
    lateinit var movementAlertNotifier: com.bsolutions.wallet.core.notifications.MovementAlertNotifier
    /**
     * Registra los movimientos pendientes con ≥2 evidencias, cuenta identificada y
     * categoría resuelta. Devuelve el número de movimientos registrados.
     */
    suspend fun execute(
        usdDopRateMicros: Long? = null,
        exchangeRates: ExchangeRates? = null
    ): Int {
        val ownerId = ownerScope.currentOwnerId()
        val movements = detectedMovementRepository.getAllMovements(ownerId)
        val groups = movements.toActionableGroups().filter {
            it.root.status == "PENDING" && !it.isPossibleDuplicate && it.evidence.size >= 2
        }
        if (groups.isEmpty()) return 0

        val accounts = accountRepository.getAccounts().first()
        val categories = categoryRepository.getCategories().first()
        val customRules = categoryRules.rules.first()

        var booked = 0
        for (group in groups) {
            val root = group.root
            val amount = root.amountMinor ?: continue

            // Solo se registra cuando se sabe a qué cuenta va: por últimos 4 dígitos de tarjeta
            // o, si es un recibo directo de PayPal sin tarjeta bancaria, hacia la cuenta PayPal.
            val account = resolveTargetAccount(root, accounts) ?: continue

            val targetText = listOfNotNull(root.merchant, root.title)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            val catId = root.suggestedCategoryId
                ?: ExpenseCategorizer.categoryIdFor(targetText, categories, customRules)
                ?: "cat_otros"

            val category = categories.firstOrNull { it.id == catId }
                ?: categories.firstOrNull { it.id == "cat_otros" }
                ?: categories.firstOrNull() ?: continue

            val convertedAmount = amountForAccount(root, account, usdDopRateMicros, exchangeRates) ?: continue

            val request = DetectedMovementBookingRequest(
                canonicalId = root.canonicalId ?: root.id,
                accountId = account.id,
                categoryId = category.id,
                amountMinor = convertedAmount,
                direction = root.direction,
                occurredAt = root.occurredAt
            )
            if (book(request, usdDopRateMicros, exchangeRates)) booked++
        }
        return booked
    }

    private suspend fun book(
        request: DetectedMovementBookingRequest,
        usdDopRateMicros: Long?,
        exchangeRates: ExchangeRates? = null
    ): Boolean {
        val group = currentGroup(request.canonicalId) ?: return false
        val account = accountRepository.getAccount(request.accountId) ?: return false
        val category = categoryRepository.getCategory(request.categoryId) ?: return false

        val type = request.direction.toTransactionType()
        if (category.type != type && category.type != "BOTH") return false
        if (request.amountMinor <= 0L) return false
        if (amountForAccount(group.root, account, usdDopRateMicros, exchangeRates) == null) return false
        if (request.occurredAt <= 0L) return false

        val transactionId = DetectedMovementRepository.transactionIdForCanonical(request.canonicalId)
        val existing = transactionRepository.getTransaction(transactionId)
        if (existing == null) {
            val transaction = Transaction(
                id = transactionId,
                accountId = account.id,
                amount = request.amountMinor,
                type = type,
                categoryId = category.id,
                date = request.occurredAt,
                note = group.root.merchant ?: group.root.title.ifBlank { "Movimiento detectado" },
                currency = account.currency
            )
            transactionRepository.addTransactionWithBalance(transaction)
            // Verificación: el movimiento debe haber quedado guardado.
            if (transactionRepository.getTransaction(transactionId) == null) return false
        }

        val bookedCategory = categoryRepository.getCategory(request.categoryId) ?: return false
        val bookedAccount = accountRepository.getAccount(request.accountId) ?: return false

        val failedEvidence = confirmEmailEvidence(group, bookedCategory.name)
        detectedMovementRepository.completeBookingReview(
            canonicalId = request.canonicalId,
            reviewedEvidenceIds = group.evidence.map { it.id }.toSet(),
            failedEmailEvidenceIds = failedEvidence,
            ownerId = ownerScope.currentOwnerId()
        )
        detectedMovementRepository.resolveSiblingsPointingToBooked(
            canonicalId = request.canonicalId,
            ownerId = ownerScope.currentOwnerId()
        )
        if (::movementAlertNotifier.isInitialized) {
            movementAlertNotifier.notifyRecorded(
                id = transactionId,
                merchant = group.root.merchant ?: group.root.title.ifBlank { "Movimiento detectado" },
                amountMinor = request.amountMinor,
                currency = bookedAccount.currency,
                isIncome = type == "INCOME",
                accountName = bookedAccount.name,
                categoryName = bookedCategory.name
            )
        }
        return true
    }

    private suspend fun confirmEmailEvidence(
        group: DetectedMovementGroup,
        categoryName: String
    ): Set<String> = group.evidence.filter { it.source.isEmailEvidence() }
        .mapNotNullTo(linkedSetOf()) { evidence ->
            val candidateId = evidence.sourceReference ?: return@mapNotNullTo evidence.id
            evidence.id.takeUnless {
                runCatching {
                    emailConnectionsRepository.reviewCandidateRemotely(
                        id = candidateId,
                        action = "categorize",
                        category = categoryName
                    )
                }.isSuccess
            }
        }

    private suspend fun currentGroup(canonicalId: String): DetectedMovementGroup? {
        val ownerId = ownerScope.currentOwnerId()
        val movements = detectedMovementRepository.getAllMovements(ownerId)
        return movements.toActionableGroups().firstOrNull { it.root.id == canonicalId }
    }
}

data class DetectedMovementBookingRequest(
    val canonicalId: String,
    val accountId: String,
    val categoryId: String,
    val amountMinor: Long,
    val direction: String,
    val occurredAt: Long
)

data class DetectedMovementGroup(
    val root: DetectedMovementEntity,
    val evidence: List<DetectedMovementEntity>
) {
    val isPossibleDuplicate: Boolean
        get() = root.possibleDuplicateOfId != null
}

internal fun amountForAccount(
    movement: DetectedMovementEntity,
    account: Account,
    usdDopRateMicros: Long?,
    exchangeRates: ExchangeRates? = null
): Long? = when {
    movement.currency.equals(account.currency, ignoreCase = true) -> movement.amountMinor?.safeAbsoluteValue()
    exchangeRates != null && movement.amountMinor != null &&
        exchangeRates.rateMicros(movement.currency, account.currency) != null ->
        exchangeRates.convertMinor(movement.amountMinor, movement.currency, account.currency)?.safeAbsoluteValue()
    movement.currency.equals("USD", ignoreCase = true) && account.currency.equals("DOP", ignoreCase = true) && usdDopRateMicros != null ->
        movement.amountMinor?.let { UsdDopRateService.convertUsdMinorToDop(it, usdDopRateMicros) }?.safeAbsoluteValue()
    movement.baseCurrency.equals(account.currency, ignoreCase = true) -> movement.baseAmountMinor?.safeAbsoluteValue()
    else -> null
}

internal fun List<DetectedMovementEntity>.toActionableGroups(): List<DetectedMovementGroup> {
    val roots = filter { it.duplicateOfId == null }
    return roots.mapNotNull { root ->
        val evidence = filter {
            it.id == root.id ||
            it.canonicalId == root.id ||
            (root.merchant != null && it.merchant == root.merchant &&
             root.amountMinor != null && it.amountMinor == root.amountMinor &&
             root.last4Digits != null && it.last4Digits == root.last4Digits)
        }.distinctBy { it.id }
        val actionable = root.status == "PENDING"
        if (!actionable) null else DetectedMovementGroup(root, evidence.sortedBy { it.occurredAt })
    }.distinctBy { group ->
        val r = group.root
        if (r.merchant != null && r.amountMinor != null && r.last4Digits != null) {
            "${r.merchant.lowercase(Locale.ROOT)}_${r.amountMinor}_${r.last4Digits}_${r.occurredAt / 3600000}"
        } else {
            r.canonicalId ?: r.id
        }
    }.sortedByDescending { it.root.occurredAt }
}

internal fun String.toTransactionType(): String =
    if (this.equals("income", ignoreCase = true)) "INCOME" else "EXPENSE"

internal fun String.isEmailEvidence(): Boolean =
    this.startsWith("EMAIL_")

internal fun resolveTargetAccount(
    movement: DetectedMovementEntity,
    accounts: List<Account>
): Account? {
    if (!movement.last4Digits.isNullOrBlank()) {
        return accounts.firstOrNull { it.cardLastFour == movement.last4Digits }
    }
    val combined = listOfNotNull(movement.merchant, movement.senderOrApp, movement.title)
        .joinToString(" ")
        .lowercase(Locale.ROOT)
    if (combined.contains("paypal")) {
        return accounts.firstOrNull { it.name.equals("PayPal", ignoreCase = true) }
            ?: accounts.firstOrNull { it.name.contains("paypal", ignoreCase = true) && it.currency.equals("USD", ignoreCase = true) }
            ?: accounts.firstOrNull { it.name.contains("paypal", ignoreCase = true) }
    }
    return null
}

internal fun Long?.safeAbsoluteValue(): Long? = this?.let { kotlin.math.abs(it) }
