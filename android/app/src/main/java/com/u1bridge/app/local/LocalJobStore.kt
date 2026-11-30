package com.u1bridge.app.local

import com.u1bridge.app.backend.Analysis
import com.u1bridge.app.backend.Answers
import com.u1bridge.app.backend.CombineInfo
import com.u1bridge.app.backend.Estimates
import com.u1bridge.app.backend.Health
import com.u1bridge.app.backend.Job
import com.u1bridge.app.backend.JobError
import com.u1bridge.app.backend.JobResult
import com.u1bridge.app.backend.Plan
import com.u1bridge.app.backend.PlateEstimate
import com.u1bridge.app.backend.Question
import com.u1bridge.app.data.AppJson
import com.u1bridge.app.local.engine.EngineRequest
import com.u1bridge.app.local.engine.SlicerEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/** An error with the HTTP status the backend would have answered (404, 409, 400). */
class LocalStoreException(val httpCode: Int, message: String) : Exception(message)

/** What survives an app restart besides job.json (the public Job). */
@Serializable
private data class PersistedJob(
    val id: String,
    val name: String,
    val printerState: JsonObject,
    val keepCreatorSettings: Boolean = true,
    val createdTs: Long,
    val overrides: Map<String, Int> = emptyMap(),
    val accepted: Map<String, Int> = emptyMap(),
    val scaleAccepted: Boolean = false,
    val plates: List<Int>? = null,
    val combine: Boolean = false,
    val expectedParts: Int? = null,
    val source: String = "input.3mf",
)

