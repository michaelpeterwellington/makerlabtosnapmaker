package com.u1bridge.app.local

import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.BackendException
import com.u1bridge.app.backend.Health
import com.u1bridge.app.backend.Job
import com.u1bridge.app.backend.JobOptions
import com.u1bridge.app.slice.SliceService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * [SliceService] backed by [LocalJobStore]: the checks of backend/app/main.py (size, ZIP header,
 * options.plates) and its HTTP status codes, as [BackendException]s, so JobRepository treats local
 * and remote jobs the same way.
 */
class LocalSliceService(val store: LocalJobStore) : SliceService {
    private suspend fun <T> mapped(block: suspend () -> T): T = try {
        block()
    } catch (e: LocalStoreException) {
        throw BackendException(e.httpCode, e.message ?: "Error ${e.httpCode}")
    } catch (e: CancellationException) {
        throw e
    } catch (e: BackendException) {
        throw e
    } catch (e: Exception) {
        throw BackendException(500, e.message ?: "Something went wrong on the phone's slicer.", e)
    }

    override fun isLocal(id: String?): Boolean = true

    override suspend fun health(): Health = mapped { store.health() }

    override suspend fun createJob(file: File, fileName: String, printerState: JsonObject, options: JobOptions): Job = mapped {
        val max = store.config.maxUploadMb
        if (file.length() > max * 1024L * 1024L) throw BackendException(413, "File is larger than $max MB.")
        val head = withContext(Dispatchers.IO) { file.inputStream().use { s -> ByteArray(4).also { s.read(it) } } }
        if (!head.contentEquals(byteArrayOf(0x50, 0x4B, 0x03, 0x04))) throw BackendException(400, "That isn't a 3MF file.")
        val plates = options.plates
        if (plates != null && plates.isEmpty()) throw BackendException(400, "options.plates must be a list of plate numbers.")
        store.create(file, fileName.ifEmpty { "model.3mf" }, printerState, options.keepCreatorSettings, plates, options.combine == true)
    }

    override suspend fun getJob(id: String): Job = mapped { store.get(id) ?: throw LocalStoreException(404, LocalJobStore.NOT_FOUND) }

    override suspend fun answer(id: String, answers: Answers): Job = mapped { store.answer(id, answers) }

    override suspend fun downloadGcode(id: String, dest: File, onProgress: (Long, Long) -> Unit) = mapped {
        val src = store.gcodePath(id) ?: throw LocalStoreException(409, "G-code isn't ready.")
        withContext(Dispatchers.IO) {
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".part")
            val total = src.length()
            var done = 0L
            src.inputStream().use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
        }
    }

    override suspend fun thumbnail(id: String): ByteArray? = mapped { store.thumbnail(id) }

    override suspend fun platePreview(id: String, plate: Int): ByteArray? = mapped { store.plateImage(id, plate) }

    override suspend fun log(id: String): String = mapped { store.log(id) }

    override suspend fun delete(id: String) { mapped { store.delete(id) } }

    companion object {
        fun ownsId(id: String) = id.startsWith(LocalJobStore.ID_PREFIX)
    }
}
