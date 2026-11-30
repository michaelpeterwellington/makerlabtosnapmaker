package com.u1bridge.app.capture

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.u1bridge.app.data.AppJson
import com.u1bridge.app.data.asObject
import com.u1bridge.app.data.asStringOrNull
import com.u1bridge.app.data.saveTo
import com.u1bridge.app.jobs.JobRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/** A 3MF the page offered while capture wasn't armed: the user can still send it with one tap. */
data class CaptureOffer(val name: String, val url: String, val at: Long)

/**
 * Owns the MakerWorld WebView: persistent login cookies, the native FAB's model-page detection,
 * and the two capture paths (f3mf fetch/XHR hook, DownloadListener incl. blob: URLs).
 * MakerWorld cookies stay in the WebView; only file bytes go anywhere else.
 */
class MakerWorldBrowser(
    private val activity: Activity,
    baseClient: OkHttpClient,
    private val repo: JobRepository,
    private val scope: CoroutineScope,
    private val onImported: (localId: String, message: String) -> Unit,
    private val onMessage: (String) -> Unit,
) {
    // A plain client: no cookie jar, so MakerWorld cookies can never leak into these requests.
    private val download = baseClient.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.MINUTES)
        .build()
    private val main = Handler(Looper.getMainLooper())

    private val _modelId = MutableStateFlow<String?>(null)
    val modelId: StateFlow<String?> = _modelId.asStateFlow()
    private val _armed = MutableStateFlow(false)
    val armed: StateFlow<Boolean> = _armed.asStateFlow()
    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()
    private val _offer = MutableStateFlow<CaptureOffer?>(null)
    val offer: StateFlow<CaptureOffer?> = _offer.asStateFlow()
    private val _progress = MutableStateFlow(0)
    val pageProgress: StateFlow<Int> = _progress.asStateFlow()

    private var lastCaptureAt = 0L
    private val disarm = Runnable { _armed.value = false }
    private val docStartSupported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)

    private class BlobAssembly(val name: String, val file: File, val out: FileOutputStream)
    private val blobs = mutableMapOf<String, BlobAssembly>()

    val webView: WebView by lazy { create() }

    fun arm() {
        _armed.value = true
        _offer.value = null
        main.removeCallbacks(disarm)
        main.postDelayed(disarm, ARM_TIMEOUT_MS)
    }

    fun disarm() {
        main.removeCallbacks(disarm)
        _armed.value = false
    }

    fun dismissOffer() { _offer.value = null }

    fun acceptOffer() {
        val o = _offer.value ?: return
        _offer.value = null
        lastCaptureAt = System.currentTimeMillis()
        downloadAndImport(o.url, o.name)
    }

    fun flushCookies() = CookieManager.getInstance().flush()

    private fun isMakerWorld(url: String?): Boolean =
        url != null && MakerWorldUrls.isMakerWorldHost(runCatching { Uri.parse(url).host }.getOrNull())

    private fun onUrl(url: String?) {
        _modelId.value = MakerWorldUrls.modelId(url)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(): WebView = WebView(activity).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        // The user agent is left alone on purpose: no spoofing (Google sign-in is not supported here).
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

        installBridge(this)
        if (docStartSupported) {
            WebViewCompat.addDocumentStartJavaScript(this, CaptureScript.HOOK, MakerWorldUrls.ORIGINS)
        }

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                return scheme != "http" && scheme != "https" // other schemes (intent:, market:) are ignored
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                onUrl(url)
                if (!docStartSupported && isMakerWorld(url)) view.evaluateJavascript(CaptureScript.HOOK, null)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                onUrl(url)
                CookieManager.getInstance().flush()
                if (!docStartSupported && isMakerWorld(url)) view.evaluateJavascript(CaptureScript.HOOK, null)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                onUrl(url) // SPA navigation (history.pushState) lands here
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                _progress.value = newProgress
            }
        }
        setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            onDownload(url, contentDisposition, mimeType)
        }
        loadUrl(HOME)
    }

    private fun installBridge(view: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(view, CaptureScript.BRIDGE, MakerWorldUrls.ORIGINS) { _, message, _, _, _ ->
                message.data?.let(::onBridgeMessage)
            }
        } else {
            // Very old WebView: same JS API, but check the page origin ourselves.
            view.addJavascriptInterface(object {
                @JavascriptInterface
                fun postMessage(data: String) {
                    main.post { if (isMakerWorld(view.url)) onBridgeMessage(data) }
                }
            }, CaptureScript.BRIDGE)
        }
    }

    private fun onBridgeMessage(data: String) {
        val o = runCatching { AppJson.parseToJsonElement(data).asObject() }.getOrNull() ?: return
        when (o["type"].asStringOrNull()) {
            "f3mf" -> onF3mf(o["name"].asStringOrNull().orEmpty(), o["url"].asStringOrNull().orEmpty())
            "blob_start" -> {
                val id = o["id"].asStringOrNull() ?: return
                val f = File(activity.cacheDir, "capture-$id.tmp")
                blobs[id] = BlobAssembly(o["name"].asStringOrNull() ?: "model.3mf", f, FileOutputStream(f))
                _busy.value = "Reading the downloaded file…"
            }
            "blob_chunk" -> {
                val b = blobs[o["id"].asStringOrNull()] ?: return
                runCatching { b.out.write(Base64.decode(o["data"].asStringOrNull().orEmpty(), Base64.DEFAULT)) }
            }
            "blob_end" -> {
                val b = blobs.remove(o["id"].asStringOrNull()) ?: return
                b.out.close()
                _busy.value = null
                importFile(b.file, b.name)
            }
            "blob_error" -> {
                blobs.remove(o["id"].asStringOrNull())?.let { it.out.close(); it.file.delete() }
                _busy.value = null
                onMessage("Couldn't read the downloaded file: ${o["message"].asStringOrNull()}")
            }
        }
    }

    private fun onF3mf(name: String, url: String) {
        if (!url.startsWith("https://")) return
        if (!_armed.value) {
            _offer.value = CaptureOffer(name.ifBlank { "model.3mf" }, url, System.currentTimeMillis())
            return
        }
        disarm()
        lastCaptureAt = System.currentTimeMillis()
        downloadAndImport(url, name)
    }

    private fun onDownload(url: String, contentDisposition: String?, mimeType: String?) {
        val now = System.currentTimeMillis()
        if (now - lastCaptureAt < DEDUP_MS) return // the f3mf hook already took this one
        val name = ThreeMf.fileNameFrom(contentDisposition, url)
            ?: URLUtil.guessFileName(url, contentDisposition, mimeType)
        if (!_armed.value) {
            if (url.startsWith("https://") && (ThreeMf.hasThreeMfName(name) || url.contains(".3mf", ignoreCase = true))) {
                _offer.value = CaptureOffer(name, url, now)
            } else {
                onMessage("Downloads only work through Print on U1. Tap it first, then Download → 3MF.")
            }
            return
        }
        disarm()
        lastCaptureAt = now
        when {
            url.startsWith("blob:") -> webView.evaluateJavascript(CaptureScript.readBlob(url, name), null)
            url.startsWith("https://") -> downloadAndImport(url, name)
            else -> onMessage("Can't download from that link.")
        }
    }

    private fun downloadAndImport(url: String, name: String) {
        val displayName = ThreeMf.jobName(name)
        _busy.value = "Downloading $displayName…"
        scope.launch {
            val tmp = File(activity.cacheDir, "capture-${System.currentTimeMillis()}.tmp")
            try {
                withContext(Dispatchers.IO) {
                    // Signed CDN URL: no cookies, no auth headers.
                    download.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("The download failed (${resp.code}).")
                        val len = resp.body.contentLength()
                        if (len > MAX_BYTES) throw IllegalStateException("The file is too large.")
                        resp.body.saveTo(tmp)
                    }
                }
                _busy.value = null
                importFile(tmp, name.ifBlank { "model.3mf" })
            } catch (e: Exception) {
                Log.w("MakerWorldBrowser", "download failed", e)
                tmp.delete()
                _busy.value = null
                onMessage(e.message ?: "The download failed.")
            }
        }
    }

    private fun importFile(file: File, name: String) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { ThreeMf.validate(file) }
            if (result != ThreeMf.Result.Ok) {
                file.delete()
                onMessage(ThreeMf.message(result))
                return@launch
            }
            val size = file.length()
            val clean = ThreeMf.cleanName(name) ?: "model.3mf"
            val fileName = if (ThreeMf.hasThreeMfName(clean)) clean else "${ThreeMf.jobName(clean)}.3mf"
            val pageUrl = webView.url
            val localId = repo.importFile(file, fileName, source = "MakerWorld", modelUrl = pageUrl)
            onImported(localId, "Captured $fileName (${"%.1f".format(size / 1_000_000.0)} MB)")
        }
    }

    companion object {
        const val HOME = "https://makerworld.com"
        private const val ARM_TIMEOUT_MS = 2 * 60 * 1000L
        private const val DEDUP_MS = 30_000L
        private const val MAX_BYTES = 500L * 1024 * 1024
    }
}
