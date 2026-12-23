@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.bsolutions.wallet.data.repository

import java.time.Instant
import java.time.OffsetDateTime
import com.bsolutions.wallet.core.network.CreateAccountRequest
import com.bsolutions.wallet.core.network.CreateCategoryRequest
import com.bsolutions.wallet.core.network.CreateTransactionRequest
import com.bsolutions.wallet.core.network.UpdateTransactionRequest
import com.bsolutions.wallet.core.network.AccountDto
import com.bsolutions.wallet.core.network.BudgetSyncDto
import com.bsolutions.wallet.core.network.GoalSyncDto
import com.bsolutions.wallet.core.network.DebtSyncDto
import com.bsolutions.wallet.core.network.PlannedPaymentSyncDto
import com.bsolutions.wallet.core.network.WalletApi
import com.bsolutions.wallet.core.database.WalletOwnerScope
import com.bsolutions.wallet.data.preferences.UserPreferencesRepository
import com.bsolutions.wallet.data.local.dao.AccountDao
import com.bsolutions.wallet.data.local.dao.CategoryDao
import com.bsolutions.wallet.data.local.dao.PendingOperationDao
import com.bsolutions.wallet.data.local.dao.TransactionDao
import com.bsolutions.wallet.data.local.dao.BudgetDao
import com.bsolutions.wallet.data.local.dao.GoalDao
import com.bsolutions.wallet.data.local.dao.DebtDao
import com.bsolutions.wallet.data.local.dao.PlannedPaymentDao
import com.bsolutions.wallet.data.local.entity.AccountEntity
import com.bsolutions.wallet.data.local.entity.CategoryEntity
import com.bsolutions.wallet.data.local.entity.PendingOperationEntity
import com.bsolutions.wallet.data.local.entity.TransactionEntity
import com.bsolutions.wallet.data.local.entity.BudgetEntity
import com.bsolutions.wallet.data.local.entity.GoalEntity
import com.bsolutions.wallet.data.local.entity.DebtEntity
import com.bsolutions.wallet.data.local.entity.PlannedPaymentEntity
import com.google.gson.Gson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

sealed interface SyncOutcome {
    /**
     * Sincronizado: [pushed] operaciones subidas, [pulled] filas traídas y [discarded]
     * descartadas por rechazo repetido del servidor. Un descarte se informa en vez de
     * pasar en silencio: significa que un cambio del usuario no llegó a la nube.
     */
    data class Success(val pushed: Int, val pulled: Int, val discarded: Int = 0) : SyncOutcome
    /** No hay sesión: la app queda local-only (degradación limpia). */
    data object NoSession : SyncOutcome
    data class Error(val message: String) : SyncOutcome
}

/**
 * Sincronización offline-first con el backend Laravel. Room es la fuente de verdad
 * local; el backend es réplica. Push idempotente (id de cliente = idempotency_key) y
 * pull incremental por updated_since. Solo corre con sesión Sanctum activa.
 */
