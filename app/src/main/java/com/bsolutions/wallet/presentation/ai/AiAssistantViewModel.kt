package com.bsolutions.wallet.presentation.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bsolutions.wallet.core.common.WalletErrorMessages
import com.bsolutions.wallet.core.network.ReceiptDraftDto
import com.bsolutions.wallet.data.repository.AiFinancialRepository
import com.bsolutions.wallet.domain.repository.AccountRepository
import com.bsolutions.wallet.domain.repository.CategoryRepository
import com.bsolutions.wallet.domain.repository.TransactionRepository
import com.bsolutions.wallet.domain.model.Account
import com.bsolutions.wallet.domain.model.Category
import com.bsolutions.wallet.domain.model.Transaction
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject

data class TransactionDraft(
    val merchant: String,
    val amount: Long, // centavos
    val currency: String,
    val type: String, // "EXPENSE", "INCOME"
    val dateEpoch: Long,
    val categoryId: String,
    val accountId: String,
    val note: String,
    val confidence: Double? = null
)

data class AiAssistantUiState(
    val isProcessing: Boolean = false,
    val processingMessage: String? = null,
    val draft: TransactionDraft? = null,
    val error: String? = null,
    val accounts: List<Account> = emptyList(),
    val categories: List<Category> = emptyList()
)

