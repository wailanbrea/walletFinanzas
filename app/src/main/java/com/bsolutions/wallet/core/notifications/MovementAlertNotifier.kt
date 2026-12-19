package com.bsolutions.wallet.core.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.bsolutions.wallet.MainActivity
import com.bsolutions.wallet.R
import com.bsolutions.wallet.core.common.MoneyFormat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Envía notificaciones locales en el dispositivo cuando WalletFinanzas detecta
 * o registra automáticamente un movimiento desde correos o notificaciones bancarias.
 */
@Singleton
class MovementAlertNotifier @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun notifyRecorded(
        id: String,
        merchant: String,
        amountMinor: Long,
        currency: String,
        isIncome: Boolean,
        accountName: String? = null,
        categoryName: String? = null
    ) {
        val dedupeKey = "rec_$id"
        if (!shouldNotify(dedupeKey)) return

        val sign = if (isIncome) "+" else "-"
        val formattedAmount = "$sign${MoneyFormat.format(kotlin.math.abs(amountMinor), currency.uppercase(Locale.ROOT))}"
        val cleanMerchant = merchant.trim().ifBlank { "Movimiento" }
        val title = if (isIncome) "Ingreso registrado · $cleanMerchant" else "Pago registrado · $cleanMerchant"
        val details = listOfNotNull(
            formattedAmount,
            accountName?.takeIf { it.isNotBlank() },
            categoryName?.takeIf { it.isNotBlank() }
        ).joinToString(" · ")

        showNotification(
            notificationId = dedupeKey.hashCode(),
            title = title,
            body = details
        )
    }

    fun notifyDetected(
        id: String,
        merchant: String,
        amountMinor: Long,
        currency: String,
        isIncome: Boolean,
        sourceLabel: String
    ) {
        val dedupeKey = "det_$id"
        if (!shouldNotify(dedupeKey)) return

        val sign = if (isIncome) "+" else "-"
        val formattedAmount = "$sign${MoneyFormat.format(kotlin.math.abs(amountMinor), currency.uppercase(Locale.ROOT))}"
        val cleanMerchant = merchant.trim().ifBlank { sourceLabel }
        val title = "Movimiento detectado · $cleanMerchant"
        val body = "$formattedAmount · $sourceLabel · Toca para revisar"

        showNotification(
            notificationId = dedupeKey.hashCode(),
            title = title,
            body = body
        )
    }

    private fun shouldNotify(dedupeKey: String): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (prefs.getBoolean(dedupeKey, false)) {
            return false
        }
        prefs.edit().putBoolean(dedupeKey, true).apply()
        return true
    }

    private fun showNotification(notificationId: Int, title: String, body: String) {
        runCatching {
            ensureChannel()
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                notificationId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Movimientos detectados y registrados",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Avisos en tiempo real cuando WalletFinanzas lee y registra pagos o ingresos desde correos y bancos."
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private companion object {
        const val CHANNEL_ID = "wallet_movement_alerts"
        const val PREFS_NAME = "wallet_movement_alert_dedupe"
    }
}