@Singleton
class SyncRepository @Inject constructor(
    private val api: WalletApi,
    private val session: WalletSessionStore,
    private val pendingOps: PendingOperationDao,
    private val accountDao: AccountDao,
    private val categoryDao: CategoryDao,
    private val transactionDao: TransactionDao,
    private val budgetDao: BudgetDao,
    private val goalDao: GoalDao,
    private val debtDao: DebtDao,
    private val plannedPaymentDao: PlannedPaymentDao,
    private val ownerScope: WalletOwnerScope,
    private val preferences: UserPreferencesRepository,
    private val gson: Gson
) {
    val pendingCount: Flow<Int> = ownerScope.ownerId.flatMapLatest { ownerId ->
        combine(
            pendingOps.count(ownerId),
            categoryDao.countNeedingSync(ownerId),
            budgetDao.countNeedingSync(ownerId),
            goalDao.countNeedingSync(ownerId),
            debtDao.countNeedingSync(ownerId),
            plannedPaymentDao.countNeedingSync(ownerId)
        ) { counts -> counts.sum() }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private var inFlight: Deferred<SyncOutcome>? = null

    @Inject
    lateinit var movementAlertNotifier: com.bsolutions.wallet.core.notifications.MovementAlertNotifier

    /**
     * Una sola sincronización a la vez, compartida por quien la pida.
     *
     * La piden dos caminos distintos —la subida inmediata tras un cambio y el worker de
     * WorkManager—, y sin esto ambos hacían las mismas peticiones a la vez: el doble de
     * red y de batería para el mismo resultado. Quien llegue mientras otra corre espera
     * su resultado en lugar de lanzar una copia.
     */
    suspend fun sync(): SyncOutcome {
        val running = gate.withLock {
            inFlight?.takeIf { it.isActive } ?: scope.async { runSync() }.also { inFlight = it }
        }
        return try {
            running.await()
        } finally {
            gate.withLock { if (inFlight === running && running.isCompleted) inFlight = null }
        }
    }

    private suspend fun runSync(): SyncOutcome {
        if (session.token.isNullOrBlank()) return SyncOutcome.NoSession
        return try {
            val ownerId = ownerScope.currentOwnerId()
            backfillLegacyOperations()
            discardedInLastPush = 0
            // En un inicio de sesión limpio (sin cuentas locales aún), primero bajamos del
            // servidor: así las 19 categorías por defecto que ya existen en la nube quedan
            // sincronizadas sin disparar 19 POST secuenciales innecesarios.
            val isFreshDevice = accountDao.getAllAccountsIncludingDeletedOnce(ownerId).isEmpty() &&
                pendingOps.getAll(ownerId).isEmpty()
            val (pushed, pulled) = if (isFreshDevice) {
                val pDown = pull()
                val pUp = pushCategories() + push() + pushFinancialPlans()
                pUp to pDown
            } else {
                // Las categorías se suben primero porque una transacción solo puede
                // referenciar una categoría activa del mismo usuario en el backend.
                val pUp = pushCategories() + push() + pushFinancialPlans()
                val pDown = pull()
                pUp to pDown
            }
            SyncOutcome.Success(pushed, pulled, discardedInLastPush)
        } catch (e: SessionExpiredException) {
            SyncOutcome.NoSession
        } catch (e: IOException) {
            SyncOutcome.Error("Sin conexión con el servidor.")
        } catch (e: Exception) {
            SyncOutcome.Error(e.message ?: "Error de sincronización.")
        }
    }

    /**
     * Las cuentas y los movimientos solo se encolan al crearse. Todo lo que el usuario ya
     * tenía antes de que existiera la cola nunca se subió, así que en un segundo teléfono
     * no aparecía nada. Una sola vez por propietario se encola lo que falte; el push es
     * idempotente (el id del cliente es la clave), de modo que reencolar no duplica nada.
     */
    private suspend fun backfillLegacyOperations() {
        if (preferences.isSyncBackfillDone()) return
        val ownerId = ownerScope.currentOwnerId()
        for (account in accountDao.getAllAccountsIncludingDeletedOnce(ownerId)) {
            pendingOps.insert(accountOp(gson, account))
        }
        for (transaction in transactionDao.getAllTransactionsOnce(ownerId)) {
            pendingOps.insert(transactionOp(gson, transaction))
        }
        preferences.markSyncBackfillDone()
    }

    // ---------- PUSH ----------

    private suspend fun pushCategories(): Int {
        var pushed = 0
        val ownerId = ownerScope.currentOwnerId()
        for (category in categoryDao.getCategoriesNeedingSync(ownerId)) {
            try {
                api.createCategory(
                    CreateCategoryRequest(
                        id = category.id,
                        name = category.name,
                        icon = category.icon,
                        colorHex = category.colorHex,
                        type = category.type,
                        isDeleted = category.isDeleted
                    )
                )
            } catch (exception: HttpException) {
                if (exception.code() == 401) {
                    throw SessionExpiredException()
                }
                throw exception
            }
            categoryDao.markCategorySynced(ownerId, category.id)
            pushed++
        }
        return pushed
    }

    private suspend fun push(): Int {
        var pushed = 0
        val ownerId = ownerScope.currentOwnerId()
        for (op in pendingOps.getAll(ownerId)) {
            try {
                when (op.entityType) {
                    "ACCOUNT" -> pushAccount(op)
                    "TRANSACTION" -> pushTransaction(op)
                }
                pendingOps.delete(ownerId, op.id)
                pushed++
            } catch (e: HttpException) {
                when (e.code()) {
                    401 -> throw SessionExpiredException()
                    // 4xx (salvo 409 que es "ya existe" = éxito) => operación inválida
                    409 -> { pendingOps.delete(ownerId, op.id); pushed++ }
                    in 400..499 -> pendingOps.bumpAttempts(ownerId, op.id)
                    else -> pendingOps.bumpAttempts(ownerId, op.id) // 5xx: reintentar luego
                }
            }
        }
        // Descarta lo que el servidor rechaza repetidamente (evita bucles), pero se
        // cuenta antes: un descarte es un cambio del usuario que no llegó a la nube y
        // debe decirse, no desaparecer.
        discardedInLastPush = pendingOps.countFailed(ownerId, MAX_ATTEMPTS)
        pendingOps.purgeFailed(ownerId, MAX_ATTEMPTS)
        return pushed
    }

    /** Descartes de la última subida, para informarlos en el resultado. */
    private var discardedInLastPush = 0

    private suspend fun pushFinancialPlans(): Int {
        val ownerId = ownerScope.currentOwnerId()
        var pushed = 0
        try {
            for (entity in budgetDao.getNeedingSync(ownerId)) {
                api.upsertBudget(entity.toSyncDto())
                budgetDao.markSynced(ownerId, entity.id)
                pushed++
            }
            for (entity in goalDao.getNeedingSync(ownerId)) {
                api.upsertGoal(entity.toSyncDto())
                goalDao.markSynced(ownerId, entity.id)
                pushed++
            }
            for (entity in debtDao.getNeedingSync(ownerId)) {
                api.upsertDebt(entity.toSyncDto())
                debtDao.markSynced(ownerId, entity.id)
                pushed++
            }
            for (entity in plannedPaymentDao.getNeedingSync(ownerId)) {
                api.upsertPlannedPayment(entity.toSyncDto())
                plannedPaymentDao.markSynced(ownerId, entity.id)
                pushed++
            }
        } catch (exception: HttpException) {
            if (exception.code() == 401) {
                session.clear()
                throw SessionExpiredException()
            }
            throw exception
        }
        return pushed
    }

    private suspend fun pushAccount(op: PendingOperationEntity) {
        val a = gson.fromJson(op.payload, AccountEntity::class.java)
        api.createAccount(a.toCreateAccountRequest())
    }

    private suspend fun pushTransaction(op: PendingOperationEntity) {
        val t = gson.fromJson(op.payload, TransactionEntity::class.java)
        // El backend usa amount con signo; la app guarda positivo + type.
        val signedAmount = if (t.type == "INCOME") abs(t.amount) else -abs(t.amount)
        val validCategoryId = t.categoryId.takeIf { id ->
            id.isNotBlank() && categoryDao.getCategoryById(t.ownerId, id) != null
        }
        // Un movimiento borrado se replica como borrado. Un 404 significa que el
        // servidor ya no lo tiene: la cola no debe atascarse por eso.
        if (t.isDeleted) {
            val response = api.deleteTransaction(t.id)
            if (!response.isSuccessful && response.code() != 404) {
                throw HttpException(response)
            }
            return
        }

        val extractedRef = com.bsolutions.wallet.core.notifications.BankNoticeExtractor
            .extractExternalReference(t.note)
        val inferredSource = when {
            t.id.startsWith("email-auto:") -> "email"
            extractedRef != null -> "notification"
            else -> "manual"
        }

        val request = CreateTransactionRequest(
            idempotencyKey = t.id,
            accountId = t.accountId,
            amount = signedAmount,
            currency = t.currency,
            description = t.note.ifBlank { null },
            categoryId = validCategoryId,
            debtId = t.debtId,
            timestamp = isoUtc(t.date),
            status = "completed",
            externalRef = extractedRef,
            source = inferredSource
        )
        try {
            val created = api.createTransaction(request)
            // Si el servidor devolvió otra fila existente (por external_ref o email-auto:*),
            // eliminamos el duplicado local para que ambos lados queden idénticos.
            val canonicalKey = created.data.idempotencyKey ?: created.data.id
            if (canonicalKey.isNotBlank() && canonicalKey != t.id) {
                transactionDao.softDeleteTransaction(t.ownerId, t.id)
            }
        } catch (exception: HttpException) {
            // 409: la clave ya existe con otros valores, o sea que es una edicion.
            // createTransaction es inmutable a proposito, asi que se corrige por PATCH.
            if (exception.code() != 409) throw exception
            api.updateTransaction(
                id = t.id,
                request = UpdateTransactionRequest(
                    amount = signedAmount,
                    description = request.description,
                    categoryId = validCategoryId,
                    // Se manda tambien cuando es null: asi el desatar de una deuda llega.
                    debtId = t.debtId,
                    timestamp = request.timestamp
                )
            )
        }
    }

    // ---------- PULL (delta) ----------

    private suspend fun <T> fetchAllPages(
        fetchPage: suspend (cursor: String?) -> com.bsolutions.wallet.core.network.CursorPage<T>
    ): List<T> {
        val all = mutableListOf<T>()
        var cursor: String? = null
        do {
            val page = fetchPage(cursor)
            all.addAll(page.data)
            cursor = page.meta?.nextCursor
        } while (cursor != null)
        return all
    }

    private suspend fun pull(): Int {
        var pulled = 0
        var skippedWithoutDate = 0
        val ownerId = ownerScope.currentOwnerId()
        val syncStartedAt = System.currentTimeMillis()
        val lastSyncMillis = preferences.getLastSyncAtMillis()
        val lastFullSyncMillis = preferences.getLastFullSyncAtMillis()
        val hasLocalAccounts = accountDao.getAllAccountsOnce(ownerId).isNotEmpty()
        // Forzamos una conciliación completa (updatedSince = null) al menos cada 6 horas
        // o tras actualizar a esta versión, para que los movimientos borrados en el servidor
        // también desaparezcan del teléfono (los deltas updated_since no incluyen DELETEs).
        val needsFullReconcile = lastSyncMillis <= 0L ||
            lastFullSyncMillis <= 0L ||
            !hasLocalAccounts ||
            (syncStartedAt - lastFullSyncMillis) > FULL_RECONCILE_INTERVAL_MILLIS
        val updatedSince: String? = if (!needsFullReconcile) {
            isoUtc((lastSyncMillis - 60_000L).coerceAtLeast(0L))
        } else {
            null
        }
        val isIncremental = updatedSince != null

        val locallyPending = pendingOps.getAll(ownerId)
            .groupBy({ it.entityType }, { it.entityId })
            .mapValues { (_, ids) -> ids.toSet() }
        val pendingAccounts = locallyPending["ACCOUNT"].orEmpty()
        val pendingTransactions = locallyPending["TRANSACTION"].orEmpty()

        // Descarga paralela de los 7 recursos: reduce el tiempo de red a <1s en delta.
        val (remoteCategories, remoteAccounts, remoteTransactions, remoteBudgets, remoteGoals, remoteDebts, remotePlanned) =
            coroutineScope {
                val catsDef = async { fetchAllPages { c -> api.pullCategories(updatedSince = updatedSince, cursor = c) } }
                val accsDef = async { fetchAllPages { c -> api.pullAccounts(updatedSince = updatedSince, cursor = c) } }
                val txsDef = async { fetchAllPages { c -> api.pullTransactions(updatedSince = updatedSince, cursor = c) } }
                val budsDef = async { fetchAllPages { c -> api.pullBudgets(updatedSince = updatedSince, cursor = c) } }
                val goalsDef = async { fetchAllPages { c -> api.pullGoals(updatedSince = updatedSince, cursor = c) } }
                val debtsDef = async { fetchAllPages { c -> api.pullDebts(updatedSince = updatedSince, cursor = c) } }
                val planDef = async { fetchAllPages { c -> api.pullPlannedPayments(updatedSince = updatedSince, cursor = c) } }
                PullSnapshot(
                    categories = catsDef.await(),
                    accounts = accsDef.await(),
                    transactions = txsDef.await(),
                    budgets = budsDef.await(),
                    goals = goalsDef.await(),
                    debts = debtsDef.await(),
                    plannedPayments = planDef.await()
                )
            }

        // 1. Categorías en un solo lote SQLCipher (evita N fsyncs individuales).
        val existingCategoriesById = categoryDao.getAllCategoriesIncludingDeletedOnce(ownerId).associateBy { it.id }
        if (remoteCategories.isNotEmpty()) {
            val categoryEntities = remoteCategories.map { dto ->
                CategoryEntity(
                    id = dto.id,
                    name = dto.name,
                    icon = dto.icon,
                    colorHex = dto.colorHex,
                    type = dto.type ?: existingCategoriesById[dto.id]?.type ?: "EXPENSE",
                    isDeleted = dto.isDeleted,
                    needsSync = false,
                    ownerId = ownerId
                )
            }
            categoryDao.insertCategories(categoryEntities)
            pulled += categoryEntities.size
        }

        // 2. Cuentas en un solo lote.
        val remoteToLocalAccount = mutableMapOf<String, String>()
        val localAccountsById = accountDao.getAllAccountsIncludingDeletedOnce(ownerId).associateBy { it.id }
        val activeLocalAccounts = localAccountsById.values.filter { !it.isDeleted }
        val accountsToUpsert = mutableListOf<AccountEntity>()
        for (dto in remoteAccounts) {
            val local = localAccountsById[dto.id]
            when {
                local == null -> {
                    val twin = activeLocalAccounts.firstOrNull { it.matchesSameRealAccount(dto) }
                    if (twin != null) {
                        remoteToLocalAccount[dto.id] = twin.id
                    } else {
                        accountsToUpsert.add(dto.toAccountEntity(ownerId))
                    }
                }
                dto.id in pendingAccounts -> Unit
                else -> accountsToUpsert.add(
                    dto.toAccountEntity(ownerId).copy(isDeleted = !dto.isActive)
                )
            }
            pulled++
        }
        if (accountsToUpsert.isNotEmpty()) {
            accountDao.insertAccounts(accountsToUpsert)
        }

        // 3. Transacciones: precarga en memoria de categorías válidas y filas existentes
        // + un solo insertTransactions() en lote (elimina miles de consultas N+1 y fsyncs).
        val validCategoryIds = categoryDao.getAllCategoriesIncludingDeletedOnce(ownerId)
            .asSequence()
            .filter { !it.isDeleted }
            .map { it.id }
            .toHashSet()
        val existingTxById = transactionDao.getAllTransactionsIncludingDeletedOnce(ownerId).associateBy { it.id }
        val remoteTxIds = HashSet<String>(remoteTransactions.size)
        val txsToInsert = ArrayList<TransactionEntity>(remoteTransactions.size)

        for (dto in remoteTransactions) {
            val positive = abs(dto.amount)
            val type = if (dto.amount < 0) "EXPENSE" else "INCOME"
            val validCategoryId = dto.categoryId?.takeIf { it in validCategoryIds }.orEmpty()
            val localId = dto.idempotencyKey ?: dto.id
            remoteTxIds.add(localId)
            val existing = existingTxById[localId]
            val remoteDate = parseIsoOrNull(dto.timestamp) ?: existing?.date
            if (remoteDate == null) {
                skippedWithoutDate++
                continue
            }
            val entity = TransactionEntity(
                id = localId,
                accountId = remoteToLocalAccount[dto.accountId] ?: dto.accountId,
                amount = positive,
                type = type,
                categoryId = validCategoryId,
                date = remoteDate,
                note = dto.description.orEmpty(),
                currency = dto.currency,
                debtId = dto.debtId ?: existing?.debtId,
                ownerId = ownerId
            )
            if (existing == null || localId !in pendingTransactions) {
                txsToInsert.add(entity)
            }
            val localDebtId = existing?.debtId
            if (dto.debtId == null && !localDebtId.isNullOrBlank() && localId !in pendingTransactions) {
                pendingOps.insert(transactionOp(gson, entity))
            }
            pulled++
        }
        if (txsToInsert.isNotEmpty()) {
            transactionDao.insertTransactions(txsToInsert)
            // Notificar al usuario sobre movimientos nuevos registrados automáticamente en el servidor
            // (solo en sincronizaciones incrementales para no spamear el historial al iniciar sesión).
            if (isIncremental && ::movementAlertNotifier.isInitialized) {
                val accountsById = accountDao.getAllAccountsOnce(ownerId).associateBy { it.id }
                val categoriesById = categoryDao.getAllCategoriesIncludingDeletedOnce(ownerId).associateBy { it.id }
                txsToInsert
                    .filter { existingTxById[it.id] == null && it.id !in pendingTransactions }
                    .take(5)
                    .forEach { tx ->
                        movementAlertNotifier.notifyRecorded(
                            id = tx.id,
                            merchant = tx.note,
                            amountMinor = tx.amount,
                            currency = tx.currency,
                            isIncome = tx.type == "INCOME",
                            accountName = accountsById[tx.accountId]?.name,
                            categoryName = categoriesById[tx.categoryId]?.name
                        )
                    }
            }
        }

        if (!isIncremental && remoteTxIds.isNotEmpty()) {
            val localTxs = existingTxById.values.filter { !it.isDeleted }
            for (local in localTxs) {
                if (local.id !in remoteTxIds && local.id !in pendingTransactions) {
                    transactionDao.softDeleteTransaction(ownerId, local.id)
                }
            }
        }

        if (skippedWithoutDate > 0) {
            android.util.Log.w(
                "WalletSync",
                "$skippedWithoutDate movimiento(s) sin fecha utilizable; se dejan para la proxima pasada"
            )
        }

        // 4. Presupuestos, metas, deudas y pagos planificados en lotes.
        if (remoteBudgets.isNotEmpty()) {
            budgetDao.insertBudgets(
                remoteBudgets.map { dto ->
                    BudgetEntity(
                        id = dto.id,
                        categoryId = dto.categoryId,
                        limitAmount = dto.limitAmount,
                        spentAmount = dto.spentAmount,
                        period = dto.period,
                        isDeleted = dto.isDeleted,
                        needsSync = false,
                        ownerId = ownerId
                    )
                }
            )
            pulled += remoteBudgets.size
        }

        if (remoteGoals.isNotEmpty()) {
            goalDao.insertGoals(
                remoteGoals.map { dto ->
                    GoalEntity(
                        id = dto.id,
                        name = dto.name,
                        icon = dto.icon,
                        targetAmount = dto.targetAmount,
                        savedAmount = dto.savedAmount,
                        targetDate = dto.targetDate,
                        isCompleted = dto.isCompleted,
                        isDeleted = dto.isDeleted,
                        needsSync = false,
                        ownerId = ownerId
                    )
                }
            )
            pulled += remoteGoals.size
        }

        if (remoteDebts.isNotEmpty()) {
            debtDao.insertDebts(
                remoteDebts.map { dto ->
                    DebtEntity(
                        id = dto.id,
                        name = dto.name,
                        description = dto.description,
                        direction = dto.direction,
                        totalAmount = dto.totalAmount,
                        paidAmount = dto.paidAmount,
                        dueDate = dto.dueDate,
                        isClosed = dto.isClosed,
                        isDeleted = dto.isDeleted,
                        needsSync = false,
                        ownerId = ownerId
                    )
                }
            )
            pulled += remoteDebts.size
        }

        if (remotePlanned.isNotEmpty()) {
            plannedPaymentDao.insertPlannedPayments(
                remotePlanned.map { dto ->
                    PlannedPaymentEntity(
                        id = dto.id,
                        name = dto.name,
                        accountId = dto.accountId,
                        categoryId = dto.categoryId,
                        amount = dto.amount,
                        type = dto.type,
                        frequency = dto.frequency,
                        nextDueDate = dto.nextDueDate,
                        isActive = dto.isActive,
                        isDeleted = dto.isDeleted,
                        needsSync = false,
                        ownerId = ownerId
                    )
                }
            )
            pulled += remotePlanned.size
        }

        preferences.setLastSyncAtMillis(syncStartedAt)
        if (!isIncremental) {
            preferences.setLastFullSyncAtMillis(syncStartedAt)
        }

        return pulled
    }

    private data class PullSnapshot(
        val categories: List<com.bsolutions.wallet.core.network.CategoryDto>,
        val accounts: List<AccountDto>,
        val transactions: List<com.bsolutions.wallet.core.network.TransactionDto>,
        val budgets: List<BudgetSyncDto>,
        val goals: List<GoalSyncDto>,
        val debts: List<DebtSyncDto>,
        val plannedPayments: List<PlannedPaymentSyncDto>
    )

    private class SessionExpiredException : Exception()

    companion object {
        const val MAX_ATTEMPTS = 5
        private const val FULL_RECONCILE_INTERVAL_MILLIS = 6L * 60L * 60L * 1000L

        private val isoFormat: SimpleDateFormat
            get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }

        fun isoUtc(millis: Long): String = isoFormat.format(Date(millis))

        /**
         * Fecha de un instante ISO-8601 del servidor, o null si no se entiende.
         *
         * Devuelve null en vez de la hora actual a proposito. Antes, cuando una fecha no
         * se podia leer, se caia en `System.currentTimeMillis()`: como el servidor manda
         * `2026-07-31T05:12:34.000000Z` y el patron esperaba segundos secos, ninguna
         * fecha se entendia y cada sincronizacion le ponia la hora del momento a todos
         * los movimientos. El efecto visible era que la lista de recientes se barajaba
         * sola y un movimiento nuevo no salia el primero: los viejos acababan de
         * "ocurrir" hace un instante.
         *
         * `Instant.parse` acepta la fraccion de segundo; `OffsetDateTime` cubre las
         * fechas con desfase (`+00:00`) en vez de Z, y el formato viejo queda de ultimo
         * por si algun dia responde un servidor que escriba asi.
         */
        fun parseIsoOrNull(value: String?): Long? {
            if (value.isNullOrBlank()) return null

            return runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
                ?: runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
                ?: runCatching { isoFormat.parse(value)?.time }.getOrNull()
        }

        /** Snapshot JSON para encolar una cuenta. */
        fun accountOp(gson: Gson, account: AccountEntity): PendingOperationEntity =
            PendingOperationEntity(
                id = "ACCOUNT:${account.id}",
                entityType = "ACCOUNT",
                entityId = account.id,
                payload = gson.toJson(account),
                createdAt = System.currentTimeMillis(),
                ownerId = account.ownerId
            )

        /** Snapshot JSON para encolar un movimiento. */
        fun transactionOp(gson: Gson, transaction: TransactionEntity): PendingOperationEntity =
            PendingOperationEntity(
                id = "TRANSACTION:${transaction.id}",
                entityType = "TRANSACTION",
                entityId = transaction.id,
                payload = gson.toJson(transaction),
                createdAt = System.currentTimeMillis(),
                ownerId = transaction.ownerId
            )
    }
}

