// Copyright 2026, AsteriskMETA contributors
// SPDX-License-Identifier: GPL-3.0

package features.updater

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.util.Consumer
import app.navigation.Navigator
import app.navigation.Route
import app.navigation.isFullScreenEditor

@Composable
internal fun AppUpdateEffect(navigator: Navigator, deferNavigation: Boolean) {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    if (!AppUpdater.enabled(activity)) return

    LaunchedEffect(activity) {
        AppUpdater.check(activity.applicationContext)
        AppUpdateNotifier.sync(activity.applicationContext)
    }

    // Restoring an Activity can replay its launch intent. Only an unhandled tap should survive.
    var launchIntentRead by rememberSaveable { mutableStateOf(false) }
    var pending by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(activity) {
        val listener = Consumer<Intent> { intent ->
            if (isUpdateNotification(intent.action, intent.flags)) {
                intent.action = null
                pending = true
            }
        }
        if (!launchIntentRead) {
            launchIntentRead = true
            activity.intent?.let(listener::accept)
        }
        activity.addOnNewIntentListener(listener)
        onDispose { activity.removeOnNewIntentListener(listener) }
    }

    if (pending && navigator.canOpenAppUpdatePage(deferNavigation)) {
        LaunchedEffect(navigator) {
            navigator.openAppUpdatePage()
            pending = false
        }
    }
}

internal fun isUpdateNotification(action: String?, flags: Int): Boolean =
    action == AppUpdateNotifier.ActionOpenAbout && flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

internal fun Navigator.canOpenAppUpdatePage(deferNavigation: Boolean): Boolean =
    !deferNavigation && backStack.none { it.isFullScreenEditor }

internal fun Navigator.openAppUpdatePage() {
    if (current() is Route.About) return
    // Keep a concurrently opened proxy-group request reachable with Back.
    while (backStack.size > 1 && current() !is Route.Main && current() !is Route.AppProxyGroupAssociations) {
        pop()
    }
    push(Route.About)
}
