package com.u1bridge.app.jobs

import android.util.AtomicFile
import android.util.Log
import com.u1bridge.app.data.AppJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
private data class JobsFile(val version: Int = 1, val jobs: List<LocalJob> = emptyList())

/** The job list as one JSON file (filesDir/jobs.json), written atomically. */
class JobStore(dir: File) {
    private val file = AtomicFile(File(dir, "jobs.json"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeLock = Mutex()

    private val _jobs = MutableStateFlow(load())
    val jobs: StateFlow<List<LocalJob>> = _jobs.asStateFlow()

    private fun load(): List<LocalJob> = try {
        if (!file.baseFile.exists()) emptyList()
        else AppJson.decodeFromString(JobsFile.serializer(), String(file.readFully(), Charsets.UTF_8)).jobs
    } catch (e: Exception) {
        Log.e("JobStore", "Couldn't read jobs.json", e)
        emptyList()
    }

    private fun persist() {
        scope.launch {
            writeLock.withLock {
                val snapshot = _jobs.value
                val out = file.startWrite()
                try {
                    out.write(AppJson.encodeToString(JobsFile.serializer(), JobsFile(jobs = snapshot)).toByteArray())
                    file.finishWrite(out)
                } catch (e: Exception) {
                    file.failWrite(out)
                    Log.e("JobStore", "Couldn't write jobs.json", e)
                }
            }
        }
    }

    fun get(localId: String): LocalJob? = _jobs.value.firstOrNull { it.localId == localId }

    fun find(id: String): LocalJob? = _jobs.value.firstOrNull { it.localId == id || it.backendId == id }

    fun add(job: LocalJob) {
        _jobs.update { listOf(job) + it.filterNot { j -> j.localId == job.localId } }
        persist()
    }

    /** Updates one job. [persist] = false for high-frequency progress updates. */
    fun update(localId: String, persist: Boolean = true, transform: (LocalJob) -> LocalJob): LocalJob? {
        var result: LocalJob? = null
        _jobs.update { list ->
            list.map { j ->
                if (j.localId == localId) transform(j).copy(updatedAt = System.currentTimeMillis()).also { result = it } else j
            }
        }
        if (persist && result != null) persist()
        return result
    }

    fun remove(localId: String) {
        _jobs.update { it.filterNot { j -> j.localId == localId } }
        persist()
    }
}
