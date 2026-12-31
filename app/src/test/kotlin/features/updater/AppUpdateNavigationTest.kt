// Copyright 2026, AsteriskMETA contributors
// SPDX-License-Identifier: GPL-3.0

package features.updater

import android.content.Intent
import app.navigation.Navigator
import app.navigation.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateNavigationTest {
    @Test
    fun handlesOnlyFreshUpdateNotificationTaps() {
        val action = AppUpdateNotifier.ActionOpenAbout
        val flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        assertTrue(isUpdateNotification(action, flags))
        assertFalse(isUpdateNotification(action, flags or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertFalse(isUpdateNotification(Intent.ACTION_MAIN, flags))
        assertFalse(isUpdateNotification(null, flags))
    }

    @Test
    fun waitsForTheEditorEvenWhenAnotherPageCoversIt() {
        val editor = Route.MihomoProfileEdit(editContent = true)
        val navigator = Navigator(mutableListOf(Route.Main, editor, Route.CoreLogs))
        assertFalse(navigator.canOpenAppUpdatePage(deferNavigation = false))
        navigator.pop()
        assertFalse(navigator.canOpenAppUpdatePage(deferNavigation = false))
        navigator.pop()
        assertTrue(navigator.canOpenAppUpdatePage(deferNavigation = false))
    }

    @Test
    fun repeatedTapsOpenOneAboutPageAndReturnHome() {
        val navigator = Navigator(mutableListOf(Route.Main, Route.NetworkMonitor))
        navigator.openAppUpdatePage()
        navigator.openAppUpdatePage()
        assertEquals(listOf(Route.Main, Route.About), navigator.backStack)
    }

    @Test
    fun preservesAConcurrentProxyGroupRequestOnBack() {
        val navigator = Navigator(mutableListOf(Route.Main))
        val groups = Route.AppProxyGroupAssociations("example.app")
        assertFalse(navigator.canOpenAppUpdatePage(deferNavigation = true))
        navigator.push(groups)
        assertTrue(navigator.canOpenAppUpdatePage(deferNavigation = false))
        navigator.openAppUpdatePage()
        assertEquals(Route.About, navigator.current())
        navigator.pop()
        assertEquals(groups, navigator.current())
    }
}
