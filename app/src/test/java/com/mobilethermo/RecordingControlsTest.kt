package com.mobilethermo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import com.mobilethermo.ui.ThermoDashboardScreen
import com.mobilethermo.ui.ThermoUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The bottom button row on a narrow phone (360 dp). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h740dp-420dpi")
class RecordingControlsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var state by mutableStateOf(ThermoUiState())
    private var sent = 0
    private var restarted = 0

    private fun showScreen() {
        composeRule.setContent {
            ThermoDashboardScreen(
                state = state,
                onToggleUnit = {},
                onZero = {},
                onSweep = {},
                onAcousticToggle = {},
                onThermalRcToggle = {},
                onAcousticDenied = {},
                onExportCsv = {},
                onRecord = { sent++ },
                onNewRecording = { restarted++ }
            )
        }
    }

    private fun assertLabelFits(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(label, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action!!
            .invoke(layouts)
        assertFalse("$label is cut off", layouts.single().isLineEllipsized(0))
    }

    @Test
    fun allButtonLabelsFitOnANarrowPhone() {
        showScreen()
        listOf("ZERO", "SWEEP", "AC OFF", "REC", "CSV").forEach(::assertLabelFits)
        state = ThermoUiState(acousticEnabled = true, isRecording = true, recordingSec = 59)
        composeRule.waitForIdle()
        listOf("AC ON", "STOP 59").forEach(::assertLabelFits)
        state = ThermoUiState(acousticEnabled = true, recordingReady = true, recordingSec = 60)
        composeRule.waitForIdle()
        assertLabelFits("REC ✓")
    }

    @Test
    fun finishedRecordingCanBeSentAgainOrReplaced() {
        state = ThermoUiState(acousticEnabled = true, recordingReady = true, recordingSec = 60)
        showScreen()
        fun choose(label: String) {
            composeRule.onNodeWithContentDescription("Send the finished recording or start a new one")
                .performSemanticsAction(SemanticsActions.OnClick)
            composeRule.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick)
            composeRule.waitForIdle()
        }
        choose("SEND")
        choose("SEND")
        assertEquals(2, sent)
        assertEquals(0, restarted)
        choose("NEW REC")
        assertEquals(2, sent)
        assertEquals(1, restarted)
    }
}
