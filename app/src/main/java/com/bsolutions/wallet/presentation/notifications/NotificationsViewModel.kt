package com.bsolutions.wallet.presentation.notifications

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bsolutions.wallet.core.common.CategoryPlaceholders
import com.bsolutions.wallet.core.common.CategoryRuleRepository
import com.bsolutions.wallet.core.common.EmptyCategoryRules
import com.bsolutions.wallet.core.database.WalletOwnerScope
import com.bsolutions.wallet.core.network.UsdDopRateService
import com.bsolutions.wallet.data.repository.DetectedMovementRepository
import com.bsolutions.wallet.domain.model.Account
import com.bsolutions.wallet.domain.model.Budget
import com.bsolutions.wallet.domain.model.Category
import com.bsolutions.wallet.domain.model.PlannedPayment
import com.bsolutions.wallet.domain.model.Transaction
import com.bsolutions.wallet.domain.repository.AccountRepository
import com.bsolutions.wallet.domain.repository.BudgetRepository
import com.bsolutions.wallet.domain.repository.CategoryRepository
import com.bsolutions.wallet.domain.repository.PlannedPaymentRepository
import com.bsolutions.wallet.domain.repository.TransactionRepository
import com.bsolutions.wallet.presentation.detectedmovements.DetectedMovementBookingRequest
import com.bsolutions.wallet.presentation.detectedmovements.DetectedMovementGroup
import com.bsolutions.wallet.presentation.detectedmovements.toActionableGroups
import com.bsolutions.wallet.presentation.detectedmovements.withCategorySuggestion
import com.bsolutions.wallet.presentation.plannedpayments.catchUpToNextDueDate
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject

data class ExceededBudgetNotice(
    val categoryId: String,
    val categoryName: String,
    val spentAmount: Long,
    val limitAmount: Long,
    val overAmount: Long
)

data class NotificationsUiState(
    val exceededBudgets: List<ExceededBudgetNotice> = emptyList(),
    val plannedReminders: List<PlannedPayment> = emptyList(),
    val pendingMovements: List<DetectedMovementGroup> = emptyList(),
    val accounts: List<Account> = emptyList(),
    val categories: List<Category> = emptyList(),
    val currentUsdDopRateMicros: Long? = null,
    val currentExchangeRates: com.bsolutions.wallet.core.network.ExchangeRates? = null,
    val isLoading: Boolean = false
) {
    val pendingMovementsCount: Int
        get() = pendingMovements.size

    val totalCount: Int
        get() = exceededBudgets.size + plannedReminders.size + pendingMovements.size

    val isEmpty: Boolean
        get() = totalCount == 0
}

private data class FinancialData(
    val budgets: List<Budget>,
    val categories: List<Category>,
    val transactions: List<Transaction>,
    val accounts: List<Account>
)

