package com.u1bridge.app.local.engine

import android.content.Context
import android.util.Log
import com.u1bridge.app.BuildConfig

/**
 * Chooses the engine for the on-phone slicer.
 *
 * Engine contract (what [com.u1bridge.app.local.LocalJobStore] passes and expects; it mirrors
 * backend/app/slicer.py run_orca, i.e. `orca --slice 0 [--arrange 1] --load-settings machine;process
 * --load-filaments f0;f1;f2;f3 --outputdir outDir model`):
 *  - `model`: the preprocessed project 3MF (`prepared.3mf`), already remapped so project filament k
 *    prints on toolhead k-1 and with exactly 4 filaments.
 *  - `machine`, `process`: flattened JSON presets (no `inherits` chain to resolve; `from` = "User",
 *    `inherits` = the system preset's own name). `filaments`: always 4 files, filament_T0..T3.json.
 *  - `arrange`: true = re-arrange all objects on the bed (`--arrange 1`), used when several plates
 *    are combined; false = keep the positions.
 *  - `outDir`: exists or may be created; slice EVERY plate of the model and write `plate_<n>.gcode`
 *    per plate (n = 1-based plate number), with Orca's usual header/footer comments
 *    ("; HEADER_BLOCK_END", "; estimated printing time (normal mode) = …", "; filament used [g] = …",
 *    "; total layers count = …", "; total filament change = …") and EXCLUDE_OBJECT_DEFINE labels.
 *    Optionally also the CLI's `result.json` ({"return_code", "error_string"}).
 *  - Return `exitCode` 0 on success with `gcode` = the first plate's file. On a slicer-reported
 *    error return the CLI's return code (e.g. -50 nothing on the bed, -17 preset mismatch) and the
 *    error string in `message`; on a native crash 139 (or -11) with an empty message. `invalidKeys`:
 *    config keys the validator rejected ("Param values in 3mf/config error" block); the job retries
 *    without those creator settings. `log`: the full slicer log (stored as slicer.log).
 *  - Honour `timeoutS` and coroutine cancellation where possible (the job also times out).
 */
class SlicerEngines(private val context: Context, private val useFake: () -> Boolean) {
    private val fake by lazy { FakeSlicerEngine() }
    private val native: SlicerEngine by lazy { loadNative() ?: UnavailableSlicerEngine }

    /** The fake engine is only selectable in debug builds. */
    fun current(): SlicerEngine = if (BuildConfig.DEBUG && useFake()) fake else native

    /**
     * The native engine is added separately as `com.u1bridge.app.local.engine.NativeSlicerEngine`
     * with a (Context) or no-arg constructor; it is looked up by name so this compiles without it.
     */
    private fun loadNative(): SlicerEngine? = try {
        val cls = Class.forName("com.u1bridge.app.local.engine.NativeSlicerEngine")
        val e = runCatching { cls.getConstructor(Context::class.java).newInstance(context.applicationContext) }
            .getOrElse { cls.getConstructor().newInstance() }
        e as SlicerEngine
    } catch (e: ClassNotFoundException) {
        null
    } catch (e: Throwable) {
        Log.w("SlicerEngines", "couldn't create the native slicer engine", e)
        null
    }
}

/** Used until the native engine is part of the build: never slices. */
object UnavailableSlicerEngine : SlicerEngine {
    override val version: String = "none"
    override fun available(): Boolean = false
    override suspend fun slice(req: EngineRequest): EngineResult =
        EngineResult(-1, null, "This build has no slicer engine.", emptyList(), "")
}
