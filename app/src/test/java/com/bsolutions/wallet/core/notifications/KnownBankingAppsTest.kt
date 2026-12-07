package com.bsolutions.wallet.core.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KnownBankingAppsTest {
    @Test
    fun `el catalogo contiene las apps financieras y de correo admitidas`() {
        assertEquals(
            linkedSetOf(
                "com.banreservas.tubancoappmobile",
                "com.qik.android.app",
                "com.popular.app.android",
                "com.artech.infocorp_bhd.bhd",
                "com.sii.bdi",
                "com.popular.joven",
                "com.popular.pinkapp",
                "com.google.android.apps.walletnfcrel",
                "com.samsung.android.spay",
                "com.paypal.android.p2pmobile",
                "com.google.android.gm",
                "com.microsoft.office.outlook",
                "com.yahoo.mobile.client.android.mail",
                "com.samsung.android.email.provider",
                "me.proton.android.mail",
                "com.fsck.k9"
            ),
            KnownNotificationApps.supported.mapTo(linkedSetOf(), KnownNotificationApp::packageName)
        )
    }

    @Test
    fun `el catalogo excluye la app de autenticacion BHD`() {
        assertFalse(
            KnownNotificationApps.supported.any { it.packageName == "com.bhdleon.tdcdigital" }
        )
    }

    @Test
    fun `el detector devuelve solo paquetes conocidos instalados`() {
        val installed = setOf(
            "com.qik.android.app",
            "com.popular.pinkapp",
            "com.google.android.gm",
            "com.microsoft.office.outlook",
            "app.desconocida"
        )

        val detected = InstalledNotificationAppsDetector(installed::contains).detect()

        assertEquals(
            listOf(
                "com.qik.android.app",
                "com.popular.pinkapp",
                "com.google.android.gm",
                "com.microsoft.office.outlook"
            ),
            detected.map(KnownNotificationApp::packageName)
        )
        assertTrue(detected.all { it.packageName in installed })
    }
}
