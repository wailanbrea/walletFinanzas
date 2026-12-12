package com.bsolutions.wallet.core.common

import retrofit2.HttpException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Convierte errores de red/IA en mensajes legibles para el usuario.
 *
 * Antes los ViewModels mostraban `ex.message` directo, lo que expone códigos crudos
 * como "HTTP 401" cuando el backend rechaza una petición desde un dispositivo sin
 * sesión (Modo Local) o con un token vencido. Este mapper es puro y testeable.
 */
object WalletErrorMessages {

    /**
     * Mensaje para funciones que exigen cuenta (escáner de recibos, dictado, chat IA):
     * el dispositivo está en Modo Local y nunca ha iniciado sesión.
     */
    fun noSessionMessage(): String =
        "Para usar la inteligencia artificial necesitas una cuenta. " +
            "Abre el menú y toca \"Modo Local\" para iniciar sesión."

    /**
     * Mapea un error real de una llamada al servicio de IA.
     *
     * @param hadSession si el dispositivo tenía token al momento de la llamada. Un 401
     *   con token significa sesión vencida; sin token, falta iniciar sesión.
     */
    fun aiService(error: Throwable, hadSession: Boolean): String = when (error) {
        is HttpException -> when (val code = error.code()) {
            401, 403 -> if (hadSession) {
                "Tu sesión expiró. Vuelve a iniciar sesión para usar la inteligencia artificial."
            } else {
                noSessionMessage()
            }
            429 -> "La inteligencia artificial está ocupada en este momento. Espera unos segundos e inténtalo de nuevo."
            in 500..599 -> "El servicio de inteligencia artificial no está disponible. Intenta más tarde."
            else -> "No pudimos completar la solicitud (código $code). Inténtalo de nuevo."
        }
        is UnknownHostException, is ConnectException ->
            "No hay conexión a internet. Revisa tu red e inténtalo de nuevo."
        is SocketTimeoutException ->
            "La respuesta tardó demasiado. Revisa tu conexión e inténtalo de nuevo."
        is IOException ->
            "Se perdió la conexión durante el proceso. Inténtalo de nuevo."
        else ->
            "Algo salió mal al contactar a la inteligencia artificial. Inténtalo de nuevo en unos minutos."
    }

    /**
     * Guardados locales (Room/SQLCipher) sin red de por medio: nunca filtrar el
     * mensaje técnico crudo al usuario.
     */
    fun localSave(): String =
        "No pudimos guardar el movimiento. Tus datos siguen a salvo; inténtalo de nuevo."
}
