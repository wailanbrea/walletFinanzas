package com.bsolutions.wallet.presentation.ai

import com.bsolutions.wallet.core.network.AiChatMessageDto
import com.bsolutions.wallet.core.network.AiChatRequest
import com.bsolutions.wallet.core.network.AiChatResponseDto
import com.bsolutions.wallet.core.network.ApiEnvelope
import com.bsolutions.wallet.core.network.AuthPayload
import com.bsolutions.wallet.core.network.AuthUserDto
import com.bsolutions.wallet.core.network.CursorPage
import com.bsolutions.wallet.core.network.EmailAuthorizationDto
import com.bsolutions.wallet.core.network.EmailCandidateDto
import com.bsolutions.wallet.core.network.EmailConnectionDto
import com.bsolutions.wallet.core.network.EmailSyncDto
import com.bsolutions.wallet.core.network.EmailSyncRequest
import com.bsolutions.wallet.core.network.ForgotPasswordRequest
import com.bsolutions.wallet.core.network.LoginRequest
import com.bsolutions.wallet.core.network.MessageResponse
import com.bsolutions.wallet.core.network.RegisterRequest
import com.bsolutions.wallet.core.network.ReceiptDraftDto
import com.bsolutions.wallet.core.network.UpdateProfileRequest
import com.bsolutions.wallet.core.network.WalletApi
import com.bsolutions.wallet.data.repository.AuthUser
import com.bsolutions.wallet.data.repository.WalletSessionStore
import com.bsolutions.wallet.domain.model.Account
import com.bsolutions.wallet.domain.model.Category
import com.bsolutions.wallet.domain.model.Transaction
import com.bsolutions.wallet.domain.repository.AccountRepository
import com.bsolutions.wallet.domain.repository.CategoryRepository
import com.bsolutions.wallet.domain.repository.TransactionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * WalletApi que solo implementa los tres endpoints de IA y cuenta las llamadas.
 * El resto de la interfaz falla ruidosamente: si un test llegara a usarlos,
 * se vería el error en vez de pasar desapercibido.
 */
internal class CountingAiApi : WalletApi {
    var scanReceiptCalls = 0
    var parseTextCalls = 0
    var chatCalls = 0
    var lastChatMessages: List<AiChatMessageDto> = emptyList()
    var receipt: ReceiptDraftDto = ReceiptDraftDto(
        merchant = "draft",
        amount = 0L,
        amountDecimal = 0.0,
        currency = "DOP",
        type = "EXPENSE",
        date = "2026-01-01",
        categoryId = "",
        accountId = null,
        cardLastFour = null,
        note = null
    )
    var chatReply: AiChatResponseDto = AiChatResponseDto(replyMarkdown = "")

    override suspend fun scanReceipt(image: okhttp3.MultipartBody.Part): ApiEnvelope<ReceiptDraftDto> {
        scanReceiptCalls++
        return ApiEnvelope(receipt)
    }

    override suspend fun parseNaturalText(request: com.bsolutions.wallet.core.network.ParseTextRequest): ApiEnvelope<ReceiptDraftDto> {
        parseTextCalls++
        return ApiEnvelope(receipt)
    }

    override suspend fun chat(request: AiChatRequest): ApiEnvelope<AiChatResponseDto> {
        chatCalls++
        lastChatMessages = request.messages
        return ApiEnvelope(chatReply)
    }

