package org.kysecurity.calendar

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.kysecurity.calendar.ui.SignInConfig

/** Runs once per variant: each brand's built-in sign-in and footer settings (design §2). */
class SignInBrandConfigTest {
    @Test
    fun brandFixesOriginNamesAndFooter() {
        when (BuildConfig.BRAND_PROFILE) {
            "krotri" -> {
                // The staging build signs in to the staging cell, every other Krotri build to production.
                val cell = if (BuildConfig.IS_STAGING) "calendar.staging.krotri.app" else "calendar.krotri.app"
                assertEquals("https://$cell", BuildConfig.HOSTED_ORIGIN)
                assertEquals(if (BuildConfig.IS_STAGING) "https://id.staging.krotri.app" else "https://id.krotri.app", BuildConfig.HOSTED_ISSUER)
                assertTrue(SignInConfig.hosted(BuildConfig.HOSTED_ORIGIN), "Krotri offers sign-in and shows no server entry")
                assertEquals(cell, SignInConfig.callbackHost(BuildConfig.HOSTED_ORIGIN, BuildConfig.IS_STAGING))
                assertEquals("Krotri Calendar", BuildConfig.BRAND_NAME)
                assertEquals("Krotri Account", BuildConfig.ACCOUNT_BRAND_NAME)
                assertEquals("Krotri, built on Ky Technologies.", BuildConfig.OPERATOR_LINE.replace(' ', ' '))
                assertEquals("https://krotri.com/eula.html", BuildConfig.EULA_URL)
                assertEquals("https://krotri.com/privacy.html", BuildConfig.PRIVACY_URL)
                assertEquals("heather-pair", BuildConfig.DEFAULT_THEME_PAIR)
            }
            "ky" -> {
                assertEquals("", BuildConfig.HOSTED_ORIGIN)
                assertFalse(SignInConfig.hosted(BuildConfig.HOSTED_ORIGIN), "Ky offers no sign-in until it can ask for the server")
                assertEquals("", SignInConfig.callbackHost(BuildConfig.HOSTED_ORIGIN, BuildConfig.IS_STAGING), "Ky accepts no sign-in return")
                assertEquals("KyCalendar", BuildConfig.BRAND_NAME)
                assertEquals("KyIdentity", BuildConfig.ACCOUNT_BRAND_NAME)
                assertEquals("Built on Ky Technologies.", BuildConfig.OPERATOR_LINE.replace(' ', ' '))
                assertEquals("", BuildConfig.EULA_URL)
                assertEquals("https://busnes.app/privacy.html", BuildConfig.PRIVACY_URL)
                assertEquals("busnes-pair", BuildConfig.DEFAULT_THEME_PAIR)
            }
            else -> error("unknown brand ${BuildConfig.BRAND_PROFILE}")
        }
    }
}