@HiltViewModel
class AiAssistantViewModel @Inject constructor(
    private val aiRepository: AiFinancialRepository,
    private val transactionRepository: TransactionRepository,
    private val accountRepository: AccountRepository,
    private val categoryRepository: CategoryRepository
) : ViewModel() {

    val accounts: StateFlow<List<Account>> = accountRepository.getAccounts()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val categories: StateFlow<List<Category>> = categoryRepository.getCategories()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _uiState = MutableStateFlow(AiAssistantUiState())
    val uiState: StateFlow<AiAssistantUiState> = combine(
        _uiState,
        accounts,
        categories
    ) { state, accs, cats ->
        state.copy(accounts = accs, categories = cats)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AiAssistantUiState())

    /**
     * Guarda para que la pantalla la llame ANTES de abrir el picker de fotos o el
     * micrófono: si el dispositivo está en Modo Local, la llamada a la IA fallaría
     * con 401 y el usuario habría perdido el tiempo eligiendo foto o hablando.
     * Devuelve true si hay sesión y puede continuar.
     */
    fun requireSessionForAi(): Boolean {
        if (aiRepository.hasSession()) return true
        _uiState.value = _uiState.value.copy(error = WalletErrorMessages.noSessionMessage())
        return false
    }

    fun scanReceipt(imageBytes: ByteArray) {
        viewModelScope.launch {
            if (!aiRepository.hasSession()) {
                _uiState.value = _uiState.value.copy(
                    isProcessing = false,
                    processingMessage = null,
                    error = WalletErrorMessages.noSessionMessage()
                )
                return@launch
            }
            _uiState.value = _uiState.value.copy(
                isProcessing = true,
                processingMessage = "Analizando recibo con IA...",
                error = null,
                draft = null
            )
            val result = aiRepository.scanReceipt(imageBytes)
            result.onSuccess { dto ->
                val currentAccounts = accounts.value.ifEmpty { accountRepository.getAccounts().first() }
                val currentCategories = categories.value.ifEmpty { categoryRepository.getCategories().first() }
                val draft = mapDtoToDraft(dto, currentAccounts, currentCategories)
                _uiState.value = _uiState.value.copy(
                    isProcessing = false,
                    processingMessage = null,
                    draft = draft
                )
            }.onFailure { ex ->
                _uiState.value = _uiState.value.copy(
                    isProcessing = false,
                    processingMessage = null,
                    error = "No se pudo leer el recibo: ${WalletErrorMessages.aiService(ex, hadSession = true)}"
                )
            }
        }
    }

    fun processSpokenText(text: String) {
        if (text.isBlank()) return
        viewModelScope.launch {
            if (!aiRepository.hasSession()) {
                _uiState.value = _uiState.value.copy(
                    isProcessing = false,
                    processingMessage = null,
                    error = WalletErrorMessages.noSessionMessage()
                )
                return@launch
            }
            _uiState.value = _uiState.value.copy(
                isProcessing = true,
                processingMessage = "Interpretando comando de voz...",
                error = null,
                draft = null
            )
            val result = aiRepository.parseNaturalText(text)
            result.onSuccess { dto ->
                val currentAccounts = accounts.value.ifEmpty { accountRepository.getAccounts().first() }
                val currentCategories = categories.value.ifEmpty { categoryRepository.getCategories().first() }
                val draft = mapDtoToDraft(dto, currentAccounts, currentCategories)
                _uiState.value = _uiState.value.copy(
                    isProcessing = false,
                    processingMessage = null,
                    draft = draft
                )
            }.onFailure { ex ->
                _uiState.value = _uiState.value.copy(
                    isProcessing = false,
                    processingMessage = null,
                    error = "No se pudo interpretar el dictado: ${WalletErrorMessages.aiService(ex, hadSession = true)}"
                )
            }
        }
    }

    fun confirmAndSaveDraft(draft: TransactionDraft) {
        viewModelScope.launch {
            try {
                val currentAccounts = accounts.value.ifEmpty { accountRepository.getAccounts().first() }
                val currentCategories = categories.value.ifEmpty { categoryRepository.getCategories().first() }

                val targetAccount = currentAccounts.firstOrNull { it.id == draft.accountId }
                    ?: currentAccounts.firstOrNull { it.name.contains("cartera", ignoreCase = true) || it.name.contains("efectivo", ignoreCase = true) }
                    ?: currentAccounts.firstOrNull()

                if (targetAccount == null) {
                    _uiState.value = _uiState.value.copy(
                        error = "No tienes ninguna cuenta creada para guardar el movimiento."
                    )
                    return@launch
                }

                val targetCategory = currentCategories.firstOrNull { it.id == draft.categoryId }
                    ?: currentCategories.firstOrNull { it.name.equals(draft.categoryId, ignoreCase = true) }
                    ?: currentCategories.firstOrNull()

                val transaction = Transaction(
                    id = UUID.randomUUID().toString(),
                    accountId = targetAccount.id,
                    amount = draft.amount,
                    type = draft.type,
                    categoryId = targetCategory?.id ?: "",
                    date = draft.dateEpoch,
                    note = draft.note.ifBlank { draft.merchant },
                    currency = targetAccount.currency
                )
                transactionRepository.addTransactionWithBalance(transaction)
                _uiState.value = _uiState.value.copy(draft = null, error = null)
            } catch (e: Exception) {
                // Guardado local (Room): no se filtra el mensaje técnico crudo al usuario.
                _uiState.value = _uiState.value.copy(
                    error = WalletErrorMessages.localSave()
                )
            }
        }
    }

    fun dismissDraft() {
        _uiState.value = _uiState.value.copy(draft = null, error = null)
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    private fun mapDtoToDraft(
        dto: ReceiptDraftDto,
        accounts: List<Account>,
        categories: List<Category>
    ): TransactionDraft {
        // Encontrar cuenta sugerida
        val matchedAccount = accounts.firstOrNull { it.id == dto.accountId }
            ?: accounts.firstOrNull { !dto.cardLastFour.isNullOrBlank() && it.cardLastFour == dto.cardLastFour }
            ?: accounts.firstOrNull { it.name.contains("cartera", ignoreCase = true) || it.name.contains("efectivo", ignoreCase = true) }
            ?: accounts.firstOrNull { it.currency == dto.currency }
            ?: accounts.firstOrNull()

        // Encontrar categoría sugerida
        val matchedCategory = categories.firstOrNull { it.id == dto.categoryId }
            ?: categories.firstOrNull { it.name.contains(dto.categoryId, ignoreCase = true) }
            ?: categories.firstOrNull()

        val parsedDate = try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dto.date)?.time ?: System.currentTimeMillis()
        } catch (e: Exception) {
            System.currentTimeMillis()
        }

        val targetCurrency = matchedAccount?.currency ?: "DOP"

        return TransactionDraft(
            merchant = dto.merchant.ifBlank { "Ingreso / Gasto" },
            amount = dto.amount,
            currency = targetCurrency,
            type = if (dto.type.equals("INCOME", ignoreCase = true)) "INCOME" else "EXPENSE",
            dateEpoch = parsedDate,
            categoryId = matchedCategory?.id ?: "",
            accountId = matchedAccount?.id ?: "",
            note = dto.note ?: dto.merchant,
            confidence = dto.confidence
        )
    }
}
