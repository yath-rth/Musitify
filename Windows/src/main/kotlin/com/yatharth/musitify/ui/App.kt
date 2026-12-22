package com.yatharth.musitify.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.yatharth.musitify.auth.AuthState
import com.yatharth.musitify.auth.SessionManager
import com.yatharth.musitify.ui.elements.BackDispatcher
import com.yatharth.musitify.ui.elements.LocalBackDispatcher
import com.yatharth.musitify.ui.elements.LocalTextFieldFocusTracker
import com.yatharth.musitify.ui.elements.TextFieldFocusTracker
import com.yatharth.musitify.ui.screens.AuthScreen
import com.yatharth.musitify.ui.screens.HomeScreen
import com.yatharth.musitify.ui.theme.MusitifyTheme
import org.koin.compose.koinInject

/**
 * App shell (Android `MainActivity.setContent` + `MusitifyRoot`): MusitifyTheme around either
 * the sign-in screen or [HomeScreen], which holds both places in the app (Library and Stats
 * tabs) and the full-screen player.
 *
 * Signed out, the sign-in screen shows first but can be skipped for offline use (Settings →
 * Account brings it back); it returns by itself when the server ends the session.
 *
 * [backDispatcher] receives Escape from the window (Android back): Now Playing → closed,
 * Stats → Library, inside a playlist → playlist carousel. [focusTracker] tells the window
 * shortcuts when a text field is focused.
 */
@Composable
fun App(
    backDispatcher: BackDispatcher,
    focusTracker: TextFieldFocusTracker,
) {
    val sessionManager = koinInject<SessionManager>()
    val auth by sessionManager.state.collectAsState()
    var offline by remember { mutableStateOf(false) }

    LaunchedEffect(auth) {
        when (val a = auth) {
            is AuthState.SignedIn -> offline = false
            // Ended by the server (not a logout from here): ask to sign in again.
            is AuthState.SignedOut -> if (a.message != null) offline = false
        }
    }

    CompositionLocalProvider(
        LocalBackDispatcher provides backDispatcher,
        LocalTextFieldFocusTracker provides focusTracker,
    ) {
        MusitifyTheme {
            val signedIn = auth as? AuthState.SignedIn
            if (signedIn == null && !offline) {
                AuthScreen(onContinueOffline = { offline = true })
            } else {
                HomeScreen(
                    modifier = Modifier,
                    signedInAs = signedIn?.username,
                    onSignIn = { offline = false },
                )
            }
        }
    }
}
