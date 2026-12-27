package org.kysecurity.calendar.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.kysecurity.calendar.BuildConfig
import org.kysecurity.calendar.R

/** Removing every calendar is offered only while some are left, and never happens on one tap. */
@RunWith(AndroidJUnit4::class)
class SignInScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<android.content.Context>().getString(id)

    @Test
    fun removingAllCalendarsAsksFirst() {
        var left by mutableStateOf(true)
        var removed = 0
        compose.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                SignInScreen(onTryDemo = {}, onOpenUrl = {}, onRemoveAll = if (left) ({ removed++; left = false }) else null, onSignIn = {})
            }
        }
        val offer = compose.onNodeWithText(text(R.string.remove_all))
        offer.performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.remove_all_body)).assertExists()
        compose.onNodeWithText(text(android.R.string.cancel)).performClick()
        assertEquals("cancelled", 0, removed)

        offer.performClick()
        compose.onNodeWithText(text(R.string.remove_all_confirm)).performClick()
        compose.waitForIdle()
        assertEquals(1, removed)
        offer.assertDoesNotExist()
    }

    @Test
    fun aStoreThatDoesNotOpenIsExplainedAndNothingIsRemovedUntilSigningOut() {
        var notices by mutableStateOf(emptyList<String>())
        var signedOut = 0
        compose.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) { AccountScreen(notices) { signedOut++ } }
        }
        compose.onNodeWithText(text(R.string.store_unopenable)).assertDoesNotExist()
        notices = listOf(text(R.string.store_unopenable))
        compose.onNodeWithText(text(R.string.store_unopenable)).assertExists()
        assertEquals(0, signedOut)
        compose.onNodeWithText(text(R.string.action_sign_out)).performScrollTo().performClick()
        assertEquals(1, signedOut)
    }

    @Test
    fun deletingTheAccountIsOfferedOnlyWithAPageForIt() {
        var page by mutableStateOf(false)
        var opened = 0
        var signedOut = 0
        compose.setContent {
            CalendarTheme(ThemeSelection(BuildConfig.DEFAULT_THEME_PAIR, ThemeMode.SYSTEM)) {
                AccountScreen(onDeleteAccount = if (page) ({ opened++ }) else null) { signedOut++ }
            }
        }
        val offer = compose.onNodeWithText(text(R.string.delete_account))
        offer.assertDoesNotExist()
        page = true
        compose.onNodeWithText(text(R.string.delete_account_note)).assertExists()
        offer.performScrollTo().performClick()
        assertEquals(1, opened)
        assertEquals("nothing is deleted here", 0, signedOut)
    }
}
