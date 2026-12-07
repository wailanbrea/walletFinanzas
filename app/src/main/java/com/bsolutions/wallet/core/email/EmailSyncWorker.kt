package com.bsolutions.wallet.core.email

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.bsolutions.wallet.data.repository.EmailSessionExpiredException
import com.bsolutions.wallet.data.repository.WalletSessionStore
import com.bsolutions.wallet.domain.email.SyncConnectedEmailAccounts
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class EmailSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val session: WalletSessionStore,
    private val syncConnectedEmailAccounts: SyncConnectedEmailAccounts,
    private val bankNotificationRepository: com.bsolutions.wallet.data.repository.BankNotificationRepository,
    private val autoBookMultiEvidence: com.bsolutions.wallet.domain.detectedmovements.AutoBookMultiEvidenceUseCase
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        if (session.token.isNullOrBlank()) return Result.success()

        return try {
            val sweep = syncConnectedEmailAccounts()
            runCatching { bankNotificationRepository.reconcileCapturedNotices() }
            // Registra los movimientos con múltiples evidencias: antes solo corría
            // en la pantalla de movimientos, así que un consumo con varias evidencias
            // quedaba esperando un toque del usuario.
            runCatching { autoBookMultiEvidence.execute() }
            // Si lo único que falló fue "sigue en cola en el servidor", NO se hace
            // retry(): el worker periódico ya vuelve a correr cada 15 minutos, que es
            // un backoff natural. retry() sobre un run atorado apilaba sweeps y
            // requests contra un backend que no estaba procesando la cola.
            when {
                sweep.failed == 0 -> Result.success()
                sweep.stillQueued == sweep.failed -> Result.success()
                else -> Result.retry()
            }
        } catch (_: EmailSessionExpiredException) {
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val WORK_NAME = "connected_email_sync"
        const val REPEAT_INTERVAL_MINUTES = 15L
    }
}
