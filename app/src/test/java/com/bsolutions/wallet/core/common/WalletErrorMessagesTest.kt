package com.bsolutions.wallet.core.common

import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * El escáner de recibos mostraba "No se pudo leer el recibo: HTTP 401" cuando el
 * dispositivo está en Modo Local, porque los endpoints de IA del backend exigen
 * Sanctum y el ViewModel imprimía `ex.message` crudo. Estos tests fijan el
 * contrato del mapper.
 */
class WalletErrorMessagesTest {

    private fun httpError(code: Int): HttpException =
        HttpException(Response.error<Any>(code, "".toResponseBody(null)))

    @Test
    fun `401 sin sesion pide iniciar sesión en lugar de mostrar el código`() {
        val message = WalletErrorMessages.aiService(httpError(401), hadSession = false)

        assertFalse("no debe filtrar el código HTTP", message.contains("401"))
        assertTrue(message.contains("Modo Local"))
        assertTrue(message.contains("cuenta"))
        assertEquals(WalletErrorMessages.noSessionMessage(), message)
    }

    @Test
    fun `401 con sesion explica que la sesión expiró`() {
        val message = WalletErrorMessages.aiService(httpError(401), hadSession = true)

        assertFalse(message.contains("401"))
        assertTrue(message.contains("sesión expiró"))
    }

    @Test
    fun `403 se trata como problema de sesión o permisos`() {
        val withoutSession = WalletErrorMessages.aiService(httpError(403), hadSession = false)
        val withSession = WalletErrorMessages.aiService(httpError(403), hadSession = true)

        assertEquals(WalletErrorMessages.noSessionMessage(), withoutSession)
        assertTrue(withSession.contains("sesión expiró"))
    }

    @Test
    fun `429 pide esperar sin revelar códigos`() {
        val message = WalletErrorMessages.aiService(httpError(429), hadSession = true)

        assertFalse(message.contains("429"))
        assertTrue(message.contains("ocupada"))
    }

    @Test
    fun `errores 5xx dicen que el servicio no está disponible`() {
        listOf(500, 502, 503).forEach { code ->
            val message = WalletErrorMessages.aiService(httpError(code), hadSession = true)

            assertTrue(message.contains("no está disponible"))
            assertFalse(message.contains(code.toString()))
        }
    }

    @Test
    fun `otros códigos HTTP incluyen el código para soporte`() {
        val message = WalletErrorMessages.aiService(httpError(422), hadSession = true)

        assertTrue(message.contains("422"))
    }

    @Test
    fun `sin internet da un mensaje de red accionable`() {
        listOf(UnknownHostException("api.example.com"), ConnectException()).forEach { error ->
            val message = WalletErrorMessages.aiService(error, hadSession = true)

            assertTrue(message.contains("No hay conexión a internet"))
        }
    }

    @Test
    fun `timeout diferencia lentitud de caída de red`() {
        val message = WalletErrorMessages.aiService(SocketTimeoutException(), hadSession = true)

        assertTrue(message.contains("tardó demasiado"))
    }

    @Test
    fun `IOException genérica no se confunde con timeout`() {
        val message = WalletErrorMessages.aiService(IOException("stream cerrado"), hadSession = true)

        assertTrue(message.contains("Se perdió la conexión"))
        assertFalse(message.contains("tardó demasiado"))
    }

    @Test
    fun `errores inesperados nunca exponen el mensaje técnico`() {
        val message = WalletErrorMessages.aiService(
            IllegalStateException("java.lang.NullPointerException: attempt ..."),
            hadSession = true
        )

        assertTrue(message.contains("Algo salió mal"))
        assertFalse(message.contains("NullPointer"))
    }

    @Test
    fun `mensaje de guardado local no menciona red ni códigos`() {
        val message = WalletErrorMessages.localSave()

        assertTrue(message.contains("No pudimos guardar"))
        assertFalse(message.contains("HTTP"))
    }

    @Test
    fun `noSessionMessage es la misma guía que ve el usuario en el menú`() {
        val message = WalletErrorMessages.noSessionMessage()

        assertTrue(message.contains("Modo Local"))
        assertTrue(message.contains("iniciar sesión"))
    }
}
