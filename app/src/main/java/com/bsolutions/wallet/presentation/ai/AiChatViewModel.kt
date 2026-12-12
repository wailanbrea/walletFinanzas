package com.bsolutions.wallet.presentation.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bsolutions.wallet.core.common.WalletErrorMessages
import com.bsolutions.wallet.core.network.AiChatMessageDto
import com.bsolutions.wallet.core.network.ReceiptDraftDto
import com.bsolutions.wallet.data.repository.AiFinancialRepository
import com.bsolutions.wallet.domain.model.Account
import com.bsolutions.wallet.domain.model.Category
import com.bsolutions.wallet.domain.model.Transaction
import com.bsolutions.wallet.domain.repository.AccountRepository
import com.bsolutions.wallet.domain.repository.CategoryRepository
import com.bsolutions.wallet.domain.repository.TransactionRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.inject.Inject

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val isUser: Boolean,
    val content: String,
    val timestamp: Long = System.currentTimeMillis(),
    val actionDrafts: List<ReceiptDraftDto> = emptyList(),
    val executedDrafts: Set<String> = emptySet()
)

/**
 * Nombre del mes en español ("diciembre"). El asistente lo tenía hardcodeado a
 * "agosto", así que en cualquier otro mes el saludo y las sugerencias mentían.
 */
internal fun currentMonthNameEs(): String =
    java.time.Month.from(java.time.LocalDate.now())
        .getDisplayName(java.time.format.TextStyle.FULL, Locale("es", "DO"))

@HiltViewModel
class AiChatViewModel @Inject constructor(
    private val aiRepository: AiFinancialRepository,
    private val accountRepository: AccountRepository,
    private val categoryRepository: CategoryRepository,
    private val transactionRepository: TransactionRepository
) : ViewModel() {

    val accounts: StateFlow<List<Account>> = accountRepository.getAccounts()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val categories: StateFlow<List<Category>> = categoryRepository.getCategories()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _messages = MutableStateFlow<List<ChatMessage>>(
        listOf(
            ChatMessage(
                isUser = false,
                content = "¡Hola! Soy tu Asistente Financiero con Gemini. Puedo ayudarte con:\n\n• 📊 Tablas y resúmenes de tus gastos de ${currentMonthNameEs()}\n• 💳 Balances de tus cuentas y tarjetas de crédito\n• 📝 Registrar gastos o ingresos en tus cuentas por chat o voz\n• 🔍 Detección de gastos duplicados o sin categoría\n\n¿Qué deseas consultar o registrar?"
            )
        )
    )
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    /**
     * Guarda previa del micrófono: sin sesión no se abre el reconocedor de voz,
     * se responde dentro del chat igual que lo haría sendMessage. Evita que el
     * usuario hable su consulta para descubrir recién después que falta login.
     */
    fun requireSessionForVoice(): Boolean {
        if (aiRepository.hasSession()) return true
        _messages.value = _messages.value + ChatMessage(
            isUser = false,
            content = "⚠️ ${WalletErrorMessages.noSessionMessage()}"
        )
        return false
    }

    fun sendMessage(userText: String) {
        val trimmed = userText.trim()
        if (trimmed.isEmpty() || _isLoading.value) return

        if (!aiRepository.hasSession()) {
            _messages.value = _messages.value + ChatMessage(
                isUser = false,
                content = "⚠️ ${WalletErrorMessages.noSessionMessage()}"
            )
            return
        }

        val userMessage = ChatMessage(isUser = true, content = trimmed)
        _messages.value = _messages.value + userMessage
        _isLoading.value = true

        viewModelScope.launch {
            try {
                val apiMessages = _messages.value
                    .filter { it.content.isNotBlank() }
                    .takeLast(10)
                    .map {
                        AiChatMessageDto(
                            role = if (it.isUser) "user" else "assistant",
                            content = it.content
                        )
                    }

                val result = aiRepository.chat(apiMessages)
                result.onSuccess { response ->
                    val botMessage = ChatMessage(
                        isUser = false,
                        content = response.replyMarkdown,
                        actionDrafts = response.actionDrafts
                    )
                    _messages.value = _messages.value + botMessage
                }.onFailure { err ->
                    _messages.value = _messages.value + ChatMessage(
                        isUser = false,
                        content = "⚠️ Disculpa, hubo un inconveniente al consultar a la IA: ${WalletErrorMessages.aiService(err, hadSession = true)}"
                    )
                }
            } catch (e: Exception) {
                _messages.value = _messages.value + ChatMessage(
                    isUser = false,
                    content = "⚠️ ${WalletErrorMessages.aiService(e, hadSession = true)}"
                )
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun confirmDraft(messageId: String, draft: ReceiptDraftDto) {
        viewModelScope.launch {
            try {
                val accountList = accounts.value.ifEmpty { accountRepository.getAccounts().first() }
                val categoryList = categories.value.ifEmpty { categoryRepository.getCategories().first() }

                val targetAccount = (if (!draft.accountId.isNullOrBlank()) {
                    accountList.find { it.id == draft.accountId }
                } else null)
                    ?: accountList.find { it.name.contains("cartera", ignoreCase = true) || it.name.contains("efectivo", ignoreCase = true) }
                    ?: accountList.firstOrNull()

                if (targetAccount == null) {
                    _statusMessage.value = "Crea una cuenta bancaria antes de guardar."
                    return@launch
                }

                val targetCategory = categoryList.find {
                    it.id == draft.categoryId || it.name.equals(draft.categoryId, ignoreCase = true)
                } ?: categoryList.firstOrNull()

                val parsedDate = try {
                    SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(draft.date)?.time ?: System.currentTimeMillis()
                } catch (e: Exception) {
                    System.currentTimeMillis()
                }

                val targetCategoryId = targetCategory?.id
                    ?: categoryList.firstOrNull()?.id
                    ?: ""

                val transaction = Transaction(
                    id = UUID.randomUUID().toString(),
                    accountId = targetAccount.id,
                    amount = draft.amount,
                    type = if (draft.type.equals("INCOME", ignoreCase = true)) "INCOME" else "EXPENSE",
                    categoryId = targetCategoryId,
                    date = parsedDate,
                    note = (draft.note ?: draft.merchant).ifBlank { "Movimiento por Asistente IA" },
                    currency = targetAccount.currency
                )

                transactionRepository.addTransactionWithBalance(transaction)

                // Mark draft as executed in the message
                val draftKey = draft.merchant + draft.amountDecimal
                _messages.value = _messages.value.map { msg ->
                    if (msg.id == messageId) {
                        msg.copy(executedDrafts = msg.executedDrafts + draftKey)
                    } else {
                        msg
                    }
                }

                _statusMessage.value = "✓ Transacción guardada en ${targetAccount.name}"
            } catch (e: Exception) {
                // Guardado local (Room): no se filtra el mensaje técnico crudo al usuario.
                _statusMessage.value = WalletErrorMessages.localSave()
            }
        }
    }

    fun clearStatus() {
        _statusMessage.value = null
    }
}