/**
 * Port of backend/app/jobs.py: the job store and a single-worker slicing queue, on the phone.
 *
 * analysing → needs_input / queued → slicing → sliced / failed / rejected. Produces the same
 * [Job] objects the backend returns, so the app renders local and remote jobs alike.
 *
 * Like asyncio in the backend, all job state is touched from one thread (a single-threaded view of
 * Dispatchers.Default); file and CPU work runs on [io]. Job directories live under `root/jobs`.
 *
 * Unlike the backend (in-memory), jobs survive an app restart: finished jobs are reloaded as they
 * were, unfinished ones are analysed again from their saved inputs and answers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalJobStore(
    root: File,
    private val profileSource: ProfileSource,
    private val engineProvider: () -> SlicerEngine,
    private val codec: PngCodec,
    val config: LocalConfig = LocalConfig(),
    private val onEvent: (Job) -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) : Closeable {
    private val confined = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + confined)
    private val jobsDir = File(root, "jobs")
    private val jobs = LinkedHashMap<String, LJob>()
    private val queue = Channel<String>(Channel.UNLIMITED)
    private val queued = AtomicInteger(0)
    private val sliceLock = Mutex()
    private val previewLock = Mutex()

    /** Heavy work under way (reading a model, working out plate times, slicing). */
    data class Activity(val jobId: String, val jobName: String, val what: String)

    private val _activity = MutableStateFlow<List<Activity>>(emptyList())

    /**
     * What the store is working on right now. The app keeps a foreground service up while this is
     * non-empty, so Android doesn't stop a slice when you switch to another app.
     */
    val activity: StateFlow<List<Activity>> = _activity.asStateFlow()

    private suspend fun <T> working(job: LJob, what: String, block: suspend () -> T): T {
        val a = Activity(job.id, job.name, what)
        _activity.update { it + a }
        try {
            return block()
        } finally {
            _activity.update { list -> list.toMutableList().also { it.remove(a) } }
        }
    }
    private val ready = CompletableDeferred<Unit>()
    private val indexLazy = lazy { Profiles.loadIndex(profileSource, config.machinePreset) }
    private val random = SecureRandom()

    private class LJob(val id: String, var name: String, val dir: File, var printerState: JsonObject, var keepCreator: Boolean, nowIso: String, nowMs: Long) {
        var state = Job.ANALYSING
        var createdAt = nowIso
        var updatedAt = nowIso
        var createdTs = nowMs
        val overrides = LinkedHashMap<Int, Int>()
        val accepted = LinkedHashMap<Int, Int>()
        var scaleAccepted = false
        var plates: List<Int>? = null          // chosen plates of a multi-plate project
        var combine = false                    // several plates arranged onto one bed
        var expectedParts: Int? = null
        var source = "input.3mf"               // file the planner/slicer works from (selected_*.3mf for plate jobs)
        var analysis: Analysis? = null
        var plan: Plan? = null
        var questions: List<Question> = emptyList()
        var result: JobResult? = null
        var error: JobError? = null

        // not part of the API
        var analysisObj: ProjectAnalysis? = null
        var full: ProjectAnalysis? = null
        var planObj: PlanResult? = null
        var heads: List<Head> = emptyList()
        var restored = false
        var deleted = false
        val tasks = mutableListOf<kotlinx.coroutines.Job>()
        var estimateTask: kotlinx.coroutines.Job? = null
        var priorEstimates: Estimates? = null      // finished plate estimates from before an app restart   // background plate estimates, cancelled once you choose

        // Progress of the current slice (not persisted; cleared when the state changes).
        @Volatile var progress: Int? = null
        @Volatile var progressText: String? = null

        fun toApi() = Job(id, name, state, createdAt, updatedAt, analysis, plan, questions, result, error,
            progress.takeIf { state == Job.SLICING || state == Job.ANALYSING }, progressText.takeIf { state == Job.SLICING || state == Job.ANALYSING })
    }

    init {
        jobsDir.mkdirs()
        scope.launch {
            try { restore() } finally { ready.complete(Unit) }
        }
        scope.launch { worker() }
        scope.launch { janitor() }
    }

    override fun close() = scope.cancel()

    private val index: ProfileIndex get() = indexLazy.value

    private suspend fun <T> onStore(block: suspend () -> T): T = withContext(confined) {
        ready.await()
        block()
    }

    private fun nowIso(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(clock()))

    private fun LJob.log(line: String) {
        if (deleted) return
        try { File(dir, "log.txt").appendText("[${nowIso()}] $line\n", Charsets.UTF_8) } catch (e: Exception) { /* job dir gone */ }
    }

    private fun LJob.touch(newState: String? = null) {
        if (newState != null) state = newState
        updatedAt = nowIso()
        if (deleted) return
        try {
            File(dir, "job.json").writeText(AppJson.encodeToString(Job.serializer(), toApi()))
            File(dir, "state.json").writeText(AppJson.encodeToString(PersistedJob.serializer(), PersistedJob(
                id, name, printerState, keepCreator, createdTs, overrides.mapKeys { it.key.toString() },
                accepted.mapKeys { it.key.toString() }, scaleAccepted, plates, combine, expectedParts, source,
            )))
        } catch (e: Exception) { /* job dir gone */ }
    }

    // --- public API (the routes of backend/app/main.py) ------------------------------------------

    suspend fun health(): Health = onStore {
        val engine = engineProvider()
        val bundle = runCatching { withContext(io) { index.bundleHash } }.getOrNull()
        Health(ok = engine.available(), slicer = engine.version, profiles = bundle, queue = queued.get())
    }

    fun owns(id: String): Boolean = id.startsWith(ID_PREFIX)

    suspend fun list(): List<Job> = onStore { jobs.values.sortedByDescending { it.createdTs }.map { it.toApi() } }

    suspend fun get(id: String): Job? = onStore { jobs[id]?.toApi() }

    suspend fun create(file: File, filename: String, printerState: JsonObject, keepCreator: Boolean,
                       plates: List<Int>? = null, combine: Boolean = false): Job = onStore {
        val jid = newId()
        val d = File(jobsDir, jid)
        d.mkdirs()
        withContext(io) { file.copyTo(File(d, "input.3mf"), overwrite = true) }
        val job = LJob(jid, cleanName(filename), d, printerState, keepCreator, nowIso(), clock())
        if (!plates.isNullOrEmpty()) {
            val set = plates.toSortedSet()
            job.plates = set.toList()
            job.combine = combine && set.size > 1
        }
        jobs[jid] = job
        job.log("received $filename (${file.length()} bytes)")
        job.touch()
        job.tasks += scope.launch { analyse(job) }
        job.toApi()
    }

    suspend fun answer(id: String, ans: Answers): Job = onStore {
        val job = jobs[id] ?: throw LocalStoreException(404, NOT_FOUND)
        if (job.state != Job.NEEDS_INPUT) throw LocalStoreException(409, "This job is ${job.state}, not waiting for answers.")
        try {
            doAnswer(job, ans)
        } catch (e: IllegalArgumentException) {
            throw LocalStoreException(400, e.message ?: "Bad answer.")
        }
        job.toApi()
    }

    suspend fun delete(id: String): Boolean = onStore {
        val job = jobs[id] ?: return@onStore false
        deleteJob(job)
        true
    }

    /** The finished G-code, or null when the job isn't sliced (the backend's 409). */
    suspend fun gcodePath(id: String): File? = onStore {
        val job = jobs[id] ?: throw LocalStoreException(404, NOT_FOUND)
        val r = job.result
        if (job.state != Job.SLICED || r == null) null else File(job.dir, r.gcodeName).takeIf { it.exists() }
    }

    suspend fun thumbnail(id: String): ByteArray? = onStore {
        val job = jobs[id] ?: throw LocalStoreException(404, NOT_FOUND)
        withContext(io) { File(job.dir, "thumbnail.png").takeIf { it.exists() }?.readBytes() }
    }

    suspend fun plateImage(id: String, n: Int): ByteArray? = onStore {
        val job = jobs[id] ?: throw LocalStoreException(404, NOT_FOUND)
        plateImage(job, n)?.let { withContext(io) { it.readBytes() } }
    }

    suspend fun log(id: String): String = onStore {
        val job = jobs[id] ?: throw LocalStoreException(404, NOT_FOUND)
        withContext(io) { File(job.dir, "log.txt").takeIf { it.exists() }?.readText(Charsets.UTF_8) ?: "" }
    }

    // --- answers ------------------------------------------------------------------------------------

    private suspend fun doAnswer(job: LJob, ans: Answers) {
        if (job.questions.any { it.kind == Question.CHOOSE_PLATES }) {
            val plates = (ans.plates ?: emptyList()).toSortedSet().toList()
            val valid = (ensureFull(job)?.plateDetails?.map { it.plate } ?: emptyList()).toSortedSet()
            if (plates.isEmpty() || !valid.containsAll(plates)) {
                throw IllegalArgumentException("Choose one or more of plates ${Py.list(valid)}.")
            }
            ans.printer?.let { job.printerState = it }
            job.plates = plates
            job.combine = ans.combine == true && plates.size > 1
            job.log("plates chosen: ${Py.list(plates)}${if (job.combine) " combined" else ""}")
            // The estimates are only for choosing; stop them so they don't hold up this job's slice.
            job.estimateTask?.cancel()
            job.estimateTask = null
            // Separating plates of a big project takes a while on a phone: answer at once (the job shows
            // as being prepared) and do it in the background. The backend does this inline.
            job.questions = emptyList()
            job.touch(Job.ANALYSING)
            job.tasks += scope.launch { working(job, WORK_PREPARING) { select(job) } }
            return
        }
        ans.printer?.let {
            job.printerState = it
            job.log("printer state updated")
        }
        ans.mapping?.forEach { (k, v) -> job.overrides[k.trim().toInt()] = v }
        val current = job.planObj?.mapping() ?: emptyMap()
        for (f in ans.accept.orEmpty()) {
            val t = job.overrides[f] ?: current[f]
            if (t != null) job.accepted[f] = t
        }
        if (ans.scale == true) job.scaleAccepted = true
        ans.keepCreatorSettings?.let { job.keepCreator = it }
        job.log("answers: ${ans.toJson().take(500)}")
        planAndRoute(job)
    }

    private fun deleteJob(job: LJob) {
        jobs.remove(job.id)
        job.deleted = true
        val tasks = job.tasks.toList()
        tasks.forEach { it.cancel() }
        // Wait for the job's work to stop (a running analysis finishes its file read and may write its
        // cache file) before removing the folder, so nothing is left behind.
        scope.launch(io) { tasks.forEach { runCatching { it.join() } }; job.dir.deleteRecursively() }
    }

    // --- pipeline -----------------------------------------------------------------------------------

    private suspend fun analyse(job: LJob) = working(job, WORK_READING) { analyseNow(job) }

    private suspend fun analyseNow(job: LJob) {
        val a = try {
            withContext(io) { ThreeMfProject.analyseCached(File(job.dir, "input.3mf"), job.name) }
        } catch (e: NotAProject) {
            job.error = JobError("not_a_project", e.message ?: "", "")
            job.touch(Job.REJECTED)
            notify(job)
            return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            job.error = JobError("internal", "Couldn't read this 3MF.", e.toString())
            job.touch(Job.FAILED)
            notify(job)
            return
        }
        job.full = a
        job.analysis = a.toApi()
        job.log("analysis: plates=${a.plates} used=${Py.list(a.filamentsUsed)} size=${a.sizeMm.joinToString(", ", "[", "]") { Py.repr(it) }} source=${a.sourcePrinter ?: "None"}")
        if (a.plates > 1) {
            job.analysis = job.analysis?.copy(sizeMm = emptyList())   // the whole multi-plate grid isn't a meaningful size
            if (!job.plates.isNullOrEmpty()) {
                select(job)
                return
            }
            val prior = job.priorEstimates?.takeIf { it.state != "pending" }
            job.priorEstimates = null
            job.questions = listOf(chooseQuestion(job).let { q -> if (prior != null) q.copy(estimates = prior) else q })
            job.touch(Job.NEEDS_INPUT)
            if (prior == null) {
                notify(job)
                job.tasks += scope.launch { estimate(job) }.also { job.estimateTask = it }
            }
            return
        }
        job.analysisObj = a
        job.expectedParts = withContext(io) { ThreeMfProject.instances(File(job.dir, "input.3mf")) }
        planAndRoute(job)
    }

    /** For a job reloaded after a restart: the analysis of the original project, made on demand. */
    private suspend fun ensureFull(job: LJob): ProjectAnalysis? {
        if (job.full == null && job.restored) {
            job.full = runCatching { withContext(io) { ThreeMfProject.analyseCached(File(job.dir, "input.3mf"), job.name) } }.getOrNull()
        }
        return job.full
    }

    // --- multi-plate ----------------------------------------------------------------------------------

    private fun chooseQuestion(job: LJob): Question {
        val full = job.full!!
        val details = full.plateDetails
        val union = details.flatMap { it.filaments }.toSortedSet()
        val settings = details.map { it.settings.toSortedMap() }.toSet()
        val usable = config.bedMm - 2 * config.bedMarginMm
        var area = 0.0
        for (p in details) area += p.sizeMm[0] * p.sizeMm[1]
        val reason = when {
            union.size > 4 -> "Together the plates use ${union.size} colours; the U1 has 4 toolheads."
            settings.size > 1 -> "The plates use different print settings, so they can't share one print."
            details.any { maxOf(it.sizeMm[0], it.sizeMm[1]) > usable } || area > 0.7 * usable * usable ->
                "The parts won't fit together on the ${Py.f(config.bedMm, 0)} mm bed."
            else -> null
        }
        val groups = LinkedHashMap<String, MutableList<Int>>()
        for (p in details) groups.getOrPut(p.filaments.joinToString(",")) { mutableListOf() }.add(p.plate)
        val grouped = groups.values.map { it.toList() }
        return Question(
            id = "q_plates", kind = Question.CHOOSE_PLATES,
            message = "This project has ${details.size} plates. Print one, all of them one after another, or combine them.",
            plates = details.map { full.plateApi(it) },
            combine = CombineInfo(reason == null, reason),
            estimates = Estimates("pending", emptyMap(), null),
            groups = if (grouped.size < details.size && grouped.size > 1) grouped else null,
        )
    }

    private suspend fun select(job: LJob) {
        val full = ensureFull(job) ?: return
        val plates = job.plates ?: return
        val sel = File(job.dir, "selected_" + plates.joinToString("_") + ".3mf")
        val (selected, a) = try {
            withContext(io) {
                // Reuse the plate file from before an app restart (written via a temp file, so if it
                // exists it is complete); the part count was saved with the job.
                val known = job.expectedParts
                val r = if (sel.isFile && known != null) known to listOf("selected plate(s) ${Py.list(plates)} (reused)")
                else {
                    val tmp = File(job.dir, sel.name + ".part")
                    val res = Preprocess.selectPlates(File(job.dir, "input.3mf"), tmp, plates, full.printableAreaCentre)
                    if (!tmp.renameTo(sel)) throw java.io.IOException("couldn't save ${sel.name}")
                    res
                }
                r to ThreeMfProject.analyseCached(sel, job.name)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            job.error = JobError("internal", "Couldn't separate the chosen plates.", e.toString())
            job.touch(Job.FAILED)
            notify(job)
            return
        }
        for (line in selected.second) job.log("plates: $line")
        job.source = sel.name
        job.expectedParts = selected.first
        job.analysisObj = a
        job.analysis = a.toApi().copy(plates = full.plates, plateList = full.toApi().plateList)
        planAndRoute(job)
    }

    private fun updateEstimates(job: LJob, f: (Estimates) -> Estimates) {
        job.questions = job.questions.map { if (it.kind == Question.CHOOSE_PLATES) it.copy(estimates = f(it.estimates ?: Estimates())) else it }
    }

    /** Background time/filament estimates for the choose_plates question (provisional colour match). */
    private suspend fun estimate(job: LJob) = working(job, WORK_ESTIMATING) { estimateNow(job) }

    private suspend fun estimateNow(job: LJob) {
        val q = job.questions.firstOrNull { it.kind == Question.CHOOSE_PLATES } ?: return
        // Normally one slicer run over the whole project. Very large projects (hundreds of MB of meshes)
        // instead get each plate cut out on its own and sliced one at a time, so times appear plate by
        // plate; the all-on-one-bed estimate is skipped for them (it would need every mesh at once).
        val meshBytes = withContext(io) {
            runCatching { Zip(File(job.dir, "input.3mf")).use { z -> z.entries.filter { it.name.startsWith("3D/") }.sumOf { maxOf(0L, it.size) } } }
                .getOrDefault(0L)
        }
        val big = meshBytes > config.estimateMaxMeshBytes
        if (big) job.log("estimates: large project (${meshBytes / 1_000_000} MB of meshes), one plate at a time")
        fun stillChoosing() = !job.deleted && job.state == Job.NEEDS_INPUT && job.questions.any { it.kind == Question.CHOOSE_PLATES }
        try {
            val full = job.full!!
            val heads = PrinterHeads.parsePrinter(job.printerState)
            val union = full.plateDetails.flatMap { it.filaments }.toSortedSet()
            val fils = full.palette.filter { it.index in union }
            var mapping: Map<Int, Int>? = null
            if (fils.size <= 4) {
                val pl = Planner.plan(PlanInput(filaments = fils, heads = heads, sizeMm = listOf(0.0, 0.0, 0.0),
                    ok = config.okDeltaE, close = config.closeDeltaE))
                if (pl.assignments.isNotEmpty() && pl.questions.none { it.kind == Question.TOO_MANY_COLOURS }) mapping = pl.mapping()
            }
            if (mapping == null) {
                updateEstimates(job) { it.copy(state = "failed", reason = "Estimates need the plates' colours to fit on 4 toolheads.") }
                return
            }
            val estDir = File(job.dir, "estimates")
            // every plate separately, one slicer run
            if (!stillChoosing()) return
            val input = File(job.dir, "input.3mf")
            val allPlates = full.plateDetails.map { it.plate }
            if (big) {
                for (p in full.plateDetails) {
                    if (!stillChoosing()) return
                    val sel = File(estDir, "plate_${p.plate}.3mf")
                    withContext(io) { estDir.mkdirs(); Preprocess.selectPlates(input, sel, listOf(p.plate), full.printableAreaCentre) }
                    val r = runEstimate(job, sel, File(estDir, "p${p.plate}"), mapping, heads, arrange = false,
                        plates = listOf(1), expected = mapOf(1 to p.instances))[1]
                    withContext(io) { sel.delete() }
                    if (r != null) { updateEstimates(job) { it.copy(plates = it.plates + (p.plate.toString() to r)) }; job.touch() }
                }
            } else {
                val res = runEstimate(job, input, File(estDir, "separate"), mapping, heads, arrange = false, plates = allPlates)
                for (p in full.plateDetails) {
                    val r = res[p.plate] ?: continue
                    updateEstimates(job) { it.copy(plates = it.plates + (p.plate.toString() to r)) }
                }
            }
            // everything on one bed
            if (!big && q.combine?.possible == true && stillChoosing()) {
                val sel = File(estDir, "all.3mf")
                withContext(io) { Preprocess.selectPlates(input, sel, allPlates, full.printableAreaCentre) }
                val res2 = runEstimate(job, sel, File(estDir, "combined"), mapping, heads, arrange = true, plates = listOf(1))
                res2[1]?.let { r -> updateEstimates(job) { it.copy(combined = r) } }
            }
            updateEstimates(job) { it.copy(state = if (it.plates.isNotEmpty()) "ready" else "failed") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            updateEstimates(job) { it.copy(state = "failed", reason = "Couldn't work out estimates.") }
        } finally {
            job.touch()
        }
    }

    private suspend fun runEstimate(job: LJob, src: File, work: File, mapping: Map<Int, Int>, heads: List<Head>,
                                    arrange: Boolean, plates: List<Int>, expected: Map<Int, Int>? = null): Map<Int, PlateEstimate> {
        while (queued.get() > 0) delay(1000)          // real jobs first
        return sliceLock.withLock {
            if (job.deleted) throw CancellationException("job deleted")
            val a = job.full!!
            val idx = withContext(io) { index }
            val filPresets = heads.map { Profiles.pickFilament(idx, it) }
            val prepared = File(work, "prepared.3mf")
            val out = File(work, "out")
            val creator = if (job.keepCreator) Profiles.sanitiseCreator(a.creatorSettings) else null
            val prof = withContext(io) {
                work.mkdirs()
                Preprocess.preprocess(src, prepared, mapping, heads.map { it.colour }, filPresets, 1.0, a.printableAreaCentre)
                out.deleteRecursively()
                Profiles.writeJobProfiles(idx, File(work, "profiles"), Profiles.pickProcess(idx, a.creatorLayerHeight),
                    filPresets, creator, config.bedType, arrange)
            }
            try {
                runEngine(prof, prepared, out, arrange)
            } catch (e: SliceError) {
                job.log("estimate slice failed (${if (arrange) "combined" else "separate"}): ${e.message}")
            }
            val expectedParts = expected ?: if (!arrange) a.plateDetails.associate { it.plate to it.instances }
            else mapOf(1 to a.plateDetails.sumOf { it.instances })
            val results = LinkedHashMap<Int, PlateEstimate>()
            for (n in plates) {
                val g = File(out, "plate_$n.gcode")
                if (!g.exists()) continue
                val parts = withContext(io) { Preprocess.countParts(g) }
                if (parts != null && parts < (expectedParts[n] ?: 0)) {
                    job.log("estimate for plate $n: slicer printed $parts of ${expectedParts[n]} parts; ignored")
                    continue
                }
                val r = withContext(io) {
                    val (secs, grams, _) = SlicerOutput.parseFooter(g)
                    PlateEstimate(secs.toLong(), SlicerOutput.shortDuration(secs), Py.round(grams.sum(), 1), SlicerOutput.toolChanges(g))
                }
                results[n] = r
            }
            results
        }
    }

    /** One engine run, mapped like slicer.run_orca (timeout, crash, error codes, footer). */
    private suspend fun runEngine(prof: Profiles.JobProfiles, model: File, out: File, arrange: Boolean,
                                  onProgress: ((Int, String) -> Unit)? = null): SliceOutput {
        val engine = engineProvider()
        if (!engine.available()) {
            throw SliceError("slicer_unavailable",
                "This app has no built-in slicer yet. Turn off \"Slice on this phone\" in Settings to use your slicing server.",
                "engine ${engine.version} not available")
        }
        val command = listOf(engine.version, "--slice", "0") + (if (arrange) listOf("--arrange", "1") else emptyList()) +
            listOf("--load-settings", "${prof.machine.name};${prof.process.name}",
                "--load-filaments", prof.filaments.joinToString(";") { it.name }, "--outputdir", out.name, model.name)
        // Toolhead colours -> the slicer rebuilds flush_volumes_matrix for all toolheads (see slicer.py run_orca).
        val colours = withContext(io) { SlicerOutput.projectColours(model) }
        val req = EngineRequest(model, prof.machine, prof.process, prof.filaments, out, arrange, config.sliceTimeoutS, colours, onProgress)
        withContext(io) { out.mkdirs() }
        val res = withTimeoutOrNull(config.sliceTimeoutS * 1000L) { withContext(io) { engine.slice(req) } }
            ?: throw SliceError("timeout", "Slicing took longer than ${config.sliceTimeoutS / 60} minutes and was stopped.")
        val invalid = res.invalidKeys.ifEmpty { SlicerOutput.invalidKeys(res.log) }
        try {
            return withContext(io) { SlicerOutput.fromEngine(res, out, command) }
        } catch (e: SliceError) {
            throw SliceError(e.code, e.message, e.detail, invalid)
        }
    }

    private suspend fun planAndRoute(job: LJob) {
        val a = job.analysisObj ?: return
        val heads = PrinterHeads.parsePrinter(job.printerState)
        job.heads = heads
        val p = Planner.plan(PlanInput(
            filaments = a.usedPalette(), heads = heads, sizeMm = if (job.combine) listOf(0.0, 0.0, 0.0) else a.sizeMm,
            bedMm = config.bedMm, marginMm = config.bedMarginMm, nozzleMm = config.nozzleMm, ok = config.okDeltaE,
            close = config.closeDeltaE, overrides = job.overrides.toMap(), accepted = job.accepted.toMap(),
            scaleAccepted = job.scaleAccepted,
        ))
        job.planObj = p
        val (process, filPresets) = try {
            val idx = withContext(io) { index }
            Profiles.pickProcess(idx, a.creatorLayerHeight) to heads.map { Profiles.pickFilament(idx, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // profiles missing
            "0.20mm Standard @Snapmaker U1 (0.4 nozzle)" to List(4) { "Generic PLA" }
        }
        val used = p.assignments.map { it.toolhead }.toSortedSet().toList()
        job.plan = Plan(
            assignments = p.assignments.map { it.toApi() },
            processPreset = process,
            filamentPresets = filPresets,
            keepCreatorSettings = job.keepCreator,
            scale = p.scale,
            plates = job.plates?.takeIf { it.isNotEmpty() } ?: listOf(1),
            combine = job.combine,
            toolheadsSnapshot = PrinterHeads.snapshot(heads, used),
        )
        job.questions = p.questions
        job.result = null
        job.error = null
        if (p.questions.isNotEmpty()) {
            job.log("needs input: " + p.questions.joinToString("; ") { it.message.orEmpty() })
            job.touch(Job.NEEDS_INPUT)
            notify(job)
        } else {
            job.touch(Job.QUEUED)
            queued.incrementAndGet()
            queue.send(job.id)
        }
    }

    private suspend fun worker() {
        for (jid in queue) {
            queued.decrementAndGet()
            val job = jobs[jid] ?: continue
            if (job.state != Job.QUEUED) continue
            try {
                working(job, WORK_SLICING) {
                    sliceLock.withLock {
                        val d = scope.async { slice(job) }
                        job.tasks += d
                        d.await()
                    }
                }
            } catch (e: SliceError) {
                failSlice(job, e)
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()   // the store is closing: stop
                continue                                   // the job was deleted
            } catch (e: Throwable) {
                job.error = JobError("internal", "Something went wrong preparing this model.", e.toString())
                job.log("internal error: $e")
                job.touch(Job.FAILED)
            }
            notify(job)
        }
    }

    private fun failSlice(job: LJob, e: SliceError) {
        job.error = JobError(e.code, e.message, e.detail.takeLast(4000))
        job.log("slice failed: ${e.code}: ${e.message}\n${e.detail}")
        job.touch(Job.FAILED)
    }

    private suspend fun slice(job: LJob) {
        job.touch(Job.SLICING)
        // Progress: preparing the model 0-15 %, the slicer 15-96 %, checks and preview to 100 %.
        fun progress(pct: Int, text: String) { job.progress = pct.coerceIn(0, 100); job.progressText = text }
        progress(0, "Preparing the model")
        val a = job.analysisObj!!
        val p = job.planObj!!
        val plan = job.plan!!
        val heads = job.heads
        val mapping = p.mapping()
        val headColours = heads.map { it.colour }
        val prepared = File(job.dir, "prepared.3mf")
        val report = withContext(io) {
            Preprocess.preprocess(File(job.dir, job.source), prepared, mapping, headColours, plan.filamentPresets, p.scale, a.printableAreaCentre) { f ->
                progress((f * 15).toInt(), "Preparing the model")
            }
        }
        for (line in report) job.log("preprocess: $line")
        progress(15, "Starting the slicer")
        val out = File(job.dir, "out")
        withContext(io) { if (out.exists()) out.deleteRecursively() }
        val idx = withContext(io) { index }
        val creator = if (job.keepCreator) Profiles.sanitiseCreator(a.creatorSettings) else null
        if (!creator.isNullOrEmpty()) {
            job.log("creator settings: " + creator.toSortedMap().entries.joinToString(", ") { "${it.key}=${it.value}" })
        }
        var res: SliceOutput? = null
        for (attempt in 0 until 3) {
            val prof = withContext(io) {
                Profiles.writeJobProfiles(idx, File(job.dir, "profiles"), plan.processPreset!!, plan.filamentPresets,
                    creator, config.bedType, job.combine)
            }
            try {
                res = runEngine(prof, prepared, out, job.combine) { pct, text ->
                    progress(15 + pct * 81 / 100, text.ifBlank { "Slicing" })
                }
                break
            } catch (e: SliceError) {
                val bad = e.invalidKeys.filter { !creator.isNullOrEmpty() && it in creator }
                if (attempt == 2 || bad.isEmpty()) throw e
                for (k in bad) creator!!.remove(k)
                job.log("slicer rejected creator settings ${bad.joinToString(", ", "[", "]") { "'$it'" }}; dropped them (U1 defaults used) and retrying")
                withContext(io) { out.deleteRecursively() }
            }
        }
        val r = res!!
        job.log("slicer: " + r.command.joinToString(" "))
        job.log("slicer log tail:\n" + r.logTail)
        progress(97, "Checking the G-code and adding the preview")
        val parts = withContext(io) { Preprocess.countParts(r.gcode) }
        val expected = job.expectedParts
        if (parts != null && expected != null && expected != 0 && parts < expected) {
            throw SliceError(
                "parts_missing",
                "The slicer left out ${expected - parts} of $expected parts (probably outside the bed). Nothing was sent to the printer.",
                "expected $expected parts, G-code has $parts",
            )
        }
        if (parts != null) job.log("parts check: $parts of ${expected?.takeIf { it != 0 } ?: parts} parts in the G-code")
        val preview = if (job.combine) {
            val imgs = job.plates.orEmpty().map { plateImage(job, it) }
            withContext(io) { Thumbnails.collage(codec, imgs.filterNotNull()) }
        } else {
            withContext(io) { Thumbnails.makePreview(codec, File(job.dir, job.source), prepared, headColours) }
        }
        val safe = Regex("[^A-Za-z0-9._-]+").replace(job.name, "_").trim('_').take(60).ifEmpty { "model" }
        val gname = "${safe}_${job.id.replace("_", "")}.gcode"
        val final = File(job.dir, gname)
        withContext(io) {
            File(job.dir, "thumbnail.png").writeBytes(codec.encode(preview))
            Thumbnails.inject(codec, r.gcode, preview)
            if (final.exists()) final.delete()
            if (!r.gcode.renameTo(final)) { r.gcode.copyTo(final, overwrite = true); r.gcode.delete() }
        }
        val used = r.filamentG.withIndex().filter { it.value > 0 }.map { it.index }.ifEmpty { mapping.values.toSortedSet().toList() }
        job.result = JobResult(
            gcodeName = gname,
            gcodeBytes = final.length(),
            estimateS = r.estimateS.toLong(),
            estimateText = r.estimateText,
            filamentG = r.filamentG.map { Py.round(it, 1) },
            toolheadsUsed = used,
            layerCount = r.layerCount,
            startOptions = START_OPTIONS,
        )
        job.log("sliced: ${r.estimateText}, ${Py.f(r.filamentG.sum(), 1)} g, toolheads ${Py.list(used)}")
        job.touch(Job.SLICED)
    }

    private fun notify(job: LJob) {
        if (job.deleted || job.state !in NOTIFY_STATES) return
        runCatching { onEvent(job.toApi()) }
    }

    private suspend fun janitor() {
        while (true) {
            delay(300_000)
            cleanupExpired()
        }
    }

    private fun cleanupExpired() {
        val cutoff = clock() - config.jobTtlMin * 60_000L
        for (job in jobs.values.toList()) {
            if (job.createdTs < cutoff && job.state != Job.SLICING && job.state != Job.QUEUED) deleteJob(job)
        }
    }

    private suspend fun plateImage(job: LJob, n: Int): File? {
        val full = ensureFull(job) ?: return null
        val valid = full.plateDetails.map { it.plate }.toSet().ifEmpty { setOf(1) }
        if (n !in valid) return null
        val out = File(job.dir, "plates/$n.png")
        if (out.exists()) return out
        val input = File(job.dir, "input.3mf")
        // Fast path: the project's own plate image (what select_plates + make_preview end up using).
        withContext(io) { Thumbnails.fromPlateImage(codec, input, n) }?.let { img ->
            return withContext(io) { out.parentFile?.mkdirs(); out.writeBytes(codec.encode(img)); out }
        }
        // No usable image: build the plate's own project and draw the mesh. That reads the whole
        // model XML (tens of MB for big projects), so only one runs at a time.
        return previewLock.withLock {
            if (out.exists()) return@withLock out
            withContext(io) {
                out.parentFile?.mkdirs()
                var src = input
                if (full.plates > 1) {
                    val tmp = File(job.dir, "plates/$n.3mf")
                    Preprocess.selectPlates(src, tmp, listOf(n), full.printableAreaCentre)
                    src = tmp
                }
                val img = Thumbnails.makePreview(codec, src, src, full.palette.map { it.colour })
                out.writeBytes(codec.encode(img))
                File(job.dir, "plates/$n.3mf").delete()
                out
            }
        }
    }

    /** Reloads job directories after an app restart (the backend lost its jobs instead). */
    private suspend fun restore() {
        val dirs = withContext(io) { jobsDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.lastModified() } ?: emptyList() }
        val cutoff = clock() - config.jobTtlMin * 60_000L
        for (d in dirs) {
            val st = runCatching { AppJson.decodeFromString(PersistedJob.serializer(), File(d, "state.json").readText()) }.getOrNull()
            val pub = runCatching { Job.parse(File(d, "job.json").readText()) }.getOrNull()
            if (st == null || pub == null || st.id != d.name || st.createdTs < cutoff) {
                withContext(io) { d.deleteRecursively() }
                continue
            }
            val job = LJob(st.id, st.name, d, st.printerState, st.keepCreatorSettings, pub.createdAt ?: nowIso(), st.createdTs)
            st.overrides.forEach { (k, v) -> k.toIntOrNull()?.let { job.overrides[it] = v } }
            st.accepted.forEach { (k, v) -> k.toIntOrNull()?.let { job.accepted[it] = v } }
            job.scaleAccepted = st.scaleAccepted
            job.plates = st.plates
            job.combine = st.combine
            job.expectedParts = st.expectedParts
            job.source = st.source
            job.state = pub.state
            job.updatedAt = pub.updatedAt ?: job.createdAt
            job.analysis = pub.analysis
            job.plan = pub.plan
            job.questions = pub.questions
            job.result = pub.result
            job.error = pub.error
            job.restored = true
            jobs[job.id] = job
            if (job.state !in Job.TERMINAL_STATES) {
                job.log("app restarted: carrying on")
                job.priorEstimates = pub.questions.firstOrNull { it.kind == Question.CHOOSE_PLATES }?.estimates
                job.restored = false
                job.questions = emptyList()
                job.result = null
                job.error = null
                job.touch(Job.ANALYSING)
                job.tasks += scope.launch { analyse(job) }
            }
        }
    }

    private fun newId(): String {
        while (true) {
            val b = ByteArray(4).also { random.nextBytes(it) }
            val id = ID_PREFIX + b.joinToString("") { "%02x".format(it) }
            if (id !in jobs && !File(jobsDir, id).exists()) return id
        }
    }

    companion object {
        const val WORK_READING = "Reading"
        const val WORK_ESTIMATING = "Working out print times for"
        const val WORK_SLICING = "Slicing"
        const val WORK_PREPARING = "Preparing"

        /** Local job ids: "jp_" + 8 hex (the backend uses "j_"), so the app can tell where a job lives. */
        const val ID_PREFIX = "jp_"
        const val NOT_FOUND = "Job not found. It may have expired; send the model again."
        private val NOTIFY_STATES = setOf(Job.NEEDS_INPUT, Job.SLICED, Job.FAILED, Job.REJECTED)

        val START_OPTIONS: JsonObject = buildJsonObject {
            put("map_table", JsonArray((0 until 4).map { JsonArray(listOf(JsonPrimitive(it), JsonPrimitive(it))) }))
            put("bed_level", 1)
            put("flow_calibrate", 0)
            put("time_lapse_camera", 0)
        }

        /** notify.py's texts: (title words, extra) for a state worth a notification, else null. */
        fun notificationText(job: Job): String? {
            val words = when (job.state) {
                Job.NEEDS_INPUT -> "Needs your input"
                Job.SLICED -> "Sliced and ready to send"
                Job.FAILED -> "Slicing failed"
                Job.REJECTED -> "Can't print this file"
                else -> return null
            }
            val extra = if (job.state == Job.SLICED) job.result?.estimateText.orEmpty() else job.error?.message.orEmpty()
            return words + if (extra.isNotEmpty()) " · $extra" else ""
        }

        /** 'Peppermint%20Star%20Tree.3mf;filename*=utf-8''Pepp' -> 'Peppermint Star Tree'. */
        fun cleanName(filename: String?): String {
            var n = (filename ?: "").split(";")[0].trim().trim('"')
            if ("%" in n) n = unquote(n)
            n = n.replace("\\", "/").trimEnd('/').substringAfterLast('/')
            n = Regex("\\.3mf$", RegexOption.IGNORE_CASE).replace(n, "").trim()
            return n.ifEmpty { "model" }
        }

        /** urllib.parse.unquote: %XX as UTF-8 (invalid sequences become U+FFFD), '+' left alone. */
        private fun unquote(s: String): String {
            val out = java.io.ByteArrayOutputStream()
            var i = 0
            val bytes = s.toByteArray(Charsets.UTF_8)
            while (i < bytes.size) {
                val b = bytes[i]
                if (b == '%'.code.toByte() && i + 2 < bytes.size) {
                    val h = Character.digit(bytes[i + 1].toInt(), 16)
                    val l = Character.digit(bytes[i + 2].toInt(), 16)
                    if (h >= 0 && l >= 0) { out.write(h * 16 + l); i += 3; continue }
                }
                out.write(b.toInt()); i++
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}