internal fun AccountEntity.toCreateAccountRequest() = CreateAccountRequest(
    id = id,
    name = name,
    balance = balance,
    currency = currency,
    institutionName = institutionName,
    countryCode = countryCode,
    cardLastFour = cardLastFour,
    type = type,
    creditLimit = creditLimit,
    isActive = !isDeleted
)

/**
 * Decide si una cuenta que llega del servidor y una local son la misma cuenta real
 * creada por separado en cada dispositivo.
 *
 * Se exige que coincida la divisa y, ademas, una de dos evidencias fuertes: los cuatro
 * digitos de la tarjeta en la misma institucion, o el mismo nombre en la misma
 * institucion. Emparejar solo por nombre seria temerario —"Ahorros" existe en varios
 * bancos— y equivocarse aqui mezcla el dinero de dos cuentas distintas, que es peor
 * que dejar un duplicado a la vista.
 */
internal fun AccountEntity.matchesSameRealAccount(remote: AccountDto): Boolean {
    if (isDeleted || !currency.equals(remote.currency, ignoreCase = true)) return false

    val sameInstitution = normalizeForMatch(institutionName) == normalizeForMatch(remote.institutionName)
    if (!sameInstitution) return false

    val localDigits = cardLastFour?.takeIf { it.isNotBlank() }
    val remoteDigits = remote.cardLastFour?.takeIf { it.isNotBlank() }
    if (localDigits != null && remoteDigits != null) return localDigits == remoteDigits

    // Sin digitos que comparar, el nombre dentro de la misma institucion es lo unico
    // que queda. Una institucion vacia a ambos lados no basta como evidencia.
    if (normalizeForMatch(institutionName).isEmpty()) return false
    return normalizeForMatch(name) == normalizeForMatch(remote.name)
}

