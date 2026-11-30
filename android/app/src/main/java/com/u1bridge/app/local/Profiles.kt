package com.u1bridge.app.local

import com.u1bridge.app.data.AppJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.security.MessageDigest

/** Where the vendor profiles come from: app assets on the phone, a directory in JVM tests. */
interface ProfileSource {
    /** Paths relative to the vendor root ("filament/Generic PLA.json") of every *.json under [sub], recursively. */
    fun list(sub: String): List<String>
    fun read(path: String): ByteArray
}

class DirProfileSource(private val root: File) : ProfileSource {
    override fun list(sub: String): List<String> {
        val dir = File(root, sub)
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown().filter { it.isFile && it.name.endsWith(".json") }
            .map { it.relativeTo(root).invariantSeparatorsPath }.toList()
    }

    override fun read(path: String): ByteArray = File(root, path).readBytes()
}

/** Port of profiles.ProfileIndex. */
class ProfileIndex(
    val byName: Map<String, JsonObject>,
    val filaments: Map<String, String>,                 // normalised base name -> preset name (compatible with the machine)
    val processes: List<Triple<Double, String, String>>, // (layer_height, label, name), sorted
    val machine: String,
    val bundleHash: String,
)

/**
 * Port of backend/app/profiles.py: index the vendor profiles, pick presets, write flattened JSON for
 * the slicer.
 *
 * CLI quirks handled here (found in spikes/01-headless-slicing):
 *  * the fork's CLI ignores `inherits`, so presets are flattened;
 *  * a flattened "User" preset is checked for compatibility via its `inherits` name, so `inherits`
 *    is set to the system preset it came from;
 *  * `wipe_tower_filament` in a process JSON crashed v2.4.1, so it is dropped;
 *  * filament presets must have unique names per slot or the prime tower is disabled (#1119).
 */
object Profiles {
    private val PROCESS_RE = Regex("^(\\d+\\.\\d+)mm (.+) @Snapmaker U1 \\((\\d\\.\\d) nozzle\\)$")
    private val NOZZLE_RE = Regex("\\((\\d\\.\\d) nozzle\\)")
    private val U1_SUFFIX = Regex("\\s*@U1.*$")
    private val WS = Regex("\\s+")
    private val PRETTY1 = Json { prettyPrint = true; prettyPrintIndent = " " }

    /** 'Snapmaker PLA Matte @U1' / 'Generic ASA @U1 0.4 nozzle' -> 'snapmaker pla matte'. */
    fun base(name: String): String = WS.replace(U1_SUFFIX.replace(name, ""), " ").trim().lowercase()

