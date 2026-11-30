package com.u1bridge.app.backend

import com.u1bridge.app.data.AppJson
import com.u1bridge.app.data.ProgressFileBody
import com.u1bridge.app.data.asObject
import com.u1bridge.app.data.asStringOrNull
import com.u1bridge.app.data.saveTo
import com.u1bridge.app.data.withBackoff
import com.u1bridge.app.printer.PrinterAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class BackendConfig(val baseUrl: String, val secret: String)

class BackendException(val httpCode: Int?, message: String, cause: Throwable? = null) : Exception(message, cause) {
    val isGone: Boolean get() = httpCode == 404
}

/** Plain-English message for a backend error response. */
object BackendErrors {
    fun message(code: Int, body: String?): String {
        val parsed = body?.let { b ->
            runCatching {
                val root = AppJson.parseToJsonElement(b).asObject()
                root?.get("error").asObject()?.get("message").asStringOrNull()
                    ?: root?.get("detail").asStringOrNull()
                    ?: root?.get("message").asStringOrNull()
            }.getOrNull()
        }
        return when (code) {
            401 -> "The backend secret is wrong. Check it in Settings."
            404 -> parsed ?: "The server no longer has this job (it may have restarted or the job expired)."
            413 -> parsed ?: "This file is too large for the server."
            400 -> parsed ?: "The server says this isn't a 3MF project."
            409 -> parsed ?: "The job isn't in the right state for that."
            502, 503 -> "The slicing server is waking up or unavailable. Try again in a minute."
            else -> parsed ?: "The server returned an error ($code)."
        }
    }
}

/** Client for the backend routes in docs/API.md §1.2. Sends only file bytes and printer JSON. */
class BackendClient(
    baseClient: OkHttpClient,
    private val config: () -> BackendConfig?,
) {
    private val http = baseClient.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.MINUTES)
        .build()

    private fun cfg(): BackendConfig {
        val c = config() ?: throw BackendException(null, "Set the backend URL and secret in Settings.")
        val url = c.baseUrl.trimEnd('/').toHttpUrlOrNull()
            ?: throw BackendException(null, "The backend URL in Settings isn't a valid URL.")
        if (!url.isHttps && !PrinterAddress.isPrivateHost(url.host)) {
            throw BackendException(null, "The backend URL must use https://.")
        }
        if (c.secret.isBlank()) throw BackendException(null, "Set the backend secret in Settings.")
        return c.copy(baseUrl = c.baseUrl.trimEnd('/'))
    }

    private fun req(c: BackendConfig, path: String) =
        Request.Builder().url(c.baseUrl + path).header("Authorization", "Bearer ${c.secret}")

    /** Executes with 502/503 retries (1, 2, 4, 8 s). The caller must close the response. */
    private suspend fun execute(build: (BackendConfig) -> Request): Response = withContext(Dispatchers.IO) {
        val c = cfg()
        val request = build(c)
        try {
            withBackoff(
                shouldRetry = { r: Response -> r.code == 502 || r.code == 503 },
                onRetry = { it.close() },
            ) { http.newCall(request).execute() }
        } catch (e: IOException) {
            throw BackendException(null, "Can't reach the slicing server. Check your connection and the backend URL.", e)
        }
    }

    private suspend fun text(build: (BackendConfig) -> Request): String = execute(build).use { resp ->
        val body = withContext(Dispatchers.IO) { resp.body.string() }
        if (!resp.isSuccessful) throw BackendException(resp.code, BackendErrors.message(resp.code, body))
        body
    }

    suspend fun health(): Health = AppJson.decodeFromString(
        Health.serializer(),
        text { c -> Request.Builder().url(c.baseUrl + "/v1/health").build() },
    )

    suspend fun createJob(file: File, fileName: String, printerState: JsonObject, options: JobOptions): Job {
        val printerJson = AppJson.encodeToString(JsonObject.serializer(), printerState)
        return Job.parse(text { c ->
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", fileName, ProgressFileBody(file, "model/3mf".toMediaType()))
                .addFormDataPart("printer", printerJson)
                .addFormDataPart("options", options.toJson())
                .build()
            req(c, "/v1/jobs").post(body).build()
        })
    }

    suspend fun getJob(id: String): Job = Job.parse(text { c -> req(c, "/v1/jobs/$id").get().build() })

    suspend fun answer(id: String, answers: Answers): Job = Job.parse(text { c ->
        req(c, "/v1/jobs/$id/answers")
            .post(answers.toJson().toRequestBody("application/json".toMediaType()))
            .build()
    })

    suspend fun downloadGcode(id: String, dest: File, onProgress: (Long, Long) -> Unit) {
        execute { c -> req(c, "/v1/jobs/$id/gcode").get().build() }.use { resp ->
            if (!resp.isSuccessful) {
                val body = withContext(Dispatchers.IO) { resp.body.string() }
                throw BackendException(resp.code, BackendErrors.message(resp.code, body))
            }
            withContext(Dispatchers.IO) { resp.body.saveTo(dest, onProgress) }
        }
    }

    /** PNG bytes, or null when there is no thumbnail yet. */
    suspend fun thumbnail(id: String): ByteArray? =
        execute { c -> req(c, "/v1/jobs/$id/thumbnail.png").get().build() }.use { resp ->
            if (!resp.isSuccessful) null else withContext(Dispatchers.IO) { resp.body.bytes() }
        }

    /** Preview of plate [plate] of the original project, or null when not available. */
    suspend fun platePreview(id: String, plate: Int): ByteArray? =
        execute { c -> req(c, "/v1/jobs/$id/plates/$plate.png").get().build() }.use { resp ->
            if (!resp.isSuccessful) null else withContext(Dispatchers.IO) { resp.body.bytes() }
        }

    suspend fun log(id: String): String = text { c -> req(c, "/v1/jobs/$id/log").get().build() }

    suspend fun delete(id: String) {
        execute { c -> req(c, "/v1/jobs/$id").delete().build() }.close()
    }
}
