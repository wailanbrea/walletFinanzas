package com.bsolutions.wallet.presentation.notifications

import androidx.paging.PagingSource
import com.bsolutions.wallet.core.database.WalletOwnerScope
import com.bsolutions.wallet.data.repository.AuthUser
import com.bsolutions.wallet.data.repository.WalletSessionStore
import com.bsolutions.wallet.data.local.dao.DetectedMovementDao
import com.bsolutions.wallet.data.local.entity.DetectedMovementEntity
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `pending movements are ordered from newest to oldest and can be cleared without deleting`() = runTest(testDispatcher) {
        val fakeDao = FakeTestDetectedMovementDao()
        val repository = DetectedMovementRepository(fakeDao)
        val ownerScope = WalletOwnerScope(TestSessionStore())

        val m1 = DetectedMovementEntity(
            id = "mov-old",
            source = "BANK_NOTIFICATION",
            title = "Supermercado A",
            amountMinor = 1500_00L,
            occurredAt = 1000L,
            status = "PENDING"
        )
        val m2 = DetectedMovementEntity(
            id = "mov-new",
            source = "BANK_NOTIFICATION",
            title = "Farmacia B",
            amountMinor = 500_00L,
            occurredAt = 5000L,
            status = "PENDING"
        )
        fakeDao.insertMovement(m1)
        fakeDao.insertMovement(m2)

        val viewModel = NotificationsViewModel(
            budgetRepository = FakeBudgetRepository(),
            categoryRepository = FakeCategoryRepository(),
            transactionRepository = FakeTransactionRepository(),
            plannedPaymentRepository = FakePlannedPaymentRepository(),
            detectedMovementRepository = repository,
            accountRepository = FakeAccountRepository(),
            ownerScope = ownerScope
        )

        val collectJob = backgroundScope.launch { viewModel.uiState.collect {} }
        advanceUntilIdle()

        // 1. Verificación del orden: de más reciente (5000L) a más antigua (1000L)
        val items = viewModel.uiState.value.pendingMovements
        assertEquals(2, items.size)
        assertEquals("mov-new", items[0].root.id)
        assertEquals("mov-old", items[1].root.id)

        // 2. Limpiar todas las notificaciones: cambia estado a DISMISSED sin borrar las filas
        viewModel.dismissAllPendingMovements()
        advanceUntilIdle()

        // Las notificaciones quedan en 0
        assertEquals(0, viewModel.uiState.value.pendingMovements.size)
        // Pero en la base de datos siguen existiendo exactamente los 2 registros
        val allInDb = fakeDao.getAll("guest")
        assertEquals(2, allInDb.size)
        assertTrue(allInDb.all { it.status == "DISMISSED" })
    }

    @Test
    fun `dismiss single movement marks it as dismissed without deleting`() = runTest(testDispatcher) {
        val fakeDao = FakeTestDetectedMovementDao()
        val repository = DetectedMovementRepository(fakeDao)
        val ownerScope = WalletOwnerScope(TestSessionStore())

        val m1 = DetectedMovementEntity(
            id = "mov-1",
            source = "BANK_NOTIFICATION",
            title = "Aviso 1",
            amountMinor = 100_00L,
            occurredAt = 2000L,
            status = "PENDING"
        )
        val m2 = DetectedMovementEntity(
            id = "mov-2",
            source = "BANK_NOTIFICATION",
            title = "Aviso 2",
            amountMinor = 200_00L,
            occurredAt = 3000L,
            status = "PENDING"
        )
        fakeDao.insertMovement(m1)
        fakeDao.insertMovement(m2)

        val viewModel = NotificationsViewModel(
            budgetRepository = FakeBudgetRepository(),
            categoryRepository = FakeCategoryRepository(),
            transactionRepository = FakeTransactionRepository(),
            plannedPaymentRepository = FakePlannedPaymentRepository(),
            detectedMovementRepository = repository,
            accountRepository = FakeAccountRepository(),
            ownerScope = ownerScope
        )

        val collectJob = backgroundScope.launch { viewModel.uiState.collect {} }
        advanceUntilIdle()
        assertEquals(2, viewModel.uiState.value.pendingMovements.size)

        // Descartar solo mov-2 ("No clasificar")
        viewModel.dismissMovement("mov-2")
        advanceUntilIdle()

        val remaining = viewModel.uiState.value.pendingMovements
        assertEquals(1, remaining.size)
        assertEquals("mov-1", remaining[0].root.id)

        // En la base de datos se conservan ambos registros
        val allInDb = fakeDao.getAll("guest")
        assertEquals(2, allInDb.size)
        assertEquals("DISMISSED", allInDb.first { it.id == "mov-2" }.status)
        assertEquals("PENDING", allInDb.first { it.id == "mov-1" }.status)
    }
}

private class TestSessionStore : WalletSessionStore {
    override val token: String? = null
    override val user: AuthUser? = null
    override val rememberSession: Boolean = true
    override val userFlow: kotlinx.coroutines.flow.StateFlow<AuthUser?> = MutableStateFlow(null)
    override fun save(token: String, user: AuthUser, rememberSession: Boolean) = Unit
    override fun clear() = Unit
}

private class FakeTestDetectedMovementDao : DetectedMovementDao {
    private val movements = mutableListOf<DetectedMovementEntity>()
    private val flow = MutableStateFlow<List<DetectedMovementEntity>>(emptyList())

    private fun update() {
        flow.value = movements.toList()
    }