    private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun strList(e: JsonElement?): List<String> =
        (e as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: emptyList()

    /** Python's sorted() of Path objects compares path parts, not the whole string. */
    private val PATH_ORDER = Comparator<String> { a, b ->
        val pa = a.split('/'); val pb = b.split('/')
        for (i in 0 until minOf(pa.size, pb.size)) {
            val c = pa[i].compareTo(pb[i])
            if (c != 0) return@Comparator c
        }
        pa.size - pb.size
    }

    fun loadIndex(source: ProfileSource, machine: String): ProfileIndex {
        val byName = LinkedHashMap<String, JsonObject>()
        val h = MessageDigest.getInstance("SHA-256")
        for (sub in listOf("machine", "process", "filament")) {
            for (f in source.list(sub).sortedWith(PATH_ORDER)) {
                val raw = source.read(f)
                h.update(raw)
                val data = try {
                    var text = String(raw, Charsets.UTF_8)
                    if (text.startsWith("﻿")) text = text.substring(1)
                    AppJson.parseToJsonElement(text) as? JsonObject
                } catch (e: Exception) {
                    null
                } ?: continue
                val name = str(data["name"]) ?: continue
                val prev = byName[name]
                // Names collide across printers (e.g. several "Generic PLA"): keep the U1-compatible one.
                if (prev == null || (machine in strList(data["compatible_printers"]) && machine !in strList(prev["compatible_printers"]))) {
                    byName[name] = data
                }
            }
        }
        val nozzleS = NOZZLE_RE.find(machine)?.groupValues?.get(1) ?: "0.4"
        val filaments = LinkedHashMap<String, String>()
        for ((name, d) in byName) {
            if (str(d["type"]) != "filament" || str(d["instantiation"]) != "true") continue
            if (machine !in strList(d["compatible_printers"])) continue
            val b = base(name)
            // prefer the plain name over '... @U1 0.4 nozzle' duplicates
            if (b !in filaments || name.length < filaments.getValue(b).length) filaments[b] = name
        }
        val processes = mutableListOf<Triple<Double, String, String>>()
        for ((name, d) in byName) {
            val m = PROCESS_RE.find(name) ?: continue
            val inst = if (d.containsKey("instantiation")) str(d["instantiation"]) else "true"
            if (inst == "true" && m.groupValues[3] == nozzleS) {
                processes.add(Triple(m.groupValues[1].toDouble(), m.groupValues[2], name))
            }
        }
        processes.sortWith(compareBy<Triple<Double, String, String>> { it.first }.thenBy { it.second }.thenBy { it.third })
        val hex = h.digest().joinToString("") { "%02x".format(it) }
        return ProfileIndex(byName, filaments, processes, machine, hex.take(12))
    }

    /** Flatten a preset's inherits chain; mark it as a User preset that inherits from its own name. */
    fun resolve(idx: ProfileIndex, name: String): LinkedHashMap<String, JsonElement> {
        val seen = mutableListOf<String>()
        var node = idx.byName[name] ?: throw NoSuchElementException(name)
        val chain = mutableListOf(node)
        while (true) {
            val parent = str(node["inherits"])?.takeIf { it.isNotEmpty() } ?: break
            if (parent in seen || parent !in idx.byName) break
            seen.add(parent)
            node = idx.byName.getValue(parent)
            chain.add(node)
        }
        val flat = LinkedHashMap<String, JsonElement>()
        for (n in chain.reversed()) for ((k, v) in n) if (k != "inherits") flat[k] = v
        flat["from"] = JsonPrimitive("User")
        flat["inherits"] = JsonPrimitive(name)
        flat.remove("instantiation")
        return flat
    }

    fun pickProcess(idx: ProfileIndex, creatorLayerHeight: Double?): String {
        if (idx.processes.isEmpty()) throw IllegalStateException("no U1 process presets found")
        val target = creatorLayerHeight?.takeIf { it != 0.0 } ?: 0.2
        fun rank(label: String) = when (label) { "Standard" -> 0; "High Quality" -> 1; else -> 2 }
        return idx.processes.minWith(compareBy<Triple<Double, String, String>> { kotlin.math.abs(it.first - target) }.thenBy { rank(it.second) }).third
    }

    /** Snapmaker Orca's own rule: '<vendor> <type> <sub_type>' -> '<...> @U1'. Fall back to Generic. */
    fun pickFilament(idx: ProfileIndex, head: Head): String {
        val t = head.type.ifEmpty { "PLA" }
        val cands = mutableListOf<String>()
        if (head.vendor.isNotEmpty()) {
            if (head.subType.isNotEmpty()) cands.add("${head.vendor} $t ${head.subType}")
            cands.add("${head.vendor} $t")
        }
        if (head.subType.isNotEmpty()) cands.add("Generic $t ${head.subType}")
        cands += listOf("Generic $t", "Generic PLA")
        for (c in cands) {
            idx.filaments[WS.replace(c, " ").trim().lowercase()]?.let { return it }
        }
        return idx.filaments.values.first()
    }

    /** Drop creator values that mean 'auto' in Bambu Studio but are invalid in Snapmaker Orca. */
    fun sanitiseCreator(creator: Map<String, String>): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in creator) {
            val num = v.trim().toDoubleOrNull()
            if (num != null && num < 0 && (k.endsWith("_count") || k.endsWith("_layers") || k == "wall_loops")) continue
            if (k in setOf("support_air_filtration", "support_chamber_temp_control", "support_object_skip_flush")) continue
            out[k] = v
        }
        return out
    }

    data class JobProfiles(val machine: File, val process: File, val filaments: List<File>)

    fun writeJobProfiles(
        idx: ProfileIndex, outDir: File, processName: String, filamentNames: List<String>,
        creator: Map<String, String>?, bedType: String, arrange: Boolean = false,
    ): JobProfiles {
        outDir.mkdirs()
        val machine = resolve(idx, idx.machine)
        val mpath = File(outDir, "machine.json")
        mpath.writeText(PRETTY1.encodeToString(JsonObject.serializer(), JsonObject(machine)))

        val proc = resolve(idx, processName)
        proc.remove("wipe_tower_filament")
        if (!creator.isNullOrEmpty()) for ((k, v) in creator) proc[k] = JsonPrimitive(v)
        proc["curr_bed_type"] = JsonPrimitive(bedType)
        if (arrange) {
            // Auto-arrange doesn't reserve room for the prime tower at its default spot; pin it to the
            // back-right corner, which the arranger then avoids (spike: Skadis, 7 parts from 3 plates).
            proc["wipe_tower_x"] = JsonArray(listOf(JsonPrimitive("235")))
            proc["wipe_tower_y"] = JsonArray(listOf(JsonPrimitive("220")))
        }
        val ppath = File(outDir, "process.json")
        ppath.writeText(PRETTY1.encodeToString(JsonObject.serializer(), JsonObject(proc)))

        val fpaths = mutableListOf<File>()
        val seen = HashMap<String, Int>()
        filamentNames.forEachIndexed { i, n ->
            val f = resolve(idx, n)
            seen[n] = (seen[n] ?: 0) + 1
            if (seen.getValue(n) > 1) f["name"] = JsonPrimitive("$n T$i")     // unique per slot (fork issue #1119)
            val p = File(outDir, "filament_T$i.json")
            p.writeText(PRETTY1.encodeToString(JsonObject.serializer(), JsonObject(f)))
            fpaths.add(p)
        }
        return JobProfiles(mpath, ppath, fpaths)
    }
}