private data class MovementAndPlannedData(
    val plannedPayments: List<PlannedPayment>,
    val movements: List<com.bsolutions.wallet.data.local.entity.DetectedMovementEntity>,
    val rules: List<com.bsolutions.wallet.core.common.CustomCategoryRule>,
    val exchangeRates: com.bsolutions.wallet.core.network.ExchangeRates?
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class NotificationsViewModel @Inject constructor(
    private val budgetRepository: BudgetRepository,
    private val categoryRepository: CategoryRepository,
    private val transactionRepository: TransactionRepository,
    private val plannedPaymentRepository: PlannedPaymentRepository,
    private val detectedMovementRepository: DetectedMovementRepository,
    private val accountRepository: AccountRepository,
    private val ownerScope: WalletOwnerScope,
    private val usdDopRateService: UsdDopRateService? = null,
    private val categoryRules: CategoryRuleRepository = EmptyCategoryRules
) : ViewModel() {

    private val currentExchangeRates = MutableStateFlow<com.bsolutions.wallet.core.network.ExchangeRates?>(null)

    init {
        viewModelScope.launch {
            currentExchangeRates.value = runCatching {
                usdDopRateService?.currentRates()
            }.getOrNull()
        }
    }

    private val financialFlow = combine(
        budgetRepository.getBudgets(),
        categoryRepository.getCategories(),
        transactionRepository.getTransactions(),
        accountRepository.getAccounts()
    ) { budgets, categories, transactions, accounts ->
        FinancialData(budgets, categories, transactions, accounts)
    }

    private val movementAndPlannedFlow = combine(
        plannedPaymentRepository.getPlannedPayments(),
        ownerScope.ownerId.flatMapLatest(detectedMovementRepository::observeAll),
        categoryRules.rules,
        currentExchangeRates
    ) { plannedPayments, movements, rules, rates ->
        MovementAndPlannedData(plannedPayments, movements, rules, rates)
    }

    val uiState: StateFlow<NotificationsUiState> = combine(
        financialFlow,
        movementAndPlannedFlow
    ) { fin, mov ->
        val now = System.currentTimeMillis()
        val calNow = Calendar.getInstance()
        val currentMonth = calNow.get(Calendar.MONTH)
        val currentYear = calNow.get(Calendar.YEAR)

        val categoriesMap = fin.categories.associateBy { it.id }

        // 1. Presupuestos excedidos este mes
        val spentByCategory = fin.transactions
            .filter { it.type == "EXPENSE" }
            .filter {
                val cal = Calendar.getInstance().apply { timeInMillis = it.date }
                cal.get(Calendar.MONTH) == currentMonth && cal.get(Calendar.YEAR) == currentYear
            }
            .groupBy { it.categoryId }
            .mapValues { entry -> entry.value.sumOf { it.amount } }

        val exceeded = fin.budgets.mapNotNull { budget ->
            val spent = spentByCategory[budget.categoryId] ?: 0L
            if (spent > budget.limitAmount) {
                val name = categoriesMap[budget.categoryId]?.name
                    ?: CategoryPlaceholders.deleted(budget.categoryId).name
                ExceededBudgetNotice(
                    categoryId = budget.categoryId,
                    categoryName = name,
                    spentAmount = spent,
                    limitAmount = budget.limitAmount,
                    overAmount = spent - budget.limitAmount
                )
            } else null
        }

        // 2. Pagos planificados vencidos o que vencen en los próximos 7 días
        val horizonMillis = now + TimeUnit.DAYS.toMillis(7)
        val reminders = mov.plannedPayments
            .filter { it.isActive && it.nextDueDate <= horizonMillis }
            .sortedBy { it.nextDueDate }

        // 3. Movimientos bancarios detectados pendientes, ordenados de más reciente a más antigua
        val actionableMovements = mov.movements
            .toActionableGroups()
            .map { it.withCategorySuggestion(fin.categories, mov.rules) }
            .sortedByDescending { it.root.occurredAt }

        NotificationsUiState(
            exceededBudgets = exceeded,
            plannedReminders = reminders,
            pendingMovements = actionableMovements,
            accounts = fin.accounts.sortedBy { it.name },
            categories = fin.categories.sortedBy { it.name },
            currentUsdDopRateMicros = mov.exchangeRates?.usdToDopMicros,
            currentExchangeRates = mov.exchangeRates,
            isLoading = false
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = NotificationsUiState(isLoading = true)
    )

    fun bookMovement(request: DetectedMovementBookingRequest) {
        viewModelScope.launch {
            val ownerId = ownerScope.currentOwnerId()
            val account = accountRepository.getAccount(request.accountId) ?: return@launch
            val category = categoryRepository.getCategory(request.categoryId) ?: return@launch
            val type = if (request.direction.equals("income", ignoreCase = true)) "INCOME" else "EXPENSE"

            val transactionId = DetectedMovementRepository.transactionIdForCanonical(request.canonicalId)
            val existing = transactionRepository.getTransaction(transactionId)
            val allMovements = detectedMovementRepository.getAllMovements(ownerId)
            val group = allMovements.toActionableGroups().firstOrNull { it.root.id == request.canonicalId }
            val note = group?.root?.merchant ?: group?.root?.title?.ifBlank { "Movimiento detectado" } ?: "Movimiento detectado"

            val transaction = existing ?: Transaction(
                id = transactionId,
                accountId = account.id,
                amount = request.amountMinor,
                type = type,
                categoryId = category.id,
                date = request.occurredAt,
                note = note,
                currency = account.currency
            )
            if (existing == null) {
                transactionRepository.addTransactionWithBalance(transaction)
            }

            val evidenceIds = group?.evidence?.map { it.id }?.toSet() ?: setOf(request.canonicalId)
            detectedMovementRepository.completeBookingReview(
                canonicalId = request.canonicalId,
                reviewedEvidenceIds = evidenceIds,
                failedEmailEvidenceIds = emptySet(),
                ownerId = ownerId
            )
            detectedMovementRepository.resolveSiblingsPointingToBooked(
                canonicalId = request.canonicalId,
                ownerId = ownerId
            )
            if (request.rememberCategory) {
                val keyword = group?.root?.merchant ?: group?.root?.title
                if (!keyword.isNullOrBlank()) {
                    categoryRules.add(keyword, category.id)
                }
            }
        }
    }

    fun dismissMovement(canonicalId: String) {
        viewModelScope.launch {
            val ownerId = ownerScope.currentOwnerId()
            detectedMovementRepository.dismissCanonicalGroup(canonicalId, ownerId)
        }
    }

    fun dismissAllPendingMovements() {
        viewModelScope.launch {
            val ownerId = ownerScope.currentOwnerId()
            detectedMovementRepository.dismissAllPendingMovements(ownerId)
        }
    }

    fun resolvePossibleDuplicate(canonicalId: String, keepSeparate: Boolean) {
        viewModelScope.launch {
            val ownerId = ownerScope.currentOwnerId()
            detectedMovementRepository.resolvePossibleDuplicate(
                movementId = canonicalId,
                keepSeparate = keepSeparate,
                ownerId = ownerId
            )
        }
    }

    fun registerPlannedPayment(payment: PlannedPayment) {
        viewModelScope.launch {
            val account = accountRepository.getAccount(payment.accountId)
            transactionRepository.addTransactionWithBalance(
                Transaction(
                    id = UUID.randomUUID().toString(),
                    accountId = payment.accountId,
                    amount = payment.amount,
                    type = payment.type,
                    categoryId = payment.categoryId,
                    date = System.currentTimeMillis(),
                    note = payment.name,
                    currency = account?.currency ?: "DOP"
                )
            )

            if (payment.frequency == "ONCE") {
                plannedPaymentRepository.updatePlannedPayment(payment.copy(isActive = false))
            } else {
                plannedPaymentRepository.updatePlannedPayment(
                    payment.copy(nextDueDate = catchUpToNextDueDate(payment.nextDueDate, payment.frequency))
                )
            }
        }
    }

    fun deletePlannedPayment(id: String) {
        viewModelScope.launch {
            plannedPaymentRepository.deletePlannedPayment(id)
        }
    }
}