private fun normalizeForMatch(value: String?): String =
    value?.trim()?.lowercase()?.replace(Regex("\\s+"), " ").orEmpty()

internal fun AccountDto.toAccountEntity(ownerId: String) = AccountEntity(
    id = id,
    name = name,
    // Un backend sin la migracion de type no manda la clave. Traer un limite de
    // credito solo tiene sentido en una tarjeta, asi que eso basta para reconocerla;
    // sin esa pista, toda cuenta remota era bancaria antes de que existiera el campo.
    // Importa acertar: una tarjeta marcada como banco suma su saldo al Balance Total
    // como si fuera dinero propio, cuando es credito del banco.
    type = type ?: if (creditLimit != null) "CREDIT_CARD" else "BANK",
    balance = balance,
    currency = currency,
    countryCode = countryCode,
    institutionName = institutionName,
    cardLastFour = cardLastFour,
    ownerId = ownerId,
    creditLimit = creditLimit
)

private fun BudgetEntity.toSyncDto() = BudgetSyncDto(
    id = id,
    categoryId = categoryId,
    limitAmount = limitAmount,
    spentAmount = spentAmount,
    period = period,
    isDeleted = isDeleted
)

private fun GoalEntity.toSyncDto() = GoalSyncDto(
    id = id,
    name = name,
    icon = icon,
    targetAmount = targetAmount,
    savedAmount = savedAmount,
    targetDate = targetDate,
    isCompleted = isCompleted,
    isDeleted = isDeleted
)

private fun DebtEntity.toSyncDto() = DebtSyncDto(
    id = id,
    name = name,
    description = description,
    direction = direction,
    totalAmount = totalAmount,
    paidAmount = paidAmount,
    dueDate = dueDate,
    isClosed = isClosed,
    isDeleted = isDeleted
)

private fun PlannedPaymentEntity.toSyncDto() = PlannedPaymentSyncDto(
    id = id,
    name = name,
    accountId = accountId,
    categoryId = categoryId,
    amount = amount,
    type = type,
    frequency = frequency,
    nextDueDate = nextDueDate,
    isActive = isActive,
    isDeleted = isDeleted
)
