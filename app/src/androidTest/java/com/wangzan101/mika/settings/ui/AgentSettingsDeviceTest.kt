package com.wangzan101.mika.settings.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzan101.mika.settings.FeatureFlags
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AgentSettingsDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun changingBackgroundAgentSettingPersistsThroughNewSettingsReaders() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val initial = FeatureFlags.get(ctx).backgroundAgents()
        try {
            compose.setContent { AdvancedSettingsContent(onBack = {}) }
            val toggle = compose.onNodeWithTag("background-agents", useUnmergedTree = true)
            for (value in listOf(!initial, initial)) {
                toggle.performScrollTo().assertIsDisplayed().performClick()
                compose.waitForIdle()
                assertEquals(value, FeatureFlags.get(ctx).backgroundAgents())
            }
        } finally {
            FeatureFlags.get(ctx).setBackgroundAgents(initial)
        }
    }
}
