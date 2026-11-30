package com.u1bridge.app.local.engine
import java.io.File
/**
 * One slicer run (see SlicerEngines.kt for the contract). [filamentColours]: the toolhead colours,
 * passed as --filament-colour so the slicer rebuilds the flush matrix for all toolheads.
 */
data class EngineRequest(val model: File, val machine: File, val process: File, val filaments: List<File>, val outDir: File, val arrange: Boolean, val timeoutS: Int = 900,
                         val filamentColours: List<String> = emptyList(),
                         /** Called with overall progress 0-100 and the slicer's current stage (may be on any thread). */
                         val onProgress: ((Int, String) -> Unit)? = null)
data class EngineResult(val exitCode: Int, val gcode: File?, val message: String, val invalidKeys: List<String>, val log: String)
interface SlicerEngine { val version: String; fun available(): Boolean; suspend fun slice(req: EngineRequest): EngineResult }
