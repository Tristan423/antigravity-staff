package com.simcity.agent.runtime

import com.simcity.agent.protocol.HealthResponse
import com.simcity.agent.protocol.ProtocolJson
import com.simcity.agent.protocol.StatusResponse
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
    abstract val rttMs: Long

    data class Success(
        val response: TickResponse,
        val httpCode: Int = 200,
        override val rttMs: Long = 0L,
    ) : TickCallResult()

    data class AuthError(
        val httpCode: Int,
        val message: String,
        override val rttMs: Long = 0L,
    ) : TickCallResult()

    data class RetryableError(
        val httpCode: Int?,
        val message: String,
        override val rttMs: Long = 0L,
    ) : TickCallResult()

    data class ClientError(
        val httpCode: Int,
        val message: String,
        override val rttMs: Long = 0L,
    ) : TickCallResult()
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
                rttMs = 0L,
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
        when (val outcome = probeHealth(baseUrl)) {
            is HealthProbeOutcome.Reachable -> Result.success(outcome.response)
            is HealthProbeOutcome.HttpFailure -> {
                Result.failure(IOException("HTTP ${outcome.httpCode}: ${outcome.message}"))
            }
            is HealthProbeOutcome.NetworkFailure -> {
                Result.failure(IOException(outcome.message))
            }
        }
    }

    suspend fun probeHealth(baseUrl: String): HealthProbeOutcome = withContext(Dispatchers.IO) {
        val url = buildEndpointUrl(baseUrl, "/health")
            ?: return@withContext HealthProbeOutcome.NetworkFailure(
                message = "Invalid server URL",
                rttMs = 0L,
            )
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()

        val startedNs = System.nanoTime()
        try {
            httpClient.newCall(request).execute().use { response ->
                val rttMs = elapsedMillisSince(startedNs)
                val code = response.code
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext HealthProbeOutcome.HttpFailure(
                        httpCode = code,
                        message = bodyStr.ifBlank { "HTTP $code" },
                        rttMs = rttMs,
                    )
                }
                val parsed = ProtocolJson.decodeFromString(HealthResponse.serializer(), bodyStr)
                HealthProbeOutcome.Reachable(response = parsed, rttMs = rttMs)
            }
        } catch (t: Throwable) {
            HealthProbeOutcome.NetworkFailure(
                message = "${t.javaClass.simpleName}: ${t.message}",
                rttMs = elapsedMillisSince(startedNs),
            )
        }
    }

    suspend fun probeStatus(
        baseUrl: String,
        apiToken: String,
    ): StatusProbeOutcome = withContext(Dispatchers.IO) {
        val url = buildEndpointUrl(baseUrl, "/v1/status")
            ?: return@withContext StatusProbeOutcome.NetworkFailure(
                message = "Invalid server URL",
                rttMs = 0L,
            )
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${apiToken.trim()}")
            .header("Accept", "application/json")
            .get()
            .build()

        val startedNs = System.nanoTime()
        try {
            httpClient.newCall(request).execute().use { response ->
                val rttMs = elapsedMillisSince(startedNs)
                val code = response.code
                val bodyStr = response.body?.string().orEmpty()
                when {
                    code == 401 || code == 403 -> {
                        StatusProbeOutcome.AuthFailed(
                            httpCode = code,
                            message = bodyStr.ifBlank { "HTTP $code authentication failure" },
                            rttMs = rttMs,
                        )
                    }
                    code in 200..299 -> {
                        val parsed = ProtocolJson.decodeFromString(
                            StatusResponse.serializer(),
                            bodyStr,
                        )
                        StatusProbeOutcome.Ok(response = parsed, rttMs = rttMs)
                    }
                    else -> {
                        StatusProbeOutcome.HttpFailure(
                            httpCode = code,
                            message = bodyStr.ifBlank { "HTTP $code" },
                            rttMs = rttMs,
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            StatusProbeOutcome.NetworkFailure(
                message = "${t.javaClass.simpleName}: ${t.message}",
                rttMs = elapsedMillisSince(startedNs),
            )
        }
    }

    suspend fun runConnectionCheck(
        baseUrl: String,
        apiToken: String,
    ): ConnectionCheckReport = withContext(Dispatchers.IO) {
        ConnectionDiagnosticsRunner.runCheck(
            baseUrl = baseUrl,
            apiToken = apiToken,
            probeHealth = { url -> probeHealth(url) },
            probeStatus = { url, token -> probeStatus(url, token) },
        )
    }

    private fun executeTickRequest(request: Request): TickCallResult {
        val startedNs = System.nanoTime()
        return try {
            httpClient.newCall(request).execute().use { response ->
                val rttMs = elapsedMillisSince(startedNs)
                val code = response.code
                val bodyStr = response.body?.string().orEmpty()
                when {
                    code == 401 || code == 403 -> {
                        TickCallResult.AuthError(
                            httpCode = code,
                            message = bodyStr.ifBlank { "HTTP $code authentication failure" },
                            rttMs = rttMs,
                        )
                    }
                    code in 200..299 -> {
                        try {
                            val parsed = ProtocolJson.decodeFromString(
                                TickResponse.serializer(),
                                bodyStr,
                            )
                            TickCallResult.Success(
                                response = parsed,
                                httpCode = code,
                                rttMs = rttMs,
                            )
                        } catch (t: Throwable) {
                            TickCallResult.ClientError(
                                httpCode = code,
                                message = "Failed to decode TickResponse: ${t.message}",
                                rttMs = rttMs,
                            )
                        }
                    }
                    code >= 500 || code == 429 || code == 408 -> {
                        TickCallResult.RetryableError(
                            httpCode = code,
                            message = bodyStr.ifBlank { "HTTP $code server error" },
                            rttMs = rttMs,
                        )
                    }
                    else -> {
                        TickCallResult.ClientError(
                            httpCode = code,
                            message = bodyStr.ifBlank { "HTTP $code client error" },
                            rttMs = rttMs,
                        )
                    }
                }
            }
        } catch (ioe: IOException) {
            TickCallResult.RetryableError(
                httpCode = null,
                message = "${ioe.javaClass.simpleName}: ${ioe.message}",
                rttMs = elapsedMillisSince(startedNs),
            )
        } catch (t: Throwable) {
            TickCallResult.RetryableError(
                httpCode = null,
                message = "${t.javaClass.simpleName}: ${t.message}",
                rttMs = elapsedMillisSince(startedNs),
            )
        }
    }

    private fun elapsedMillisSince(startedNs: Long): Long {
        return TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startedNs).coerceAtLeast(0L))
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
            val target = ConnectionFormatting.parseServerTarget(baseUrl)
            val normalizedBase = target.normalizedBaseUrl
            if (!target.isValid || normalizedBase == null) return null
            val normalizedPath = if (path.startsWith("/")) path else "/$path"
            return "$normalizedBase$normalizedPath"
        }
    }
}
