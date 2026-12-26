package com.tarmi.mazut.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Uvod: listanje do kraja menja „Skip“ u „Get started“, a oba ga zatvaraju. */
class OnboardingTest {
    @get:Rule val rule = createComposeRule()

    @Test fun swipesToTheEnd() {
        var finished = 0
        rule.setContent { MazutTheme { OnboardingScreen { finished++ } } }
        rule.onNodeWithText("Welcome to Mazut").assertIsDisplayed()
        rule.onNodeWithText("Skip").performClick()
        assertEquals(1, finished)
        var page = 1
        while (page < 9) {
            rule.onRoot().performTouchInput { swipeLeft() }
            rule.waitForIdle()
            page++
            rule.onNodeWithContentDescription("Page $page of 9").assertExists()
            if (page == 6) rule.onNodeWithText("Tap the neck").assertIsDisplayed()
        }
        rule.onNodeWithText("Get started").performClick()
        assertEquals(2, finished)
    }
}