    override suspend fun currentUsdDopRate(url: String) = error("sin uso")
    override suspend fun getProfile(): ApiEnvelope<AuthUserDto> = error("sin uso")
    override suspend fun updateProfile(request: UpdateProfileRequest): ApiEnvelope<AuthUserDto> = error("sin uso")
    override suspend fun register(request: RegisterRequest): ApiEnvelope<AuthPayload> = error("sin uso")
    override suspend fun login(request: LoginRequest): ApiEnvelope<AuthPayload> = error("sin uso")
    override suspend fun logout(): MessageResponse = error("sin uso")
    override suspend fun forgotPassword(request: ForgotPasswordRequest): MessageResponse = error("sin uso")
    override suspend fun accounts(): ApiEnvelope<List<com.bsolutions.wallet.core.network.AccountDto>> = error("sin uso")
    override suspend fun createAccount(request: com.bsolutions.wallet.core.network.CreateAccountRequest): ApiEnvelope<com.bsolutions.wallet.core.network.AccountDto> = error("sin uso")
    override suspend fun createTransaction(request: com.bsolutions.wallet.core.network.CreateTransactionRequest): ApiEnvelope<com.bsolutions.wallet.core.network.TransactionDto> = error("sin uso")
    override suspend fun updateTransaction(id: String, request: com.bsolutions.wallet.core.network.UpdateTransactionRequest): ApiEnvelope<com.bsolutions.wallet.core.network.TransactionDto> = error("sin uso")
    override suspend fun deleteTransaction(id: String): retrofit2.Response<Unit> = error("sin uso")
    override suspend fun createCategory(request: com.bsolutions.wallet.core.network.CreateCategoryRequest): ApiEnvelope<com.bsolutions.wallet.core.network.CategoryDto> = error("sin uso")
    override suspend fun pullAccounts(updatedSince: String?, cursor: String?, perPage: Int): CursorPage<com.bsolutions.wallet.core.network.AccountDto> = error("sin uso")
    override suspend fun pullTransactions(updatedSince: String?, cursor: String?, perPage: Int): CursorPage<com.bsolutions.wallet.core.network.TransactionDto> = error("sin uso")
    override suspend fun pullCategories(updatedSince: String?, cursor: String?, perPage: Int): CursorPage<com.bsolutions.wallet.core.network.CategoryDto> = error("sin uso")
    override suspend fun upsertBudget(request: com.bsolutions.wallet.core.network.BudgetSyncDto): ApiEnvelope<com.bsolutions.wallet.core.network.BudgetSyncDto> = error("sin uso")
    override suspend fun upsertGoal(request: com.bsolutions.wallet.core.network.GoalSyncDto): ApiEnvelope<com.bsolutions.wallet.core.network.GoalSyncDto> = error("sin uso")
    override suspend fun upsertDebt(request: com.bsolutions.wallet.core.network.DebtSyncDto): ApiEnvelope<com.bsolutions.wallet.core.network.DebtSyncDto> = error("sin uso")
    override suspend fun upsertPlannedPayment(request: com.bsolutions.wallet.core.network.PlannedPaymentSyncDto): ApiEnvelope<com.bsolutions.wallet.core.network.PlannedPaymentSyncDto> = error("sin uso")
    override suspend fun pullBudgets(updatedSince: String?, cursor: String?, perPage: Int): CursorPage<com.bsolutions.wallet.core.network.BudgetSyncDto> = error("sin uso")
    override suspend fun pullGoals(updatedSince: String?, cursor: String?, perPage: Int): CursorPage<com.bsolutions.wallet.core.network.GoalSyncDto> = error("sin uso")
    override suspend fun pullDebts(updatedSince: String?, cursor: String?, perPage: Int): CursorPage<com.bsolutions.wallet.core.network.DebtSyncDto> = error("sin uso")
    override suspend fun pullPlannedPayments(updatedSince: String?, cursor: String?, perPage: Int): CursorPage<com.bsolutions.wallet.core.network.PlannedPaymentSyncDto> = error("sin uso")
    override suspend fun emailConnections(): ApiEnvelope<List<EmailConnectionDto>> = error("sin uso")
    override suspend fun emailAuthorizationUrl(provider: String): ApiEnvelope<EmailAuthorizationDto> = error("sin uso")
    override suspend fun syncEmailConnection(provider: String, request: EmailSyncRequest): ApiEnvelope<EmailSyncDto> = error("sin uso")
    override suspend fun emailSyncRun(provider: String, runId: Long): ApiEnvelope<EmailSyncDto> = error("sin uso")
    override suspend fun emailCandidates(): ApiEnvelope<List<EmailCandidateDto>> = error("sin uso")
    override suspend fun reviewEmailCandidate(candidateId: String, request: com.bsolutions.wallet.core.network.EmailCandidateReviewRequest): ApiEnvelope<EmailCandidateDto> = error("sin uso")
    override suspend fun deleteEmailConnection(provider: String) = Unit
}

