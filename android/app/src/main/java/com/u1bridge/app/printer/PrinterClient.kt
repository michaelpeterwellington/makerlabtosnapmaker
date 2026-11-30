package com.u1bridge.app.printer

import com.u1bridge.app.data.AppJson
import com.u1bridge.app.data.ProgressFileBody
import com.u1bridge.app.data.asObject
import com.u1bridge.app.data.asStringOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class PrinterConfig(val address: PrinterAddress, val apiKey: String?)

class PrinterException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Moonraker client for the calls in docs/API.md §2. Never uses /printer/print/start or print=true. */
class PrinterClient(
    baseClient: OkHttpClient,
    private val config: () -> PrinterConfig?,
) {
    private val http = baseClient.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val uploadHttp = http.newBuilder()
        .writeTimeout(10, TimeUnit.MINUTES)
        .readTimeout(5, TimeUnit.MINUTES)
        .build()

    private fun cfg(): PrinterConfig =
        config() ?: throw PrinterException("Set the printer address in Settings.")

    private fun Request.Builder.auth(c: PrinterConfig) = apply {
        c.apiKey?.takeIf { it.isNotBlank() }?.let { header("X-Api-Key", it) }
    }

    private suspend fun call(client: OkHttpClient, build: (PrinterConfig) -> Request): String =
        withContext(Dispatchers.IO) {
            val c = cfg()
            val req = build(c)
            try {
                client.newCall(req).execute().use { resp -> checkOk(resp, c) }
            } catch (e: IOException) {
                throw PrinterException(
                    "Can't reach the printer at ${c.address.display}. Is it on, and is the phone on the same network or Tailscale?",
                    e,
                )
            }
        }

    private fun checkOk(resp: Response, c: PrinterConfig): String {
        val body = resp.body.string()
        if (resp.isSuccessful) return body
        val msg = runCatching {
            AppJson.parseToJsonElement(body).asObject()?.get("error").asObject()?.get("message").asStringOrNull()
        }.getOrNull()
        throw when (resp.code) {
            401, 403 -> PrinterException(
                if (c.apiKey.isNullOrBlank()) "The printer wants an API key (Moonraker web authentication is on). Add it in Settings."
                else "The printer rejected the API key. Check it in Settings."
            )
            else -> PrinterException("The printer said ${resp.code}${msg?.let { ": $it" } ?: ""}.")
        }
    }

    suspend fun serverInfo(): ServerInfo = Moonraker.parseServerInfo(
        call(http) { c -> Request.Builder().url("${c.address.httpBase}/server/info").auth(c).build() }
    )

    suspend fun readSpools(): SpoolsReading = Moonraker.parseSpools(
        call(http) { c ->
            Request.Builder().url("${c.address.httpBase}/printer/objects/query?${Moonraker.SPOOLS_QUERY}").auth(c).build()
        }
    )

    suspend fun status(): PrintStatus = Moonraker.parseStatus(
        call(http) { c ->
            Request.Builder().url("${c.address.httpBase}/printer/objects/query?${Moonraker.STATUS_QUERY}").auth(c).build()
        }
    )

    /** Uploads to the gcodes root with print=false. Returns the path the printer stored it under. */
    suspend fun upload(file: File, filename: String, onProgress: (Long, Long) -> Unit): String {
        val body = call(uploadHttp) { c ->
            val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("root", "gcodes")
                .addFormDataPart("print", "false")
                .addFormDataPart("file", filename, ProgressFileBody(file, onProgress = onProgress))
                .build()
            Request.Builder().url("${c.address.httpBase}/server/files/upload").auth(c).post(multipart).build()
        }
        return Moonraker.parseUploadPath(body, filename)
    }

    private suspend fun post(path: String) {
        call(http) { c ->
            Request.Builder().url("${c.address.httpBase}$path").auth(c).post(ByteArray(0).toRequestBody()).build()
        }
    }

    suspend fun pause() = post("/printer/print/pause")
    suspend fun resume() = post("/printer/print/resume")
    suspend fun cancel() = post("/printer/print/cancel")

    /** Sends `server.files.start_local_print` over the websocket and waits for its reply. */
    suspend fun startLocalPrint(path: String, startOptions: JsonObject?, toggles: StartToggles): StartResponse {
        val c = cfg()
        val requestJson = StartPrint.buildRequest(path, startOptions, toggles, id = 1)
        return try {
            withTimeout(20_000) {
                suspendCancellableCoroutine { cont ->
                    val req = Request.Builder().url(c.address.wsUrl).auth(c).build()
                    val ws = http.newWebSocket(req, object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send(requestJson)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val r = StartPrint.parseResponse(text, id = 1) ?: return
                            if (cont.isActive) cont.resume(r)
                            webSocket.close(1000, null)
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            if (!cont.isActive) return
                            val msg = when (response?.code) {
                                401, 403 -> "The printer rejected the websocket (API key missing or wrong)."
                                else -> "Lost the connection to the printer while starting: ${t.message ?: t.javaClass.simpleName}"
                            }
                            cont.resumeWithException(PrinterException(msg, t))
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            if (cont.isActive) cont.resumeWithException(PrinterException("The printer closed the connection before replying."))
                        }
                    })
                    cont.invokeOnCancellation { ws.cancel() }
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw PrinterException("The printer didn't answer the start request in time.", e)
        }
    }
}
