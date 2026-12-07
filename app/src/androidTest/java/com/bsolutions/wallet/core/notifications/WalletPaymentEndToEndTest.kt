package com.bsolutions.wallet.core.notifications

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bsolutions.wallet.core.database.WalletDatabase
import com.bsolutions.wallet.core.database.WalletOwnerScope
import com.bsolutions.wallet.data.local.entity.WALLET_GUEST_OWNER_ID
import com.bsolutions.wallet.data.repository.AuthUser
import com.bsolutions.wallet.data.repository.BankNotificationRepository
import com.bsolutions.wallet.data.repository.DetectedMovementRepository
import com.bsolutions.wallet.data.repository.NotificationCaptureOutcome
import com.bsolutions.wallet.data.repository.WalletSessionStore
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WalletPaymentEndToEndTest {

    private lateinit var database: WalletDatabase
    private lateinit var ownerScope: WalletOwnerScope
    private lateinit var repository: BankNotificationRepository
    private lateinit var movementRepository: DetectedMovementRepository

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            WalletDatabase::class.java
        ).allowMainThreadQueries().build()

        ownerScope = WalletOwnerScope(TestSessionStore())
        movementRepository = DetectedMovementRepository(
            database.detectedMovementDao(),
            database.transactionDao()
        )
        repository = BankNotificationRepository(
            dao = database.rawBankNoticeDao(),
            ownerScope = ownerScope,
            gson = Gson(),
            installedAppsDetector = InstalledNotificationAppsDetector { true },
            detectedMovementRepository = movementRepository
        )
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun google_wallet_payment_generates_detected_movement_with_correct_minor_units_and_merchant() = runBlocking {
        repository.setSourceEnabled(NfcWalletApps.GOOGLE_WALLET, true)

        val capture = NotificationCaptureData(
            packageName = NfcWalletApps.GOOGLE_WALLET,
            appLabel = "Billetera de Google",
            notificationKey = "gw-1",
            title = "Supermercados Nacional",
            text = "RD$1,234.56 con Visa •••• 4821",
            bigText = "",
            postTime = 1_700_000_000_000L
        )

        val outcome = repository.processNotification(capture)
        assertEquals(NotificationCaptureOutcome.CAPTURED, outcome)

        val pending = movementRepository.getPendingMovements(WALLET_GUEST_OWNER_ID).first()
        assertEquals(1, pending.size)
        val movement = pending.first()
        assertEquals("Supermercados Nacional", movement.merchant)
        assertEquals(123_456L, movement.amountMinor)
        assertEquals("DOP", movement.currency)
        assertEquals("4821", movement.last4Digits)
        assertEquals("Google Wallet · NFC", movement.senderOrApp)
    }

    @Test
    fun google_wallet_non_payment_notification_is_ignored_without_movement() = runBlocking {
        repository.setSourceEnabled(NfcWalletApps.GOOGLE_WALLET, true)

        val nonPaymentCapture = NotificationCaptureData(
            packageName = NfcWalletApps.GOOGLE_WALLET,
            appLabel = "Billetera de Google",
            notificationKey = "gw-card-added",
            title = "Tarjeta agregada",
            text = "Visa •••• 4821 está lista para pagar",
            bigText = "",
            postTime = 1_700_000_000_000L
        )

        val outcome = repository.processNotification(nonPaymentCapture)
        assertEquals(NotificationCaptureOutcome.IGNORED_NOT_A_PAYMENT, outcome)

        val pending = movementRepository.getPendingMovements(WALLET_GUEST_OWNER_ID).first()
        assertTrue(pending.isEmpty())
    }

    @Test
    fun google_wallet_pending_amount_is_captured_as_movement_with_null_amountMinor() = runBlocking {
        repository.setSourceEnabled(NfcWalletApps.GOOGLE_WALLET, true)

        val capture = NotificationCaptureData(
            packageName = NfcWalletApps.GOOGLE_WALLET,
            appLabel = "Billetera de Google",
            notificationKey = "gw-pending",
            title = "Farmacia Carol",
            text = "Visa •••• 4821",
            bigText = "",
            postTime = 1_700_000_000_000L
        )

        val outcome = repository.processNotification(capture)
        assertEquals(NotificationCaptureOutcome.CAPTURED, outcome)

        val pending = movementRepository.getPendingMovements(WALLET_GUEST_OWNER_ID).first()
        assertEquals(1, pending.size)
        val movement = pending.first()
        assertEquals("Farmacia Carol", movement.merchant)
        assertNull(movement.amountMinor)
        assertEquals("DOP", movement.currency)
        assertEquals("4821", movement.last4Digits)
    }

    @Test
    fun google_play_services_inherits_google_wallet_authorization_and_captures() = runBlocking {
        // Habilitamos Google Wallet (el paquete principal)
        repository.setSourceEnabled(NfcWalletApps.GOOGLE_WALLET, true)

        // Llega notificación desde Google Play Services
        val capture = NotificationCaptureData(
            packageName = NfcWalletApps.GOOGLE_PLAY_SERVICES,
            appLabel = "Google Play Services",
            notificationKey = "gms-1",
            title = "La Sirena",
            text = "RD$2,100.00 con Visa •••• 4821",
            bigText = "",
            postTime = 1_700_000_000_000L
        )

        val outcome = repository.processNotification(capture)
        assertEquals(NotificationCaptureOutcome.CAPTURED, outcome)

        val pending = movementRepository.getPendingMovements(WALLET_GUEST_OWNER_ID).first()
        assertEquals(1, pending.size)
        val movement = pending.first()
        assertEquals("La Sirena", movement.merchant)
        assertEquals(210_000L, movement.amountMinor)
        assertEquals("Google Wallet · NFC", movement.senderOrApp)
    }

    @Test
    fun google_play_services_without_card_is_ignored() = runBlocking {
        repository.setSourceEnabled(NfcWalletApps.GOOGLE_WALLET, true)

        val capture = NotificationCaptureData(
            packageName = NfcWalletApps.GOOGLE_PLAY_SERVICES,
            appLabel = "Google Play Services",
            notificationKey = "gms-store",
            title = "Google Play",
            text = "Compra de RD$99.00 en Play Store",
            bigText = "",
            postTime = 1_700_000_000_000L
        )

        val outcome = repository.processNotification(capture)
        assertEquals(NotificationCaptureOutcome.IGNORED_NOT_A_PAYMENT, outcome)

        val pending = movementRepository.getPendingMovements(WALLET_GUEST_OWNER_ID).first()
        assertTrue(pending.isEmpty())
    }

    @Test
    fun samsung_wallet_payment_generates_detected_movement() = runBlocking {
        repository.setSourceEnabled(NfcWalletApps.SAMSUNG_WALLET, true)

        val capture = NotificationCaptureData(
            packageName = NfcWalletApps.SAMSUNG_WALLET,
            appLabel = "Samsung Wallet",
            notificationKey = "spay-1",
            title = "Samsung Wallet",
            text = "Pagaste RD$500.00 en Farmacia Carol con tu tarjeta ****7788",
            bigText = "",
            postTime = 1_700_000_000_000L
        )

        val outcome = repository.processNotification(capture)
        assertEquals(NotificationCaptureOutcome.CAPTURED, outcome)

        val pending = movementRepository.getPendingMovements(WALLET_GUEST_OWNER_ID).first()
        assertEquals(1, pending.size)
        val movement = pending.first()
        assertEquals("Farmacia Carol", movement.merchant)
        assertEquals(50_000L, movement.amountMinor)
        assertEquals("7788", movement.last4Digits)
        assertEquals("Samsung Wallet · NFC", movement.senderOrApp)
    }

    @Test
    fun duplicate_wallet_notification_is_rejected_without_duplicate_movement() = runBlocking {
        repository.setSourceEnabled(NfcWalletApps.GOOGLE_WALLET, true)

        val capture = NotificationCaptureData(
            packageName = NfcWalletApps.GOOGLE_WALLET,
            appLabel = "Billetera de Google",
            notificationKey = "gw-dup",
            title = "Jumbo",
            text = "RD$350.00 con Visa •••• 1122",
            bigText = "",
            postTime = 1_700_000_000_000L
        )

        val firstOutcome = repository.processNotification(capture)
        assertEquals(NotificationCaptureOutcome.CAPTURED, firstOutcome)

        val secondOutcome = repository.processNotification(capture)
        assertEquals(NotificationCaptureOutcome.DUPLICATE, secondOutcome)

        val pending = movementRepository.getPendingMovements(WALLET_GUEST_OWNER_ID).first()
        assertEquals(1, pending.size)
    }
}

private class TestSessionStore : WalletSessionStore {
    override val token: String? = null
    override val user: AuthUser? = null
    override val rememberSession: Boolean = true
    override val userFlow: StateFlow<AuthUser?> = MutableStateFlow(null)
    override fun save(token: String, user: AuthUser, rememberSession: Boolean) = Unit
    override fun clear() = Unit
}
