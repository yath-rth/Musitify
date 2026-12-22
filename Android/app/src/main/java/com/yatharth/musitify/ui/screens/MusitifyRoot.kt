package com.yatharth.musitify.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import com.yatharth.musitify.auth.AuthState
import com.yatharth.musitify.auth.SessionManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class RootViewModel @Inject constructor(sessionManager: SessionManager) : ViewModel() {
    val authState = sessionManager.state
}

/**
 * Chooses between sign-in, account and the library. Signed out, the sign-in screen shows
 * first but can be skipped for offline use; it comes back if the server ends the session.
 */
@Composable
fun MusitifyRoot(viewModel: RootViewModel = hiltViewModel()) {
    val auth by viewModel.authState.collectAsState()
    var offline by rememberSaveable { mutableStateOf(false) }
    var showAccount by rememberSaveable { mutableStateOf(false) }
    val signedIn = auth is AuthState.SignedIn

    LaunchedEffect(auth) {
        when (val a = auth) {
            is AuthState.SignedIn -> offline = false
            // Logged out on purpose or by the server: leave the account screen, ask to sign in.
            is AuthState.SignedOut -> {
                showAccount = false
                if (a.message != null) offline = false
            }
        }
    }

    when {
        !signedIn && !offline -> AuthScreen(onContinueOffline = { offline = true })
        signedIn && showAccount -> AccountScreen(onBack = { showAccount = false })
        else -> HomeScreen(
            modifier = Modifier,
            isSignedIn = signedIn,
            onOpenAccount = { if (signedIn) showAccount = true else offline = false }
        )
    }
}
