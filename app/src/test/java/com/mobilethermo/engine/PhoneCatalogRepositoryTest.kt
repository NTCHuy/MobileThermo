package com.mobilethermo.engine

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

class PhoneCatalogRepositoryTest {

    @Test
    fun validateRedirectTarget_enforcesHttpsAndStrictGitHubHosts() {
        val origin = PhoneCatalogRepository.GITHUB_CATALOG_URL

        // Allowed GitHub catalog hosts over HTTPS
        assertNull(PhoneCatalogRepository.validateRedirectTarget(origin, URL(origin)))
        assertNull(
            PhoneCatalogRepository.validateRedirectTarget(
                origin,
                URL("https://objects.githubusercontent.com/mobilethermo/phone_profiles.json")
            )
        )

        // HTTP downgrade must always fail
        val downgradeErr = PhoneCatalogRepository.validateRedirectTarget(
            origin,
            URL("http://raw.githubusercontent.com/NTCHuy/MobileThermo/main/hardware/phone_profiles.json")
        )
        assertNotNull(downgradeErr)
        assertTrue(downgradeErr!!.contains("HTTPS"))

        // Untrusted third-party and non-allowlisted githubusercontent subdomains must fail
        assertNotNull(
            PhoneCatalogRepository.validateRedirectTarget(
                origin,
                URL("https://evil.example.com/phone_profiles.json")
            )
        )
        assertNotNull(
            PhoneCatalogRepository.validateRedirectTarget(
                origin,
                URL("https://gist.githubusercontent.com/someone/raw/phone_profiles.json")
            )
        )
    }

    @Test
    fun validateRedirectTarget_allowsCustomHttpsNonGitHubHostAndRejectsHttp() {
        val customOrigin = "https://catalog.example.org/phone_profiles.json"
        assertNull(
            PhoneCatalogRepository.validateRedirectTarget(
                customOrigin,
                URL("https://cdn.example.org/phone_profiles.json")
            )
        )
        assertNotNull(
            PhoneCatalogRepository.validateRedirectTarget(
                customOrigin,
                URL("http://cdn.example.org/phone_profiles.json")
            )
        )
    }
}
