package com.mobilethermo.physics

import org.json.JSONObject
import java.util.Locale

/**
 * Hardware acoustic & thermal geometry profile for a smartphone model.
 *
 * - [acousticPathLengthM]: Effective airborne speaker-to-mic path length L (m) entering
 *   Cramer's phase sensitivity S_phi = (2*pi*f0*L / c0^2) * (dc/dT). Stereo phones with
 *   top + bottom speakers span the full chassis length (~height - 1.2 cm), while mono
 *   bottom-speaker phones span the short bottom-edge spacing (~3.0-3.2 cm).
 * - [thermalRthKPerW]: Nominal chassis-to-ambient thermal resistance R_th (K/W) based on
 *   frame/back material and vapor-chamber class.
 * - [thermalTauSec]: Nominal thermal time constant tau (s) based on device mass & battery size.
 */
data class DeviceHardwareProfile(
    val id: String,
    val displayName: String,
    val shortLabel: String,
    val brand: String,
    val acousticPathLengthM: Double,
    val thermalRthKPerW: Double,
    val thermalTauSec: Double,
    val hasDualSpeakers: Boolean
) {
    val specSummary: String
        get() {
            val layout = if (hasDualSpeakers) "STEREO" else "MONO"
            return String.format(
                Locale.US,
                "%.1f cm · %s · %.1f K/W",
                acousticPathLengthM * 100.0,
                layout,
                thermalRthKPerW
            )
        }

    /** Precomputed lowercase search haystack to avoid per-keystroke allocations across 4,900+ profiles. */
    val searchHaystack: String = "$brand $displayName $shortLabel".lowercase(Locale.US)
}

object DeviceHardwareCatalog {

    const val DEFAULT_PROFILE_ID = "redmi_note_13"

    /**
     * Compact built-in offline catalog of the most popular Android smartphones.
     * When internet is available, [com.mobilethermo.engine.PhoneCatalogRepository] downloads
     * the full 4,900+ device catalog from GitHub (`hardware/phone_profiles.json`) and merges
     * it into the searchable in-app picker.
     */
    val builtInProfiles: List<DeviceHardwareProfile> = listOf(
        DeviceHardwareProfile(
            id = "redmi_note_13",
            displayName = "Redmi Note 13",
            shortLabel = "NOTE 13",
            brand = "Xiaomi",
            acousticPathLengthM = 0.150,
            thermalRthKPerW = 4.6,
            thermalTauSec = 920.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "xiaomi_redmi_note_13_pro_5g",
            displayName = "Redmi Note 13 Pro 5G",
            shortLabel = "NOTE 13 PRO",
            brand = "Xiaomi",
            acousticPathLengthM = 0.149,
            thermalRthKPerW = 4.3,
            thermalTauSec = 841.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "xiaomi_redmi_note_14_pro_5g",
            displayName = "Redmi Note 14 Pro 5G",
            shortLabel = "NOTE 14 PRO",
            brand = "Xiaomi",
            acousticPathLengthM = 0.150,
            thermalRthKPerW = 4.6,
            thermalTauSec = 850.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "xiaomi_poco_x6_pro_5g",
            displayName = "POCO X6 Pro 5G",
            shortLabel = "POCO X6 PRO",
            brand = "Xiaomi",
            acousticPathLengthM = 0.148,
            thermalRthKPerW = 4.6,
            thermalTauSec = 838.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "xiaomi_14",
            displayName = "Xiaomi 14",
            shortLabel = "XIAOMI 14",
            brand = "Xiaomi",
            acousticPathLengthM = 0.141,
            thermalRthKPerW = 3.9,
            thermalTauSec = 859.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "samsung_galaxy_s24_ultra",
            displayName = "Galaxy S24 Ultra",
            shortLabel = "S24 ULTRA",
            brand = "Samsung",
            acousticPathLengthM = 0.150,
            thermalRthKPerW = 3.6,
            thermalTauSec = 976.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "samsung_galaxy_s25_ultra",
            displayName = "Galaxy S25 Ultra",
            shortLabel = "S25 ULTRA",
            brand = "Samsung",
            acousticPathLengthM = 0.151,
            thermalRthKPerW = 3.6,
            thermalTauSec = 934.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "samsung_galaxy_a55_5g",
            displayName = "Galaxy A55 5G",
            shortLabel = "A55 5G",
            brand = "Samsung",
            acousticPathLengthM = 0.149,
            thermalRthKPerW = 3.9,
            thermalTauSec = 919.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "google_pixel_9_pro",
            displayName = "Pixel 9 Pro",
            shortLabel = "PIXEL 9 PRO",
            brand = "Google",
            acousticPathLengthM = 0.141,
            thermalRthKPerW = 3.9,
            thermalTauSec = 877.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "oneplus_13",
            displayName = "OnePlus 13",
            shortLabel = "OP 13",
            brand = "OnePlus",
            acousticPathLengthM = 0.151,
            thermalRthKPerW = 3.9,
            thermalTauSec = 919.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "generic_stereo",
            displayName = "Generic 6.5\" Stereo",
            shortLabel = "STEREO",
            brand = "Generic",
            acousticPathLengthM = 0.145,
            thermalRthKPerW = 4.2,
            thermalTauSec = 900.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "generic_mono",
            displayName = "Generic Mono Bottom",
            shortLabel = "MONO",
            brand = "Generic",
            acousticPathLengthM = 0.032,
            thermalRthKPerW = 4.5,
            thermalTauSec = 900.0,
            hasDualSpeakers = false
        )
    )

