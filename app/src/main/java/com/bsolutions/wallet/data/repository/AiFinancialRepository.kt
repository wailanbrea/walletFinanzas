package com.bsolutions.wallet.data.repository

import com.bsolutions.wallet.core.network.ParseTextRequest
import com.bsolutions.wallet.core.network.ReceiptDraftDto
import com.bsolutions.wallet.core.network.WalletApi
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AiFinancialRepository @Inject constructor(
    private val api: WalletApi,
    private val session: WalletSessionStore
) {
    /**
     * Los endpoints de IA del backend (receipt-scan, parse-text, chat) exigen
     * Sanctum (`wallet-abilities`). Sin token local la llamada siempre moriría
     * en un 401, así que la UI usa esto para mostrar el mensaje de "necesitas
     * iniciar sesión" sin gastar la petición.
     */
    fun hasSession(): Boolean = !session.token.isNullOrBlank()

    suspend fun scanReceipt(imageBytes: ByteArray, mimeType: String = "image/jpeg"): Result<ReceiptDraftDto> {
        return try {
            val requestFile = imageBytes.toRequestBody(mimeType.toMediaTypeOrNull())
            val body = MultipartBody.Part.createFormData("image", "receipt.jpg", requestFile)
            val response = api.scanReceipt(body)
            Result.success(response.data)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun parseNaturalText(text: String): Result<ReceiptDraftDto> {
        return try {
            val response = api.parseNaturalText(ParseTextRequest(text = text))
            Result.success(response.data)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun chat(messages: List<com.bsolutions.wallet.core.network.AiChatMessageDto>): Result<com.bsolutions.wallet.core.network.AiChatResponseDto> {
        return try {
            val response = api.chat(com.bsolutions.wallet.core.network.AiChatRequest(messages = messages))
            Result.success(response.data)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
