package com.bsolutions.wallet.presentation.ai

import com.bsolutions.wallet.core.common.WalletErrorMessages
import com.bsolutions.wallet.core.network.AiChatResponseDto
import com.bsolutions.wallet.core.network.ReceiptDraftDto
import com.bsolutions.wallet.data.repository.AiFinancialRepository
import com.bsolutions.wallet.data.repository.AuthUser
import com.bsolutions.wallet.domain.model.Account
import com.bsolutions.wallet.domain.model.Category
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tests de las guardas de sesión de las funciones IA (fix 600ffd1).
 *
 * Los endpoints de IA del backend exigen Sanctum: un dispositivo en Modo Local
 * sin token gastaría la petición y moriría en un 401 crudo. La guarda debe
 * cortar ANTES de abrir cámara/micrófono o de llamar a la red: cero llamadas
 * al API y un mensaje legible que guía al login.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AiSessionGuardTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val account = Account("account-1", "Efectivo", "CASH", 10_000L, "DOP")
    private val category = Category("food", "Alimentación", "restaurant", "#1B873F")

    private fun receiptFixture() = ReceiptDraftDto(
        merchant = "Supermercado Presidente",
        amount = 125_000L, // 1,250.00 en centavos (minor units)
        amountDecimal = 1_250.0,
        currency = "DOP",
        type = "EXPENSE",
        date = "2026-12-10",
        categoryId = "food",
        accountId = "account-1",
        cardLastFour = null,
        note = null,
        confidence = 0.9
    )

    private fun assistantViewModel(
        api: CountingAiApi,
        session: com.bsolutions.wallet.data.repository.WalletSessionStore
    ) = AiAssistantViewModel(
        AiFinancialRepository(api, session),
        FakeTransactionRepository(),
        FakeAccountRepository(account),
        FakeCategoryRepository(category)
    )

    private fun chatViewModel(
        api: CountingAiApi,
        session: com.bsolutions.wallet.data.repository.WalletSessionStore
    ) = AiChatViewModel(
        AiFinancialRepository(api, session),
        FakeAccountRepository(account),
        FakeCategoryRepository(category),
        FakeTransactionRepository()
    )

    // ---------- AiAssistantViewModel (escáner de recibos y dictado) ----------

    @Test
    fun `requireSessionForAi sin sesion bloquea y muestra la guia de cuenta`() = runTest {
        val api = CountingAiApi()
        val vm = assistantViewModel(api, FakeWalletSessionStore())
        advanceUntilIdle()

        assertFalse(vm.requireSessionForAi())
        // uiState es combine().stateIn(): el error se propaga al avanzar el dispatcher.
        advanceUntilIdle()
        assertEquals(WalletErrorMessages.noSessionMessage(), vm.uiState.value.error)
        assertEquals(0, api.scanReceiptCalls)
        assertEquals(0, api.parseTextCalls)
    }

    @Test
    fun `requireSessionForAi con sesion permite continuar`() = runTest {
        val api = CountingAiApi()
        val session = FakeWalletSessionStore().apply { save("token", AuthUser("1", "ada@example.com")) }
        val vm = assistantViewModel(api, session)
        advanceUntilIdle()

        assertTrue(vm.requireSessionForAi())
        advanceUntilIdle()
        assertNull(vm.uiState.value.error)
    }

    @Test
    fun `scanReceipt sin sesion no llama al API y muestra la guia`() = runTest {
        val api = CountingAiApi()
        val vm = assistantViewModel(api, FakeWalletSessionStore())
        advanceUntilIdle()

        vm.scanReceipt(byteArrayOf(1, 2, 3))
        advanceUntilIdle()

        assertEquals(0, api.scanReceiptCalls)
        assertEquals(WalletErrorMessages.noSessionMessage(), vm.uiState.value.error)
        assertFalse(vm.uiState.value.isProcessing)
        assertNull(vm.uiState.value.draft)
    }

    @Test
    fun `processSpokenText sin sesion no llama al API y muestra la guia`() = runTest {
        val api = CountingAiApi()
        val vm = assistantViewModel(api, FakeWalletSessionStore())
        advanceUntilIdle()

        vm.processSpokenText("gasté 50 en el super")
        advanceUntilIdle()

        assertEquals(0, api.parseTextCalls)
        assertEquals(WalletErrorMessages.noSessionMessage(), vm.uiState.value.error)
        assertFalse(vm.uiState.value.isProcessing)
    }

    @Test
    fun `scanReceipt con sesion escanea y arma borrador en minor units`() = runTest {
        val api = CountingAiApi().apply { receipt = receiptFixture() }
        val session = FakeWalletSessionStore().apply { save("token", AuthUser("1", "ada@example.com")) }
        val vm = assistantViewModel(api, session)
        advanceUntilIdle()

        vm.scanReceipt(byteArrayOf(1, 2, 3))
        advanceUntilIdle()

        assertEquals(1, api.scanReceiptCalls)
        val draft = vm.uiState.value.draft
        assertEquals("Supermercado Presidente", draft?.merchant)
        assertEquals(125_000L, draft?.amount) // minor units, nunca Double
        assertEquals("account-1", draft?.accountId)
        assertFalse(vm.uiState.value.isProcessing)
        assertNull(vm.uiState.value.error)
    }

    @Test
    fun `processSpokenText con sesion interpreta el dictado`() = runTest {
        val api = CountingAiApi().apply { receipt = receiptFixture() }
        val session = FakeWalletSessionStore().apply { save("token", AuthUser("1", "ada@example.com")) }
        val vm = assistantViewModel(api, session)
        advanceUntilIdle()

        vm.processSpokenText("gasté 50 en el super")
        advanceUntilIdle()

        assertEquals(1, api.parseTextCalls)
        assertEquals("Supermercado Presidente", vm.uiState.value.draft?.merchant)
        assertNull(vm.uiState.value.error)
    }

    // ---------- AiChatViewModel (chat y micrófono) ----------

    @Test
    fun `sendMessage sin sesion responde con la guia y no llama al chat`() = runTest {
        val api = CountingAiApi()
        val vm = chatViewModel(api, FakeWalletSessionStore())
        advanceUntilIdle()
        val initialCount = vm.messages.value.size

        vm.sendMessage("¿Cuánto gasté este mes?")
        advanceUntilIdle()

        assertEquals(0, api.chatCalls)
        val last = vm.messages.value.last()
        assertFalse(last.isUser)
        assertTrue(last.content.contains(WalletErrorMessages.noSessionMessage()))
        // Solo el aviso: el mensaje del usuario no se agrega sin sesión.
        assertEquals(initialCount + 1, vm.messages.value.size)
    }

    @Test
    fun `sendMessage con sesion llama al chat y agrega la respuesta`() = runTest {
        val api = CountingAiApi().apply {
            chatReply = AiChatResponseDto(replyMarkdown = "Este mes gastaste 1,250.00 DOP")
        }
        val session = FakeWalletSessionStore().apply { save("token", AuthUser("1", "ada@example.com")) }
        val vm = chatViewModel(api, session)
        advanceUntilIdle()

        vm.sendMessage("¿Cuánto gasté este mes?")
        advanceUntilIdle()

        assertEquals(1, api.chatCalls)
        assertEquals("user", api.lastChatMessages.last().role)
        assertEquals("¿Cuánto gasté este mes?", api.lastChatMessages.last().content)
        assertEquals("Este mes gastaste 1,250.00 DOP", vm.messages.value.last().content)
        assertFalse(vm.isLoading.value)
    }

    @Test
    fun `requireSessionForVoice sin sesion no abre el reconocedor`() = runTest {
        val api = CountingAiApi()
        val vm = chatViewModel(api, FakeWalletSessionStore())
        advanceUntilIdle()
        val initialCount = vm.messages.value.size

        assertFalse(vm.requireSessionForVoice())
        assertEquals(initialCount + 1, vm.messages.value.size)
        assertTrue(vm.messages.value.last().content.contains(WalletErrorMessages.noSessionMessage()))
    }

    @Test
    fun `requireSessionForVoice con sesion permite hablar`() = runTest {
        val api = CountingAiApi()
        val session = FakeWalletSessionStore().apply { save("token", AuthUser("1", "ada@example.com")) }
        val vm = chatViewModel(api, session)
        advanceUntilIdle()
        val initialCount = vm.messages.value.size

        assertTrue(vm.requireSessionForVoice())
        // Sin aviso: el micrófono puede abrirse.
        assertEquals(initialCount, vm.messages.value.size)
    }
}