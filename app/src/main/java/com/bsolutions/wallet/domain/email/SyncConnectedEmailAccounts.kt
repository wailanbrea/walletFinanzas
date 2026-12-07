package com.bsolutions.wallet.domain.email

import com.bsolutions.wallet.data.repository.EmailConnectionStatus
import com.bsolutions.wallet.data.repository.EmailConnectionsRepository
import com.bsolutions.wallet.data.repository.EmailSyncStillQueuedException
import javax.inject.Inject

/** Sincroniza, de forma aislada, todas las cuentas de correo conectadas. */
class SyncConnectedEmailAccounts @Inject constructor(
    private val repository: EmailConnectionsRepository
) {
    suspend operator fun invoke(): EmailSyncSweepResult {
        val providers = repository.getConnections()
            .filter { it.status == EmailConnectionStatus.CONNECTED }
            .map { it.provider }
            .distinct()

        var failed = 0
        var stillQueued = 0
        for (provider in providers) {
            val outcome = runCatching { repository.sync(provider) }
            if (outcome.isFailure) {
                failed++
                if (outcome.exceptionOrNull() is EmailSyncStillQueuedException) {
                    stillQueued++
                }
            }
        }

        return EmailSyncSweepResult(
            attempted = providers.size,
            failed = failed,
            stillQueued = stillQueued
        )
    }
}

data class EmailSyncSweepResult(
    val attempted: Int,
    val failed: Int,
    /** De los fallos, cuántos fueron "sigue en cola en el servidor" (no errores duros). */
    val stillQueued: Int = 0
)
