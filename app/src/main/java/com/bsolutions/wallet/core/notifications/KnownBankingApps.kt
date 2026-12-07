package com.bsolutions.wallet.core.notifications

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

data class KnownNotificationApp(
    val packageName: String,
    val displayName: String
)

/**
 * Lista cerrada de apps financieras y de correo que pueden producir movimientos.
 * Una coincidencia solo crea una sugerencia desactivada; nunca autoriza la captura.
 */
object KnownNotificationApps {
    val supported: List<KnownNotificationApp> = listOf(
        KnownNotificationApp("com.banreservas.tubancoappmobile", "Banreservas"),
        KnownNotificationApp("com.qik.android.app", "Qik Banco Digital"),
        KnownNotificationApp("com.popular.app.android", "Banco Popular"),
        KnownNotificationApp("com.artech.infocorp_bhd.bhd", "Móvil Banking BHD"),
        KnownNotificationApp("com.sii.bdi", "BDI App"),
        KnownNotificationApp("com.popular.joven", "gnial — Banco Popular"),
        KnownNotificationApp("com.popular.pinkapp", "Toke — Banco Popular"),
        KnownNotificationApp(NfcWalletApps.GOOGLE_WALLET, "Google Wallet (pagos NFC)"),
        KnownNotificationApp(NfcWalletApps.SAMSUNG_WALLET, "Samsung Wallet (pagos NFC)"),
        KnownNotificationApp("com.paypal.android.p2pmobile", "PayPal"),
        KnownNotificationApp("com.google.android.gm", "Gmail"),
        KnownNotificationApp("com.microsoft.office.outlook", "Microsoft Outlook / Hotmail"),
        KnownNotificationApp("com.yahoo.mobile.client.android.mail", "Yahoo Mail"),
        KnownNotificationApp("com.samsung.android.email.provider", "Samsung Email"),
        KnownNotificationApp("me.proton.android.mail", "Proton Mail"),
        KnownNotificationApp("com.fsck.k9", "K-9 Mail")
    )

    init {
        check(supported.map(KnownNotificationApp::packageName).distinct().size == supported.size) {
            "El catálogo de fuentes de notificación contiene paquetes duplicados."
        }
    }
}

@Singleton
class InstalledNotificationAppsDetector internal constructor(
    private val isPackageInstalled: (String) -> Boolean
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        isPackageInstalled = { packageName -> context.isPackageInstalled(packageName) }
    )

    fun detect(): List<KnownNotificationApp> =
        KnownNotificationApps.supported.filter { isPackageInstalled(it.packageName) }
}

private fun Context.isPackageInstalled(packageName: String): Boolean = try {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getApplicationInfo(
            packageName,
            PackageManager.ApplicationInfoFlags.of(0L)
        )
    } else {
        @Suppress("DEPRECATION")
        packageManager.getApplicationInfo(packageName, 0)
    }
    true
} catch (_: PackageManager.NameNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
