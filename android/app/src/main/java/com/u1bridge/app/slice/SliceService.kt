package com.u1bridge.app.slice

import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.BackendClient
import com.u1bridge.app.backend.Health
import com.u1bridge.app.backend.Job
import com.u1bridge.app.backend.JobOptions
import com.u1bridge.app.data.SettingsRepository
import com.u1bridge.app.local.LocalSliceService
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * What the app needs from a slicer: the backend routes of docs/API.md §1.2. Errors are
 * [com.u1bridge.app.backend.BackendException]s with the HTTP status the backend would use
 * (404 gone, 409 wrong state, 400 bad input), whichever implementation answers.
 */
interface SliceService {
    suspend fun health(): Health
    suspend fun createJob(file: File, fileName: String, printerState: JsonObject, options: JobOptions): Job
    suspend fun getJob(id: String): Job
    suspend fun answer(id: String, answers: Answers): Job
    /** Saves the sliced G-code to [dest] (a download for the server, a copy for the phone). */
    suspend fun downloadGcode(id: String, dest: File, onProgress: (Long, Long) -> Unit)
    suspend fun thumbnail(id: String): ByteArray?
    suspend fun platePreview(id: String, plate: Int): ByteArray?
    suspend fun log(id: String): String
    suspend fun delete(id: String)

    /** True when the job [id] (or, for null, new jobs) is sliced on this phone: no network needed. */
    fun isLocal(id: String?): Boolean = false
}

/** The Railway/Docker backend over HTTP. */
class RemoteSliceService(private val client: BackendClient) : SliceService {
    override suspend fun health() = client.health()
    override suspend fun createJob(file: File, fileName: String, printerState: JsonObject, options: JobOptions) =
        client.createJob(file, fileName, printerState, options)
    override suspend fun getJob(id: String) = client.getJob(id)
    override suspend fun answer(id: String, answers: Answers) = client.answer(id, answers)
    override suspend fun downloadGcode(id: String, dest: File, onProgress: (Long, Long) -> Unit) = client.downloadGcode(id, dest, onProgress)
    override suspend fun thumbnail(id: String) = client.thumbnail(id)
    override suspend fun platePreview(id: String, plate: Int) = client.platePreview(id, plate)
    override suspend fun log(id: String) = client.log(id)
    override suspend fun delete(id: String) = client.delete(id)

    /** Remote health plus one authenticated call: 404 means the secret was accepted. */
    suspend fun checkSecret() {
        try {
            client.getJob("j_connection_test")
        } catch (e: com.u1bridge.app.backend.BackendException) {
            if (e.httpCode != 404) throw e
        }
    }
}

/**
 * New jobs go where the "Slice on this phone" setting says; existing jobs stay where they were
 * created (local ids start with "jp_"), so switching the setting doesn't strand them.
 */
class SwitchingSliceService(
    val remote: RemoteSliceService,
    private val localProvider: () -> LocalSliceService,
    private val settings: SettingsRepository,
) : SliceService {
    val local: LocalSliceService get() = localProvider()

    private fun forId(id: String): SliceService = if (LocalSliceService.ownsId(id)) local else remote
    private fun forNew(): SliceService = if (settings.current.sliceLocally) local else remote

    override fun isLocal(id: String?): Boolean = if (id != null) LocalSliceService.ownsId(id) else settings.current.sliceLocally

    override suspend fun health() = forNew().health()
    override suspend fun createJob(file: File, fileName: String, printerState: JsonObject, options: JobOptions) =
        forNew().createJob(file, fileName, printerState, options)
    override suspend fun getJob(id: String) = forId(id).getJob(id)
    override suspend fun answer(id: String, answers: Answers) = forId(id).answer(id, answers)
    override suspend fun downloadGcode(id: String, dest: File, onProgress: (Long, Long) -> Unit) = forId(id).downloadGcode(id, dest, onProgress)
    override suspend fun thumbnail(id: String) = forId(id).thumbnail(id)
    override suspend fun platePreview(id: String, plate: Int) = forId(id).platePreview(id, plate)
    override suspend fun log(id: String) = forId(id).log(id)
    override suspend fun delete(id: String) = forId(id).delete(id)
}
