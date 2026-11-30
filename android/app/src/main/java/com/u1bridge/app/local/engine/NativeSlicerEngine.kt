package com.u1bridge.app.local.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * The phone slicing engine: Snapmaker Orca 2.4.2's own command-line slicer, cross-compiled for
 * Android (engine/ in the repo). It ships in the APK as lib/arm64-v8a/libu1slice.so — an
 * executable named like a library, because the app's native-library directory is the only place
 * Android (10+) lets an app run its own binaries from.
 *
 * Each slice runs it as a child process with exactly the arguments the backend used
 * (backend/app/slicer.py run_orca), so a crash or out-of-memory can't take the app down, a stuck
 * slice can be killed, and all memory is returned when it exits. Result mapping (crash, error
 * codes, footer parsing) is done by the job store, as for the backend.
 */
class NativeSlicerEngine(private val context: Context) : SlicerEngine {

    override val version: String = "Snapmaker Orca 2.4.2 (on phone)"

    private val binary: File get() = File(context.applicationInfo.nativeLibraryDir, "libu1slice.so")

    override fun available(): Boolean = binary.isFile

    override suspend fun slice(req: EngineRequest): EngineResult = withContext(Dispatchers.IO) {
        req.outDir.mkdirs()
        val tmp = File(context.cacheDir, "engine-tmp").apply { deleteRecursively(); mkdirs() }
        val cmd = buildList {
            add(binary.absolutePath)
            addAll(listOf("--debug", "2", "--allow-newer-file"))
            if (req.arrange) addAll(listOf("--arrange", "1"))
            // Makes the slicer rebuild the flush matrix for all toolheads from these colours; the
            // project's own matrix can be too small (fewer colours) and isn't remapped to toolheads.
            if (req.filamentColours.isNotEmpty()) addAll(listOf("--filament-colour", req.filamentColours.joinToString(";")))
            addAll(listOf("--slice", "0",
                "--load-settings", "${req.machine.absolutePath};${req.process.absolutePath}",
                "--load-filaments", req.filaments.joinToString(";") { it.absolutePath },
                "--outputdir", req.outDir.absolutePath,
                req.model.absolutePath))
        }
        val logFile = File(req.outDir, "engine.log")
        val pb = ProcessBuilder(cmd).directory(req.outDir).redirectErrorStream(true).redirectOutput(logFile)
        pb.environment()["U1_RESOURCES_DIR"] = resourcesDir().absolutePath
        pb.environment()["TMPDIR"] = tmp.absolutePath
        val proc = pb.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(req.timeoutS.toLong())
        var timedOut = false
        val progress = ProgressReader(logFile, req.onProgress)
        try {
            while (!proc.waitFor(250, TimeUnit.MILLISECONDS)) {
                coroutineContext.ensureActive()            // job cancelled -> finally kills the child
                if (System.nanoTime() > deadline) { timedOut = true; break }
                progress.poll()
            }
        } finally {
            if (proc.isAlive) {
                proc.destroyForcibly()
                proc.waitFor(10, TimeUnit.SECONDS)
            }
            tmp.deleteRecursively()
        }
        val log = if (logFile.isFile) logFile.readText() else ""
        if (timedOut) {
            return@withContext EngineResult(TIMEOUT, null,
                "Slicing took longer than ${req.timeoutS / 60} minutes and was stopped.", emptyList(), log)
        }
        val code = proc.exitValue()
        val gcode = req.outDir.listFiles { f -> f.name.startsWith("plate_") && f.name.endsWith(".gcode") }
            ?.minByOrNull { it.name }
        // Android's low-memory killer sends SIGKILL (137); the allocator aborts (134) with this text.
        val outOfMemory = code == 137 || "u1slice: out of memory" in log || "error desc=Out of memory" in log
        val message = when {
            outOfMemory -> "The phone ran out of memory slicing this model. Close other apps and try again, " +
                "or slice it on your slicing server."
            else -> ""                                     // the store reads result.json / maps crashes
        }
        EngineResult(if (outOfMemory) OUT_OF_MEMORY else code, gcode, message, invalidKeys(log), log)
    }

