package com.simcity.agent.runtime

import com.simcity.agent.protocol.HealthResponse
import com.simcity.agent.protocol.ProtocolJson
import com.simcity.agent.protocol.TickMeta
import com.simcity.agent.protocol.TickResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class TickCallResult {
    data class Success(val response: TickResponse) : TickCallResult()
    data class AuthError(val httpCode: Int, val message: String) : TickCallResult()
    data class RetryableError(val httpCode: Int?, val message: String) : TickCallResult()
    data class ClientError(val httpCode: Int, val message: String) : TickCallResult()
}

/**
 * Stateless HTTP/1.1 + multipart/form-data client for Protocol v1 (SPEC Section 4.1 & 4.5).
 *
 * All network I/O is dispatched strictly on Dispatchers.IO.
 * Timeouts match SPEC Section 4.5: connect 10s, write 15s, read 20s.
 */
class ApiClient(
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
) {

    suspend fun postTick(
        baseUrl: String,
        apiToken: String,
        meta: TickMeta,
        frameWebp: ByteArray? = null,
    ): TickCallResult = withContext(Dispatchers.IO) {
        val url = buildEndpointUrl(baseUrl, "/v1/agent/tick")
            ?: return@withContext TickCallResult.ClientError(
                httpCode = 0,
                message = "Invalid server URL: $baseUrl",
            )

        val metaJson = ProtocolJson.encodeToString(TickMeta.serializer(), meta)
        val multipartBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("meta", null, metaJson.toRequestBody(MEDIA_TYPE_JSON))

        if (frameWebp != null && frameWebp.isNotEmpty()) {
            multipartBuilder.addFormDataPart(
                "frame",
                "frame.webp",
                frameWebp.toRequestBody(MEDIA_TYPE_WEBP),
            )
        }

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${apiToken.trim()}")
            .header("Accept", "application/json")
            .post(multipartBuilder.build())
            .build()

        executeTickRequest(request)
    }

    suspend fun checkHealth(baseUrl: String): Result<HealthResponse> = withContext(Dispatchers.IO) {
        val url = buildEndpointUrl(baseUrl, "/health")
            ?: return@withContext Result.failure(IllegalArgumentException("Invalid server URL"))
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()

        runCatching {
            httpClient.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}: $bodyStr")
                }
                ProtocolJson.decodeFromString(HealthResponse.serializer(), bodyStr)
            }
        }
    }

    private fun executeTickRequest(request: Request): TickCallResult {
        return try {
            httpClient.newCall(request).execute().use { response ->
                val code = response.code
                val bodyStr = response.body?.string().orEmpty()
                when {
                    code == 401 || code == 403 -> {
                        TickCallResult.AuthError(
                            httpCode = code,
                            message = bodyStr.ifBlank { "HTTP $code authentication failure" },
                        )
                    }
                    code in 200..299 -> {
                        try {
                            val parsed = ProtocolJson.decodeFromString(
                                TickResponse.serializer(),
                                bodyStr,
                            )
                            TickCallResult.Success(parsed)
                        } catch (t: Throwable) {
                            TickCallResult.ClientError(
                                httpCode = code,
                                message = "Failed to decode TickResponse: ${t.message}",
                            )
                        }
                    }
                    code >= 500 || code == 429 || code == 408 -> {
                        TickCallResult.RetryableError(
                            httpCode = code,
                            message = bodyStr.ifBlank { "HTTP $code server error" },
                        )
                    }
                    else -> {
                        TickCallResult.ClientError(
                            httpCode = code,
                            message = bodyStr.ifBlank { "HTTP $code client error" },
                        )
                    }
                }
            }
        } catch (ioe: IOException) {
            TickCallResult.RetryableError(
                httpCode = null,
                message = "${ioe.javaClass.simpleName}: ${ioe.message}",
            )
        } catch (t: Throwable) {
            TickCallResult.RetryableError(
                httpCode = null,
                message = "${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_SEC = 10L
        const val WRITE_TIMEOUT_SEC = 15L
        const val READ_TIMEOUT_SEC = 20L

        private val MEDIA_TYPE_JSON = "application/json; charset=utf-8".toMediaType()
        private val MEDIA_TYPE_WEBP = "image/webp".toMediaType()

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        fun buildEndpointUrl(baseUrl: String, path: String): String? {
            val trimmed = baseUrl.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                return null
            }
            val normalizedPath = if (path.startsWith("/")) path else "/$path"
            return "$trimmed$normalizedPath"
        }
    }
}
