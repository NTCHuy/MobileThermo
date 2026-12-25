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

    const val DEFAULT_PROFILE_ID = "generic_stereo"
    const val FALLBACK_PROFILE_ID = "generic_stereo"

    /**
     * Compact built-in offline catalog of popular stereo and mono-speaker Android smartphones.
     * When internet is available, [com.mobilethermo.engine.PhoneCatalogRepository] downloads
     * the full 4,900+ device catalog from GitHub (`hardware/phone_profiles.json`) and merges
     * it into the searchable in-app picker.
     */
    val builtInProfiles: List<DeviceHardwareProfile> = listOf(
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
        ),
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
            id = "xiaomi_redmi_note_12_4g",
            displayName = "Redmi Note 12 4G",
            shortLabel = "NOTE 12 4G",
            brand = "Xiaomi",
            acousticPathLengthM = 0.032,
            thermalRthKPerW = 4.6,
            thermalTauSec = 830.0,
            hasDualSpeakers = false
        ),
        DeviceHardwareProfile(
            id = "xiaomi_redmi_13c_5g",
            displayName = "Redmi 13C 5G",
            shortLabel = "13C 5G",
            brand = "Xiaomi",
            acousticPathLengthM = 0.032,
            thermalRthKPerW = 4.6,
            thermalTauSec = 856.0,
            hasDualSpeakers = false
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
            id = "samsung_galaxy_s23_ultra",
            displayName = "Galaxy S23 Ultra",
            shortLabel = "S23 ULTRA",
            brand = "Samsung",
            acousticPathLengthM = 0.151,
            thermalRthKPerW = 3.9,
            thermalTauSec = 979.0,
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
            id = "samsung_galaxy_a15",
            displayName = "Galaxy A15",
            shortLabel = "A15",
            brand = "Samsung",
            acousticPathLengthM = 0.032,
            thermalRthKPerW = 4.6,
            thermalTauSec = 880.0,
            hasDualSpeakers = false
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
            id = "google_pixel_8_pro",
            displayName = "Pixel 8 Pro",
            shortLabel = "PIXEL 8 PRO",
            brand = "Google",
            acousticPathLengthM = 0.151,
            thermalRthKPerW = 3.9,
            thermalTauSec = 919.0,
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
            id = "oneplus_12",
            displayName = "OnePlus 12",
            shortLabel = "ONEPLUS 12",
            brand = "OnePlus",
            acousticPathLengthM = 0.152,
            thermalRthKPerW = 3.9,
            thermalTauSec = 940.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "oppo_reno12_5g",
            displayName = "OPPO Reno12 5G",
            shortLabel = "RENO12 5G",
            brand = "OPPO",
            acousticPathLengthM = 0.149,
            thermalRthKPerW = 4.6,
            thermalTauSec = 811.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "realme_gt_6",
            displayName = "Realme GT 6",
            shortLabel = "GT 6",
            brand = "Realme",
            acousticPathLengthM = 0.150,
            thermalRthKPerW = 4.3,
            thermalTauSec = 877.0,
            hasDualSpeakers = true
        ),
        DeviceHardwareProfile(
            id = "vivo_v30",
            displayName = "Vivo V30",
            shortLabel = "V30",
            brand = "Vivo",
            acousticPathLengthM = 0.032,
            thermalRthKPerW = 4.3,
            thermalTauSec = 838.0,
            hasDualSpeakers = false
        ),
        DeviceHardwareProfile(
            id = "nothing_phone_2",
            displayName = "Nothing Phone (2)",
            shortLabel = "PHONE",
            brand = "Nothing",
            acousticPathLengthM = 0.150,
            thermalRthKPerW = 3.9,
            thermalTauSec = 884.0,
            hasDualSpeakers = true
        )
    )

    private data class ModelCodeMapping(
        val catalogId: String,
        val fallbackQuery: String,
        val isMono: Boolean = false
    )

    /**
     * Real-world Android Build.MODEL hardware code prefixes (uppercase, matched longest-prefix first).
     * Covers stereo flagships/mid-range and mono-speaker budget devices so single-mic phones never
     * inherit a 4.7x-too-large stereo acoustic path length.
     */
    private val modelCodePrefixMap: Map<String, ModelCodeMapping> = mapOf(
        // Samsung S-series
        "SM-S938" to ModelCodeMapping("samsung_galaxy_s25_ultra", "Galaxy S25 Ultra"),
        "SM-S936" to ModelCodeMapping("samsung_galaxy_s25_plus", "Galaxy S25+"),
        "SM-S931" to ModelCodeMapping("samsung_galaxy_s25", "Galaxy S25"),
        "SM-S721" to ModelCodeMapping("samsung_galaxy_s24_fe", "Galaxy S24 FE"),
        "SM-S928" to ModelCodeMapping("samsung_galaxy_s24_ultra", "Galaxy S24 Ultra"),
        "SM-S926" to ModelCodeMapping("samsung_galaxy_s24_plus", "Galaxy S24+"),
        "SM-S921" to ModelCodeMapping("samsung_galaxy_s24", "Galaxy S24"),
        "SM-S918" to ModelCodeMapping("samsung_galaxy_s23_ultra", "Galaxy S23 Ultra"),
        "SM-S916" to ModelCodeMapping("samsung_galaxy_s23_plus", "Galaxy S23+"),
        "SM-S911" to ModelCodeMapping("samsung_galaxy_s23", "Galaxy S23"),
        "SM-S711" to ModelCodeMapping("samsung_galaxy_s23_fe", "Galaxy S23 FE"),
        "SM-S908" to ModelCodeMapping("samsung_galaxy_s22_ultra", "Galaxy S22 Ultra"),
        "SM-S906" to ModelCodeMapping("samsung_galaxy_s22_plus", "Galaxy S22+"),
        "SM-S901" to ModelCodeMapping("samsung_galaxy_s22", "Galaxy S22"),
        "SM-G998" to ModelCodeMapping("samsung_galaxy_s21_ultra_5g", "Galaxy S21 Ultra 5G"),
        "SM-G996" to ModelCodeMapping("samsung_galaxy_s21_plus_5g", "Galaxy S21+ 5G"),
        "SM-G991" to ModelCodeMapping("samsung_galaxy_s21_5g", "Galaxy S21 5G"),
        "SM-G990" to ModelCodeMapping("samsung_galaxy_s21_fe_5g", "Galaxy S21 FE 5G"),
        // Samsung A-series (mix of stereo and mono-speaker!)
        "SM-A556" to ModelCodeMapping("samsung_galaxy_a55_5g", "Galaxy A55 5G"),
        "SM-A546" to ModelCodeMapping("samsung_galaxy_a54_5g", "Galaxy A54 5G"),
        "SM-A536" to ModelCodeMapping("samsung_galaxy_a53_5g", "Galaxy A53 5G"),
        "SM-A356" to ModelCodeMapping("samsung_galaxy_a35_5g", "Galaxy A35 5G"),
        "SM-A346" to ModelCodeMapping("samsung_galaxy_a34_5g", "Galaxy A34 5G"),
        "SM-A256" to ModelCodeMapping("samsung_galaxy_a25_5g", "Galaxy A25 5G"),
        "SM-A166" to ModelCodeMapping("samsung_galaxy_a16_5g", "Galaxy A16 5G", isMono = true),
        "SM-A165" to ModelCodeMapping("samsung_galaxy_a16", "Galaxy A16", isMono = true),
        "SM-A156" to ModelCodeMapping("samsung_galaxy_a15_5g", "Galaxy A15 5G", isMono = true),
        "SM-A155" to ModelCodeMapping("samsung_galaxy_a15", "Galaxy A15", isMono = true),
        "SM-A146" to ModelCodeMapping("samsung_galaxy_a14_5g", "Galaxy A14 5G", isMono = true),
        "SM-A145" to ModelCodeMapping("samsung_galaxy_a14", "Galaxy A14", isMono = true),
        "SM-A057" to ModelCodeMapping("samsung_galaxy_a05s", "Galaxy A05s", isMono = true),
        "SM-A055" to ModelCodeMapping("samsung_galaxy_a05", "Galaxy A05", isMono = true),
        // Samsung Z-series
        "SM-F956" to ModelCodeMapping("samsung_galaxy_z_fold6", "Galaxy Z Fold6"),
        "SM-F946" to ModelCodeMapping("samsung_galaxy_z_fold5", "Galaxy Z Fold5"),
        "SM-F936" to ModelCodeMapping("samsung_galaxy_z_fold4", "Galaxy Z Fold4"),
        "SM-F741" to ModelCodeMapping("samsung_galaxy_z_flip6", "Galaxy Z Flip6"),
        "SM-F731" to ModelCodeMapping("samsung_galaxy_z_flip5", "Galaxy Z Flip5"),
        "SM-F721" to ModelCodeMapping("samsung_galaxy_z_flip4", "Galaxy Z Flip4"),
        // Xiaomi / Redmi / POCO
        "23129RAA4" to ModelCodeMapping("redmi_note_13", "Redmi Note 13"),
        "23124RA7E" to ModelCodeMapping("redmi_note_13", "Redmi Note 13"),
        "2312DRAAB" to ModelCodeMapping("xiaomi_redmi_note_13_5g", "Redmi Note 13 5G", isMono = true),
        "2312DRA50" to ModelCodeMapping("xiaomi_redmi_note_13_pro_5g", "Redmi Note 13 Pro 5G"),
        "23090RA98" to ModelCodeMapping("xiaomi_redmi_note_13_pro_plus_5g", "Redmi Note 13 Pro+ 5G"),
        "23117RA68" to ModelCodeMapping("xiaomi_redmi_note_13_pro_4g", "Redmi Note 13 Pro 4G"),
        "24090RA29" to ModelCodeMapping("xiaomi_redmi_note_14_pro_5g", "Redmi Note 14 Pro 5G"),
        "24094RAD4" to ModelCodeMapping("xiaomi_redmi_note_14_pro_plus_5g", "Redmi Note 14 Pro+ 5G"),
        "24115RA8E" to ModelCodeMapping("xiaomi_redmi_note_14_5g_india", "Redmi Note 14 5G"),
        "23021RAA2" to ModelCodeMapping("xiaomi_redmi_note_12_4g", "Redmi Note 12 4G", isMono = true),
        "23028RA60" to ModelCodeMapping("xiaomi_redmi_note_12_4g", "Redmi Note 12 4G", isMono = true),
        "22111317" to ModelCodeMapping("xiaomi_redmi_note_12_5g", "Redmi Note 12 5G", isMono = true),
        "22101316" to ModelCodeMapping("xiaomi_redmi_note_12_pro_5g", "Redmi Note 12 Pro 5G"),
        "23100RN82" to ModelCodeMapping("xiaomi_redmi_13c_5g", "Redmi 13C 5G", isMono = true),
        "23106RN0D" to ModelCodeMapping("xiaomi_redmi_13c_5g", "Redmi 13C 5G", isMono = true),
        "23124RN87" to ModelCodeMapping("xiaomi_redmi_13c_5g", "Redmi 13C 5G", isMono = true),
        "23053RN02" to ModelCodeMapping("xiaomi_redmi_12", "Redmi 12", isMono = true),
        "23076RN4B" to ModelCodeMapping("xiaomi_redmi_12_5g", "Redmi 12 5G", isMono = true),
        "2311DRK48" to ModelCodeMapping("xiaomi_poco_x6_pro_5g", "POCO X6 Pro 5G"),
        "23122PCD1" to ModelCodeMapping("xiaomi_poco_x6_5g", "POCO X6 5G"),
        "24069PC21" to ModelCodeMapping("xiaomi_poco_f6", "POCO F6"),
        "23113RKC6" to ModelCodeMapping("xiaomi_poco_f6_pro", "POCO F6 Pro"),
        "2312FPCA6" to ModelCodeMapping("xiaomi_poco_m6_pro_4g", "POCO M6 Pro 4G"),
        "23127PN0C" to ModelCodeMapping("xiaomi_14", "Xiaomi 14"),
        "24030PN60" to ModelCodeMapping("xiaomi_14_ultra", "Xiaomi 14 Ultra"),
        "2406APNF" to ModelCodeMapping("xiaomi_14t", "Xiaomi 14T"),
        "2407FPN8" to ModelCodeMapping("xiaomi_14t_pro", "Xiaomi 14T Pro"),
        "24129PN74" to ModelCodeMapping("xiaomi_15", "Xiaomi 15"),
        "2211133" to ModelCodeMapping("xiaomi_13", "Xiaomi 13"),
        "2210132" to ModelCodeMapping("xiaomi_13_pro", "Xiaomi 13 Pro"),
        "2306EPN60" to ModelCodeMapping("xiaomi_13t", "Xiaomi 13T"),
        "23078PND5" to ModelCodeMapping("xiaomi_13t_pro", "Xiaomi 13T Pro"),
        // OPPO
        "CPH2651" to ModelCodeMapping("oppo_find_x8", "OPPO Find X8"),
        "CPH2659" to ModelCodeMapping("oppo_find_x8_pro", "OPPO Find X8 Pro"),
        "CPH2625" to ModelCodeMapping("oppo_reno12_5g", "OPPO Reno12 5G"),
        "CPH2637" to ModelCodeMapping("oppo_reno12_f_5g", "OPPO Reno12 F 5G"),
        "CPH2599" to ModelCodeMapping("oppo_reno11_5g", "OPPO Reno11 5G"),
        "CPH2603" to ModelCodeMapping("oppo_reno11_f_5g", "OPPO Reno11 F 5G", isMono = true),
        "CPH2577" to ModelCodeMapping("oppo_a58_4g", "OPPO A58 4G"),
        "CPH2529" to ModelCodeMapping("oppo_a98_5g", "OPPO A98 5G"),
        // OnePlus
        "CPH2653" to ModelCodeMapping("oneplus_13", "OnePlus 13"),
        "CPH2655" to ModelCodeMapping("oneplus_13", "OnePlus 13"),
        "PJZ110" to ModelCodeMapping("oneplus_13", "OnePlus 13"),
        "CPH2645" to ModelCodeMapping("oneplus_13r", "OnePlus 13R"),
        "CPH2581" to ModelCodeMapping("oneplus_12", "OnePlus 12"),
        "CPH2583" to ModelCodeMapping("oneplus_12", "OnePlus 12"),
        "PJD110" to ModelCodeMapping("oneplus_12", "OnePlus 12"),
        "CPH2609" to ModelCodeMapping("oneplus_12r", "OnePlus 12R"),
        "CPH2449" to ModelCodeMapping("oneplus_11", "OnePlus 11"),
        "CPH2447" to ModelCodeMapping("oneplus_11", "OnePlus 11"),
        "PHB110" to ModelCodeMapping("oneplus_11", "OnePlus 11"),
        "CPH2661" to ModelCodeMapping("oneplus_nord_4", "OnePlus Nord 4"),
        "CPH2663" to ModelCodeMapping("oneplus_nord_4", "OnePlus Nord 4"),
        "CPH2493" to ModelCodeMapping("oneplus_nord_3", "OnePlus Nord 3"),
        "CPH2491" to ModelCodeMapping("oneplus_nord_3", "OnePlus Nord 3"),
        "CPH2465" to ModelCodeMapping("oneplus_nord_ce_3_lite", "OnePlus Nord CE 3 Lite"),
        "IV2201" to ModelCodeMapping("oneplus_nord_ce_2_5g", "OnePlus Nord CE 2 5G", isMono = true),
        // Realme
        "RMX3851" to ModelCodeMapping("realme_gt_6", "Realme GT 6"),
        "RMX3853" to ModelCodeMapping("realme_gt_6t", "Realme GT 6T"),
        "RMX3840" to ModelCodeMapping("realme_12_pro_plus_5g", "Realme 12 Pro+ 5G"),
        "RMX3867" to ModelCodeMapping("realme_12_plus_5g", "Realme 12+ 5G"),
        "RMX3890" to ModelCodeMapping("realme_c67_4g", "Realme C67 4G"),
        // Vivo / iQOO
        "V2415" to ModelCodeMapping("vivo_x200", "Vivo X200"),
        "V2413" to ModelCodeMapping("vivo_x200_pro", "Vivo X200 Pro"),
        "V2324" to ModelCodeMapping("vivo_x100_pro", "Vivo X100 Pro"),
        "V2309" to ModelCodeMapping("vivo_x100_pro", "Vivo X100 Pro"),
        "V2348" to ModelCodeMapping("vivo_v40", "Vivo V40"),
        "V2318" to ModelCodeMapping("vivo_v30", "Vivo V30", isMono = true),
        "V2250" to ModelCodeMapping("vivo_v29", "Vivo V29", isMono = true),
        "V2352" to ModelCodeMapping("vivo_y28", "vivo Y28", isMono = true),
        "V2249" to ModelCodeMapping("vivo_y27", "vivo Y27", isMono = true),
        "I2220" to ModelCodeMapping("iqoo_12", "iQOO 12"),
        "V2307" to ModelCodeMapping("iqoo_12", "iQOO 12"),
        "I2401" to ModelCodeMapping("iqoo_13", "iQOO 13"),
        // Sony
        "XQ-EC54" to ModelCodeMapping("sony_xperia_1_vi", "Sony Xperia 1 VI"),
        "XQ-EC72" to ModelCodeMapping("sony_xperia_1_vi", "Sony Xperia 1 VI"),
        "XQ-EC44" to ModelCodeMapping("sony_xperia_1_vi", "Sony Xperia 1 VI"),
        "XQ-DQ54" to ModelCodeMapping("sony_xperia_1_v", "Sony Xperia 1 V"),
        "XQ-DQ72" to ModelCodeMapping("sony_xperia_1_v", "Sony Xperia 1 V"),
        "XQ-DE54" to ModelCodeMapping("sony_xperia_5_v", "Sony Xperia 5 V"),
        "XQ-ES54" to ModelCodeMapping("sony_xperia_10_vi", "Sony Xperia 10 VI"),
        // Nothing
        "A065" to ModelCodeMapping("nothing_phone_2", "Nothing Phone (2)"),
        "A142" to ModelCodeMapping("nothing_phone_2a", "Nothing Phone (2a)"),
        "A063" to ModelCodeMapping("nothing_phone_1", "Nothing Phone (1)"),
        "A015" to ModelCodeMapping("nothing_cmf_phone_1", "CMF Phone 1", isMono = true),
        // Motorola
        "XT2403" to ModelCodeMapping("motorola_edge_50_pro", "Motorola Edge 50 Pro"),
        "XT2429" to ModelCodeMapping("motorola_edge_50_fusion", "Motorola Edge 50 Fusion"),
        "XT2347" to ModelCodeMapping("motorola_moto_g84", "Motorola Moto G84"),
        "XT2343" to ModelCodeMapping("motorola_moto_g54", "Motorola Moto G54"),
        "XT2363" to ModelCodeMapping("motorola_moto_g34", "Motorola Moto G34"),
        // Honor
        "BVL-N49" to ModelCodeMapping("honor_magic6_pro", "Honor Magic6 Pro"),
        "ALI-NX1" to ModelCodeMapping("honor_magic6_lite", "Honor Magic6 Lite", isMono = true),
        "ELI-NX9" to ModelCodeMapping("honor_200", "Honor 200"),
        "ELP-NX9" to ModelCodeMapping("honor_200_pro", "Honor 200 Pro"),
        "REA-NX9" to ModelCodeMapping("honor_90", "Honor 90", isMono = true)
    )

    private val modelCodePrefixEntriesSorted: List<Map.Entry<String, ModelCodeMapping>> =
        modelCodePrefixMap.entries.sortedByDescending { it.key.length }

    private val deviceCodenameMap: Map<String, ModelCodeMapping> = mapOf(
        "komodo" to ModelCodeMapping("google_pixel_9_pro_xl", "Pixel 9 Pro XL"),
        "caiman" to ModelCodeMapping("google_pixel_9_pro", "Pixel 9 Pro"),
        "tokay" to ModelCodeMapping("google_pixel_9", "Pixel 9"),
        "comet" to ModelCodeMapping("google_pixel_9_pro_fold", "Pixel 9 Pro Fold"),
        "husky" to ModelCodeMapping("google_pixel_8_pro", "Pixel 8 Pro"),
        "shiba" to ModelCodeMapping("google_pixel_8", "Pixel 8"),
        "akita" to ModelCodeMapping("google_pixel_8a", "Pixel 8a"),
        "cheetah" to ModelCodeMapping("google_pixel_7_pro", "Pixel 7 Pro"),
        "panther" to ModelCodeMapping("google_pixel_7", "Pixel 7"),
        "lynx" to ModelCodeMapping("google_pixel_7a", "Pixel 7a"),
        "raven" to ModelCodeMapping("google_pixel_6_pro", "Pixel 6 Pro"),
        "oriole" to ModelCodeMapping("google_pixel_6", "Pixel 6"),
        "bluejay" to ModelCodeMapping("google_pixel_6a", "Pixel 6a")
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
        raw.lowercase(Locale.US).replace("+", " plus ").replace(nonAlnumRegex, " ").trim()

    private fun resolveMapping(
        mapping: ModelCodeMapping,
        catalog: List<DeviceHardwareProfile>
    ): DeviceHardwareProfile? {
        catalog.firstOrNull { it.id == mapping.catalogId }?.let { return it }
        builtInProfiles.firstOrNull { it.id == mapping.catalogId }?.let { return it }
        val normQuery = normalizeDeviceString(mapping.fallbackQuery)
        catalog.firstOrNull {
            !it.id.startsWith("generic_") && normalizeDeviceString(it.displayName) == normQuery
        }?.let { return it }
        if (mapping.isMono) {
            return catalog.firstOrNull { it.id == "generic_mono" }
                ?: builtInProfiles.firstOrNull { it.id == "generic_mono" }
        }
        return null
    }

    /**
     * Attempts to auto-match the current Android device ([manufacturer], [model], optional [device]
     * codename) against [catalog]. Checks hardware model codes (SM-, Xiaomi 23/24, CPH, RMX,
     * V2, XQ-, A0/A1, XT, etc.) and Pixel codenames first, then marketing-name tokens.
     * Returns null if no confident match is found (caller falls back to [defaultProfile] honestly).
     */
    fun matchDevice(
        manufacturer: String?,
        model: String?,
        catalog: List<DeviceHardwareProfile> = builtInProfiles,
        device: String? = null
    ): DeviceHardwareProfile? {
        val rawUpper = model.orEmpty().trim().uppercase(Locale.US)
        val rawUpperCompact = rawUpper.replace("-", "").replace(" ", "")

        // 1. Exact / longest-prefix hardware model code lookup
        if (rawUpper.length >= 4) {
            for ((prefix, mapping) in modelCodePrefixEntriesSorted) {
                val prefixCompact = prefix.replace("-", "")
                // Nothing's codes are only four characters ("A065"), so require the maker to match too.
                if (mapping.catalogId.startsWith("nothing_") &&
                    !manufacturer.orEmpty().contains("nothing", ignoreCase = true)
                ) continue
                if (rawUpper.startsWith(prefix) || rawUpperCompact.startsWith(prefixCompact)) {
                    resolveMapping(mapping, catalog)?.let { return it }
                }
            }
        }

        // 2. Android Build.DEVICE codename lookup (e.g. Google Pixel)
        val normDevice = device.orEmpty().trim().lowercase(Locale.US)
        if (normDevice.isNotEmpty()) {
            deviceCodenameMap[normDevice]?.let { mapping ->
                resolveMapping(mapping, catalog)?.let { return it }
            }
        }

        // 3. Normalized marketing-name matching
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
                (normMfg == "xiaomi" && (normName.startsWith("redmi") || normName.startsWith("poco"))) ||
                (normMfg == "vivo" && normBrand == "iqoo") ||
                ((normMfg == "motorola" || normMfg == "moto") && normBrand == "motorola")

            if (!brandMatch) continue

            val fullTokens = normFull.split(' ').filterTo(HashSet()) { it.isNotEmpty() }
            val paddedFull = " $normFull "
            val score = when {
                normName == normModel || normFull == combined -> 100
                paddedFull.contains(" $normModel ") && normModel.length >= 5 -> 80 - (normFull.length - normModel.length).coerceIn(0, 30)
                modelTokens.size >= 2 && modelTokens.all { tok -> tok in fullTokens } -> 60 - (normFull.length - normModel.length).coerceIn(0, 30)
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
            if (version != 1) return emptyList()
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
     * Merges downloaded remote profiles with built-in defaults (preserving generic fallbacks).
     */
    fun mergeWithBuiltIn(remote: List<DeviceHardwareProfile>): List<DeviceHardwareProfile> {
        if (remote.isEmpty()) return builtInProfiles
        val seen = LinkedHashMap<String, DeviceHardwareProfile>(remote.size + builtInProfiles.size)
        for (p in builtInProfiles) {
            if (!seen.containsKey(p.id)) {
                seen[p.id] = p
            }
        }
        for (p in remote) {
            if (!seen.containsKey(p.id)) {
                seen[p.id] = p
            }
        }
        return seen.values.toList()
    }
}