    val profiles: List<DeviceHardwareProfile>
        get() = builtInProfiles

    val defaultProfile: DeviceHardwareProfile =
        builtInProfiles.first { it.id == DEFAULT_PROFILE_ID }

    fun findById(
        id: String?,
        catalog: List<DeviceHardwareProfile> = builtInProfiles
    ): DeviceHardwareProfile {
        if (id.isNullOrBlank()) return defaultProfile
        return catalog.firstOrNull { it.id == id }
            ?: builtInProfiles.firstOrNull { it.id == id }
            ?: defaultProfile
    }

    private val nonAlnumRegex = Regex("[^a-z0-9]+")

    private fun normalizeDeviceString(raw: String): String =
        raw.lowercase(Locale.US).replace(nonAlnumRegex, " ").trim()

    /**
     * Attempts to auto-match the current Android device ([manufacturer], [model]) against [catalog].
     * Returns null if no confident match is found (caller can fall back to [defaultProfile]).
     */
    fun matchDevice(
        manufacturer: String?,
        model: String?,
        catalog: List<DeviceHardwareProfile> = builtInProfiles
    ): DeviceHardwareProfile? {
        val normModel = normalizeDeviceString(model.orEmpty())
        val normMfg = normalizeDeviceString(manufacturer.orEmpty())
        if (normModel.length < 3) return null

        val combined = if (normMfg.isNotEmpty() && !normModel.startsWith(normMfg)) {
            "$normMfg $normModel"
        } else {
            normModel
        }
        val modelTokens = normModel.split(' ').filter { it.isNotEmpty() }
        if (modelTokens.isEmpty()) return null

        var bestProfile: DeviceHardwareProfile? = null
        var bestScore = 0
        for (p in catalog) {
            if (p.id.startsWith("generic_")) continue
            val normName = normalizeDeviceString(p.displayName)
            val normBrand = normalizeDeviceString(p.brand)
            val normFull = if (normName.startsWith(normBrand)) normName else "$normBrand $normName"

            val brandMatch = normMfg.isEmpty() ||
                normBrand == normMfg ||
                normFull.contains(normMfg) ||
                (normMfg == "xiaomi" && (normName.startsWith("redmi") || normName.startsWith("poco")))

            if (!brandMatch) continue

            val score = when {
                normName == normModel || normFull == combined -> 100
                normFull.contains(normModel) && normModel.length >= 5 -> 80 - (normFull.length - normModel.length).coerceAtMost(30)
                modelTokens.size >= 2 && modelTokens.all { tok -> normFull.contains(tok) } -> 60 - (normFull.length - normModel.length).coerceAtMost(30)
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                bestProfile = p
            }
        }
        return bestProfile
    }

    /**
     * Parses the compact GitHub hardware catalog JSON (`hardware/phone_profiles.json`).
     * Schema: `{"version":1,"count":N,"profiles":[{"id","n","s","b","l","r","t","d"},...]}`
     * Silently skips malformed or physically out-of-range rows.
     */
    fun parseCatalogJson(json: String): List<DeviceHardwareProfile> {
        if (json.isBlank()) return emptyList()
        return try {
            val root = JSONObject(json)
            val version = root.optInt("version", 1)
            if (version > 1) return emptyList()
            val arr = root.optJSONArray("profiles") ?: return emptyList()
            val out = ArrayList<DeviceHardwareProfile>(arr.length())
            val seenIds = HashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val name = obj.optString("n", "").trim()
                val shortLabel = obj.optString("s", "").trim()
                val brand = obj.optString("b", "").trim()
                val pathM = obj.optDouble("l", Double.NaN)
                val rth = obj.optDouble("r", Double.NaN)
                val tau = obj.optDouble("t", Double.NaN)
                val dualRaw = obj.opt("d")
                val hasDual = when (dualRaw) {
                    is Boolean -> dualRaw
                    is Number -> dualRaw.toInt() != 0
                    else -> false
                }

                if (id.isEmpty() || name.isEmpty() || brand.isEmpty()) continue
                if (!pathM.isFinite() || pathM !in 0.02..0.25) continue
                if (!rth.isFinite() || rth !in 1.5..10.0) continue
                if (!tau.isFinite() || tau !in 300.0..2000.0) continue
                if (!seenIds.add(id)) continue

                out.add(
                    DeviceHardwareProfile(
                        id = id,
                        displayName = name,
                        shortLabel = if (shortLabel.isNotEmpty()) shortLabel else name.take(12).uppercase(Locale.US),
                        brand = brand,
                        acousticPathLengthM = pathM,
                        thermalRthKPerW = rth,
                        thermalTauSec = tau,
                        hasDualSpeakers = hasDual
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Merges downloaded remote profiles with built-in defaults (keeping Redmi Note 13 first
     * and preserving generic fallbacks).
     */
    fun mergeWithBuiltIn(remote: List<DeviceHardwareProfile>): List<DeviceHardwareProfile> {
        if (remote.isEmpty()) return builtInProfiles
        val seen = LinkedHashMap<String, DeviceHardwareProfile>(remote.size + builtInProfiles.size)
        seen[defaultProfile.id] = defaultProfile
        for (p in remote) {
            if (!seen.containsKey(p.id)) {
                seen[p.id] = p
            }
        }
        for (p in builtInProfiles) {
            if (!seen.containsKey(p.id)) {
                seen[p.id] = p
            }
        }
        return seen.values.toList()
    }
}
