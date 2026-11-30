package com.u1bridge.app.data

import kotlinx.coroutines.delay
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okio.BufferedSink
import okio.source
import java.io.File

/** A file upload body that reports progress. Re-sendable, so retries work. */
class ProgressFileBody(
    private val file: File,
    private val contentType: MediaType = "application/octet-stream".toMediaType(),
    private val onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> },
) : RequestBody() {
    override fun contentType(): MediaType = contentType
    override fun contentLength(): Long = file.length()
    override fun writeTo(sink: BufferedSink) {
        val total = contentLength()
        var sent = 0L
        file.source().use { src ->
            val buf = okio.Buffer()
            while (true) {
                val n = src.read(buf, 64 * 1024)
                if (n == -1L) break
                sink.write(buf, n)
                sent += n
                onProgress(sent, total)
            }
        }
    }
}

/** Streams a response body into [dest] (via a temp file, renamed at the end). */
fun ResponseBody.saveTo(dest: File, onProgress: (read: Long, total: Long) -> Unit = { _, _ -> }): Long {
    dest.parentFile?.mkdirs()
    val tmp = File(dest.parentFile, dest.name + ".part")
    val total = contentLength()
    var read = 0L
    byteStream().use { input ->
        tmp.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                read += n
                onProgress(read, total)
            }
        }
    }
    if (dest.exists()) dest.delete()
    if (!tmp.renameTo(dest)) {
        tmp.copyTo(dest, overwrite = true)
        tmp.delete()
    }
    return read
}

/**
 * Retries [block] while [shouldRetry] says so, waiting [delaysMs] between attempts
 * (default 1, 2, 4, 8 s as in docs/API.md §1), then returns the last result.
 */
suspend fun <T> withBackoff(
    delaysMs: List<Long> = listOf(1000, 2000, 4000, 8000),
    shouldRetry: (T) -> Boolean,
    onRetry: (T) -> Unit = {},
    sleep: suspend (Long) -> Unit = { delay(it) },
    block: suspend () -> T,
): T {
    var attempt = 0
    while (true) {
        val r = block()
        if (attempt >= delaysMs.size || !shouldRetry(r)) return r
        onRetry(r)
        sleep(delaysMs[attempt])
        attempt++
    }
}