    /** The engine's resources/ folder (Snapmaker profiles), unpacked from assets once per install. */
    private fun resourcesDir(): File {
        val root = File(context.filesDir, "engine")
        val res = File(root, "resources")
        val stamp = File(root, "resources.version")
        val want = context.packageManager.getPackageInfo(context.packageName, 0).let { "${it.longVersionCode}-${it.lastUpdateTime}" }
        synchronized(LOCK) {
            if (!res.isDirectory || !stamp.isFile || stamp.readText() != want) {
                res.deleteRecursively()
                copyAssetDir("engine/resources", res)
                stamp.writeText(want)
            }
        }
        return res
    }

    private fun copyAssetDir(path: String, dest: File) {
        val children = context.assets.list(path).orEmpty()
        if (children.isEmpty()) {
            dest.parentFile?.mkdirs()
            context.assets.open(path).use { input -> dest.outputStream().use { input.copyTo(it) } }
            return
        }
        dest.mkdirs()
        for (c in children) copyAssetDir("$path/$c", File(dest, c))
    }

    /**
     * Follows the engine's output for the progress lines added by engine/patches/0002:
     * `U1PLATE <n> <total>` when a plate starts, `U1PROGRESS <percent> <stage>` as it goes.
     * Overall progress spreads the plates evenly over 0-100.
     */
    internal class ProgressReader(private val file: File, private val onProgress: ((Int, String) -> Unit)?) {
        private var offset = 0L
        private var partial = StringBuilder()
        private var plate = 1
        private var plates = 1
        private var last = -1

        fun poll() {
            if (onProgress == null || !file.isFile) return
            val len = file.length()
            if (len <= offset) return
            java.io.RandomAccessFile(file, "r").use { f ->
                f.seek(offset)
                val buf = ByteArray(minOf(len - offset, 1L shl 20).toInt())
                f.readFully(buf)
                offset += buf.size
                partial.append(String(buf, Charsets.UTF_8))
            }
            var nl = partial.indexOf("\n")
            while (nl >= 0) {
                line(partial.substring(0, nl))
                partial.delete(0, nl + 1)
                nl = partial.indexOf("\n")
            }
            if (partial.length > 64 * 1024) partial.setLength(0)   // a huge log line without newline
        }

        internal fun line(l: String) {
            when {
                l.startsWith("U1PLATE ") -> l.split(' ').let { p ->
                    plate = p.getOrNull(1)?.toIntOrNull() ?: plate
                    plates = (p.getOrNull(2)?.toIntOrNull() ?: plates).coerceAtLeast(1)
                }
                l.startsWith("U1PROGRESS ") -> {
                    val rest = l.removePrefix("U1PROGRESS ")
                    val pct = rest.substringBefore(' ').toIntOrNull()?.coerceIn(0, 100) ?: return
                    val text = rest.substringAfter(' ', "").trim()
                    val overall = (((plate - 1).coerceAtLeast(0) * 100 + pct) / plates).coerceIn(0, 100)
                    if (overall < last) return                      // never go backwards
                    last = overall
                    onProgress?.invoke(overall, if (plates > 1) "Plate $plate of $plates: $text" else text)
                }
            }
        }
    }

    companion object {
        const val TIMEOUT = -2
        const val OUT_OF_MEMORY = -3
        private val LOCK = Any()
        private val INVALID_RE = Regex("^([a-z0-9_]+): .*(?:not in range|invalid|not valid)", RegexOption.MULTILINE)

        /** Keys the CLI's validator rejected (same rule as backend/app/slicer.py invalid_keys). */
        fun invalidKeys(log: String): List<String> {
            val marker = "Param values in 3mf/config error"
            if (marker !in log) return emptyList()
            return INVALID_RE.findAll(log.substringAfter(marker)).map { it.groupValues[1] }.toList()
        }
    }
}
