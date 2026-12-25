package com.mobilethermo.physics

import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeviceHardwareCatalogTest {

    @Test
    fun builtInCatalogDefaultsHonestlyToGenericStereoAndIncludesMonoModels() {
        assertEquals("generic_stereo", DeviceHardwareCatalog.defaultProfile.id)
        assertTrue(DeviceHardwareCatalog.builtInProfiles.any { it.id == "generic_mono" && !it.hasDualSpeakers })
        assertTrue(DeviceHardwareCatalog.builtInProfiles.any { it.id == "samsung_galaxy_a15" && !it.hasDualSpeakers })
        assertTrue(DeviceHardwareCatalog.builtInProfiles.any { it.id == "xiaomi_redmi_13c_5g" && !it.hasDualSpeakers })
        assertTrue(DeviceHardwareCatalog.builtInProfiles.any { it.id == "redmi_note_13" && it.hasDualSpeakers })
    }

    @Test
    fun parseCatalogJsonParsesValidAndSkipsInvalidEntries() {
        val json = """
            {
              "version": 1,
              "count": 3,
              "profiles": [
                {"id":"pixel_9_pro","n":"Pixel 9 Pro","s":"PIXEL 9 PRO","b":"Google","l":0.141,"r":3.9,"t":877,"d":1},
                {"id":"bad_path","n":"Invalid","s":"BAD","b":"Test","l":9.9,"r":4.0,"t":900,"d":1},
                {"id":"galaxy_a15","n":"Galaxy A15","s":"A15","b":"Samsung","l":0.032,"r":4.6,"t":880,"d":0}
              ]
            }
        """.trimIndent()

        val parsed = DeviceHardwareCatalog.parseCatalogJson(json)
        assertEquals(2, parsed.size)
        assertEquals("pixel_9_pro", parsed[0].id)
        assertTrue(parsed[0].hasDualSpeakers)
        assertEquals("galaxy_a15", parsed[1].id)
        assertFalse(parsed[1].hasDualSpeakers)

        val merged = DeviceHardwareCatalog.mergeWithBuiltIn(parsed)
        assertEquals("generic_stereo", merged.first().id)
        assertTrue(merged.any { it.id == "galaxy_a15" })
        assertTrue(merged.any { it.id == "redmi_note_13" })
    }

    @Test
    fun parseCatalogJsonHandlesMalformedInputSafely() {
        assertTrue(DeviceHardwareCatalog.parseCatalogJson("").isEmpty())
        assertTrue(DeviceHardwareCatalog.parseCatalogJson("{not-json").isEmpty())
    }

    @Test
    fun repositoryHardwareCatalogJsonParsesThousandsOfRealPhones() {
        val candidates = listOf(
            File("../hardware/phone_profiles.json"),
            File("hardware/phone_profiles.json")
        )
        val file = candidates.firstOrNull { it.exists() }
        assertTrue("hardware/phone_profiles.json should exist in repository", file != null)
        val parsed = DeviceHardwareCatalog.parseCatalogJson(file!!.readText(Charsets.UTF_8))
        assertTrue("Expected > 4,000 real Android phone profiles, got ${parsed.size}", parsed.size > 4000)
        val rn13 = parsed.firstOrNull { it.id == "redmi_note_13" }
        assertTrue("Redmi Note 13 must be present in catalog", rn13 != null)
        assertEquals(0.150, rn13!!.acousticPathLengthM, 1e-6)
    }

    @Test
    fun matchDeviceAutoSelectsRealHardwareModelCodesAndPixelCodenames() {
        // Built-in offline catalog matching
        assertEquals("samsung_galaxy_s24_ultra", DeviceHardwareCatalog.matchDevice("samsung", "SM-S928B")?.id)
        val a15BuiltIn = DeviceHardwareCatalog.matchDevice("samsung", "SM-A155F")
        assertEquals("samsung_galaxy_a15", a15BuiltIn?.id)
        assertFalse("Galaxy A15 must match mono speaker profile", a15BuiltIn!!.hasDualSpeakers)
        assertEquals(0.032, a15BuiltIn.acousticPathLengthM, 1e-6)

        assertEquals("redmi_note_13", DeviceHardwareCatalog.matchDevice("Xiaomi", "23129RAA4G")?.id)
        assertEquals("xiaomi_redmi_note_13_pro_5g", DeviceHardwareCatalog.matchDevice("Xiaomi", "2312DRA50G")?.id)
        val r13c = DeviceHardwareCatalog.matchDevice("Xiaomi", "23106RN0DA")
        assertEquals("xiaomi_redmi_13c_5g", r13c?.id)
        assertFalse(r13c!!.hasDualSpeakers)

        assertEquals("oppo_reno12_5g", DeviceHardwareCatalog.matchDevice("OPPO", "CPH2625")?.id)
        assertEquals("oneplus_13", DeviceHardwareCatalog.matchDevice("OnePlus", "CPH2653")?.id)
        assertEquals("oneplus_12", DeviceHardwareCatalog.matchDevice("OnePlus", "CPH2581")?.id)
        assertEquals("realme_gt_6", DeviceHardwareCatalog.matchDevice("realme", "RMX3851")?.id)
        val v30 = DeviceHardwareCatalog.matchDevice("vivo", "V2318")
        assertEquals("vivo_v30", v30?.id)
        assertFalse(v30!!.hasDualSpeakers)

        assertEquals("google_pixel_9_pro", DeviceHardwareCatalog.matchDevice("Google", "Pixel 9 Pro")?.id)
        assertEquals("google_pixel_9_pro", DeviceHardwareCatalog.matchDevice("Google", "Pixel", device = "caiman")?.id)
        assertEquals("nothing_phone_2", DeviceHardwareCatalog.matchDevice("Nothing", "A065")?.id)

        // Full GitHub JSON catalog matching (including non-built-in mono & stereo models)
        val file = listOf(File("../hardware/phone_profiles.json"), File("hardware/phone_profiles.json"))
            .first { it.exists() }
        val fullCatalog = DeviceHardwareCatalog.mergeWithBuiltIn(
            DeviceHardwareCatalog.parseCatalogJson(file.readText(Charsets.UTF_8))
        )
        assertEquals("samsung_galaxy_s24_ultra", DeviceHardwareCatalog.matchDevice("samsung", "SM-S928B", fullCatalog)?.id)
        val s24 = DeviceHardwareCatalog.matchDevice("samsung", "SM-S921B", fullCatalog)
        val s24Plus = DeviceHardwareCatalog.matchDevice("samsung", "SM-S926B", fullCatalog)
        assertEquals("samsung_galaxy_s24", s24?.id)
        assertEquals("samsung_galaxy_s24_plus", s24Plus?.id)
        assertTrue("Compact S24 path (${s24!!.acousticPathLengthM}) must be shorter than S24+ (${s24Plus!!.acousticPathLengthM})",
            s24.acousticPathLengthM < s24Plus.acousticPathLengthM)
        assertEquals("xiaomi_redmi_note_13_pro_plus_5g", DeviceHardwareCatalog.matchDevice("Xiaomi", "23090RA98G", fullCatalog)?.id)
        assertEquals("samsung_galaxy_a15", DeviceHardwareCatalog.matchDevice("samsung", "SM-A155F", fullCatalog)?.id)
        assertEquals("xiaomi_redmi_note_13_5g", DeviceHardwareCatalog.matchDevice("Xiaomi", "2312DRAABG", fullCatalog)?.id)
        assertEquals("oppo_find_x8", DeviceHardwareCatalog.matchDevice("OPPO", "CPH2651", fullCatalog)?.id)
        assertEquals("sony_xperia_1_vi", DeviceHardwareCatalog.matchDevice("Sony", "XQ-EC54", fullCatalog)?.id)
        assertEquals("honor_magic6_pro", DeviceHardwareCatalog.matchDevice("HONOR", "BVL-N49", fullCatalog)?.id)
        assertEquals("motorola_edge_50_pro", DeviceHardwareCatalog.matchDevice("motorola", "XT2403-2", fullCatalog)?.id)

        // Unknown devices return null (so caller warns user and uses Generic Stereo)
        assertEquals(null, DeviceHardwareCatalog.matchDevice("AcmeCorp", "NonexistentPhone 999", fullCatalog))

        val futureJson = """{"version":2,"count":1,"profiles":[{"id":"x","n":"X","s":"X","b":"B","l":0.14,"r":4.0,"t":900,"d":1}]}"""
        assertTrue(DeviceHardwareCatalog.parseCatalogJson(futureJson).isEmpty())
        val zeroVersionJson = """{"version":0,"count":1,"profiles":[{"id":"x","n":"X","s":"X","b":"B","l":0.14,"r":4.0,"t":900,"d":1}]}"""
        assertTrue(DeviceHardwareCatalog.parseCatalogJson(zeroVersionJson).isEmpty())
    }

    @Test
    fun `short Nothing model codes do not match other makers`() {
        assertNull(DeviceHardwareCatalog.matchDevice("Acme", "A0151"))
    }

    @Test
    fun matchDevice_avoidsPartialNumericTokenFalseMatches() {
        assertNull(DeviceHardwareCatalog.matchDevice("Samsung", "Galaxy A5"))
        assertNull(DeviceHardwareCatalog.matchDevice("OnePlus", "OnePlus 1"))
        assertNull(DeviceHardwareCatalog.matchDevice("Xiaomi", "Xiaomi 1"))
    }
}