internal class FakeWalletSessionStore : WalletSessionStore {
    override var token: String? = null
    override var user: AuthUser? = null
    override var rememberSession: Boolean = true
    private val _userFlow = MutableStateFlow<AuthUser?>(null)
    override val userFlow: StateFlow<AuthUser?> = _userFlow

    override fun save(token: String, user: AuthUser, rememberSession: Boolean) {
        this.token = token
        this.user = user
        this.rememberSession = rememberSession
        _userFlow.value = user
    }

    override fun clear() {
        token = null
        user = null
        _userFlow.value = null
    }
}

internal class FakeAccountRepository(account: Account) : AccountRepository {
    private val accounts = MutableStateFlow(listOf(account))
    override fun getAccounts(): Flow<List<Account>> = accounts
    override suspend fun getAccount(id: String): Account? = accounts.value.firstOrNull { it.id == id }
    override suspend fun addAccount(account: Account) { accounts.value += account }
    override suspend fun updateAccount(account: Account) {
        accounts.value = accounts.value.map { if (it.id == account.id) account else it }
    }
    override suspend fun deleteAccount(id: String): List<Transaction> {
        accounts.value = accounts.value.filterNot { it.id == id }
        return emptyList()
    }
}

internal class FakeCategoryRepository(category: Category) : CategoryRepository {
    private val categories = MutableStateFlow(listOf(category))
    override fun getCategories(): Flow<List<Category>> = categories
    override suspend fun getCategory(id: String): Category? = categories.value.firstOrNull { it.id == id }
    override suspend fun getAllCategoryIdsIncludingDeleted(): Set<String> = categories.value.mapTo(mutableSetOf()) { it.id }
    override suspend fun addCategory(category: Category) = Unit
    override suspend fun deleteCategory(id: String) = Unit
}

internal class FakeTransactionRepository : TransactionRepository {
    val transactions = MutableStateFlow<List<Transaction>>(emptyList())
    override fun getTransactions(): Flow<List<Transaction>> = transactions
    override fun getTransactionsByAccount(accountId: String): Flow<List<Transaction>> = transactions
    override fun getTransactionsPaging(ownerId: String, accountId: String): androidx.paging.PagingSource<Int, Transaction> =
        object : androidx.paging.PagingSource<Int, Transaction>() {
            override suspend fun load(params: androidx.paging.PagingSource.LoadParams<Int>): androidx.paging.PagingSource.LoadResult<Int, Transaction> =
                androidx.paging.PagingSource.LoadResult.Page(emptyList(), null, null)
            override fun getRefreshKey(state: androidx.paging.PagingState<Int, Transaction>): Int? = null
        }
    override suspend fun getTransaction(id: String): Transaction? = transactions.value.firstOrNull { it.id == id }
    override suspend fun getTransactionsForDebt(debtId: String): List<Transaction> =
        transactions.value.filter { it.debtId == debtId }
    override suspend fun addTransaction(transaction: Transaction) { transactions.value += transaction }
    override suspend fun addTransactionWithBalance(transaction: Transaction) { transactions.value += transaction }
    override suspend fun updateTransaction(transaction: Transaction) {
        transactions.value = transactions.value.map { if (it.id == transaction.id) transaction else it }
    }
    override suspend fun updateTransactionWithBalance(transaction: Transaction, oldAmount: Long) {
        updateTransaction(transaction)
    }
    override suspend fun deleteTransaction(id: String) {
        transactions.value = transactions.value.filterNot { it.id == id }
    }
    override suspend fun deleteTransactionWithBalance(transaction: Transaction) {
        deleteTransaction(transaction.id)
    }
    override suspend fun addTransactionsWithBalance(transactions: List<Transaction>) {
        this.transactions.value += transactions
    }
}