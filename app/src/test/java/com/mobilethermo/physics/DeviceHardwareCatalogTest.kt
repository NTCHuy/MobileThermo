package com.mobilethermo.physics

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
    fun builtInCatalogIsSlimAndDefaultsToRedmiNote13() {
        assertEquals("redmi_note_13", DeviceHardwareCatalog.defaultProfile.id)
        assertEquals("Redmi Note 13", DeviceHardwareCatalog.defaultProfile.displayName)
        assertTrue(DeviceHardwareCatalog.builtInProfiles.size in 8..20)
        assertEquals(0.150, DeviceHardwareCatalog.defaultProfile.acousticPathLengthM, 1e-6)
        assertTrue(DeviceHardwareCatalog.defaultProfile.hasDualSpeakers)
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
        assertEquals("redmi_note_13", merged.first().id)
        assertTrue(merged.any { it.id == "galaxy_a15" })
        assertTrue(merged.any { it.id == "generic_stereo" })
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
    fun matchDeviceAutoSelectsMatchingPhoneProfileAndRejectsFutureSchemaVersion() {
        val pixel = DeviceHardwareCatalog.matchDevice("Google", "Pixel 9 Pro")
        assertEquals("google_pixel_9_pro", pixel?.id)

        val galaxy = DeviceHardwareCatalog.matchDevice("samsung", "Galaxy S24 Ultra")
        assertEquals("samsung_galaxy_s24_ultra", galaxy?.id)

        val redmi = DeviceHardwareCatalog.matchDevice("Xiaomi", "Redmi Note 13")
        assertEquals("redmi_note_13", redmi?.id)

        val unknown = DeviceHardwareCatalog.matchDevice("AcmeCorp", "NonexistentPhone 999")
        assertEquals(null, unknown)

        val futureJson = """{"version":2,"count":1,"profiles":[{"id":"x","n":"X","s":"X","b":"B","l":0.14,"r":4.0,"t":900,"d":1}]}"""
        assertTrue(DeviceHardwareCatalog.parseCatalogJson(futureJson).isEmpty())
    }
}
