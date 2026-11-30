package com.u1bridge.app.local

/**
 * The on-phone slicer's settings: the defaults of backend/app/config.py (no environment here).
 * Only things that make sense on the phone are kept (no secret, ntfy, Orca binary path).
 */
data class LocalConfig(
    val sliceTimeoutS: Int = 900,          // config.py has 300 for the server; the engine interface defaults to 900
    val jobTtlMin: Int = 180,
    val maxUploadMb: Int = 200,
    val bedMm: Double = 270.0,
    val bedMarginMm: Double = 5.0,
    val okDeltaE: Double = 10.0,
    val closeDeltaE: Double = 25.0,
    val machinePreset: String = "Snapmaker U1 (0.4 nozzle)",
    val nozzleMm: Double = 0.4,
    val bedType: String = "Textured PEI Plate",
    // Projects whose meshes unpack to more than this get plate estimates one plate at a time (phone only).
    val estimateMaxMeshBytes: Long = 150_000_000L,
)