    override fun observeAll(ownerId: String): Flow<List<DetectedMovementEntity>> = flow
    override fun getPendingMovements(ownerId: String): Flow<List<DetectedMovementEntity>> =
        flow.map { list -> list.filter { it.status == "PENDING" && it.duplicateOfId == null } }

    override suspend fun getMovementById(ownerId: String, id: String) = movements.find { it.id == id }
    override suspend fun getByOrigin(ownerId: String, source: String, sourceReference: String) = null
    override suspend fun findCanonicalCandidates(ownerId: String, fromInclusive: Long, toInclusive: Long) = emptyList<DetectedMovementEntity>()
    override suspend fun getEvidence(ownerId: String, canonicalId: String) = emptyList<DetectedMovementEntity>()
    override suspend fun findPendingPossibleDuplicatesPointingTo(ownerId: String, canonicalId: String) = emptyList<DetectedMovementEntity>()
    override suspend fun insertMovement(movement: DetectedMovementEntity): Long {
        movements.add(movement)
        update()
        return 1L
    }
    override suspend fun insertAll(movements: List<DetectedMovementEntity>): List<Long> = emptyList()
    override suspend fun reassignCanonicalGroup(ownerId: String, oldCanonicalId: String, newCanonicalId: String, reason: String) {}
    override suspend fun resolveCanonicalAsSeparate(ownerId: String, canonicalId: String) = 0
    override suspend fun resolveCanonicalAsTransactionDuplicate(ownerId: String, canonicalId: String, transactionReference: String, reason: String) = 0
    override suspend fun updateEvidenceReviewState(ownerId: String, evidenceId: String, status: String, needsSync: Boolean) = 0
    override suspend fun updateCanonicalGroupStatus(ownerId: String, canonicalId: String, status: String, needsSync: Boolean) {
        movements.replaceAll { if (it.id == canonicalId || it.canonicalId == canonicalId) it.copy(status = status) else it }
        update()
    }
    override suspend fun updateStatus(ownerId: String, id: String, status: String, needsSync: Boolean) {}
    override suspend fun deleteMovement(ownerId: String, id: String) {
        movements.removeAll { it.id == id }
        update()
    }
    override suspend fun purgeProcessedMovements(ownerId: String) {}
    override suspend fun dismissAllPending(ownerId: String): Int {
        var count = 0
        movements.replaceAll {
            if (it.status == "PENDING") {
                count++
                it.copy(status = "DISMISSED")
            } else it
        }
        update()
        return count
    }
    override suspend fun getAll(ownerId: String) = movements.toList()
}

private class FakeBudgetRepository : BudgetRepository {
    override fun getBudgets(): Flow<List<Budget>> = flowOf(emptyList())
    override suspend fun getBudgetByCategory(categoryId: String): Budget? = null
    override suspend fun addBudget(budget: Budget) {}
    override suspend fun updateBudget(budget: Budget) {}
    override suspend fun deleteBudget(id: String) {}
}

private class FakeCategoryRepository : CategoryRepository {
    override fun getCategories(): Flow<List<Category>> = flowOf(emptyList())
    override suspend fun getCategory(id: String): Category? = null
    override suspend fun getAllCategoryIdsIncludingDeleted(): Set<String> = emptySet()
    override suspend fun addCategory(category: Category) {}
    override suspend fun deleteCategory(id: String) {}
}

private class FakeTransactionRepository : TransactionRepository {
    override fun getTransactions(): Flow<List<Transaction>> = flowOf(emptyList())
    override fun getTransactionsByAccount(accountId: String): Flow<List<Transaction>> = flowOf(emptyList())
    override fun getTransactionsPaging(ownerId: String, accountId: String): PagingSource<Int, Transaction> =
        object : PagingSource<Int, Transaction>() {
            override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Transaction> = LoadResult.Page(emptyList(), null, null)
            override fun getRefreshKey(state: androidx.paging.PagingState<Int, Transaction>): Int? = null
        }
    override suspend fun getTransaction(id: String): Transaction? = null
    override suspend fun getTransactionsForDebt(debtId: String): List<Transaction> = emptyList()
    override suspend fun addTransaction(transaction: Transaction) {}
    override suspend fun addTransactionWithBalance(transaction: Transaction) {}
    override suspend fun updateTransaction(transaction: Transaction) {}
    override suspend fun updateTransactionWithBalance(transaction: Transaction, oldAmount: Long) {}
    override suspend fun deleteTransaction(id: String) {}
    override suspend fun deleteTransactionWithBalance(transaction: Transaction) {}
    override suspend fun addTransactionsWithBalance(transactions: List<Transaction>) {}
}

private class FakePlannedPaymentRepository : PlannedPaymentRepository {
    override fun getPlannedPayments(): Flow<List<PlannedPayment>> = flowOf(emptyList())
    override suspend fun getPlannedPayment(id: String): PlannedPayment? = null
    override suspend fun addPlannedPayment(payment: PlannedPayment) {}
    override suspend fun updatePlannedPayment(payment: PlannedPayment) {}
    override suspend fun deletePlannedPayment(id: String) {}
}

private class FakeAccountRepository : AccountRepository {
    override fun getAccounts(): Flow<List<Account>> = flowOf(emptyList())
    override suspend fun getAccount(id: String): Account? = null
    override suspend fun addAccount(account: Account) {}
    override suspend fun updateAccount(account: Account) {}
    override suspend fun deleteAccount(id: String): List<Transaction> = emptyList()
}
