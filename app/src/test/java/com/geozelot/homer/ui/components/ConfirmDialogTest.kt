package com.geozelot.homer.ui.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ConfirmDialogTest {

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `confirming acts on the question before the dialog closes it`() {
        // The setup flow's shape: dismissing clears the question, and confirming reads it. With the
        // dismissal first, "Merge with the library that's here?" — Continue — did nothing at all.
        var question: String? = "merge"
        var answered: String? = null
        rule.setContent {
            ConfirmDialog(
                title = "Merge?",
                body = "Both end up on your shelf.",
                confirmLabel = "Continue",
                onConfirm = { answered = question },
                onDismiss = { question = null },
            )
        }
        rule.onNodeWithText("Continue").performClick()
        assertEquals("merge", answered)
    }
}
