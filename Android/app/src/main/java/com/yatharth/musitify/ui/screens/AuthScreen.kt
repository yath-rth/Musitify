package com.yatharth.musitify.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.yatharth.musitify.data.viewmodel.AuthMode
import com.yatharth.musitify.data.viewmodel.AuthViewModel
import com.yatharth.musitify.ui.elements.AuthButton
import com.yatharth.musitify.ui.elements.AuthField
import com.yatharth.musitify.ui.elements.SegmentedControl
import com.yatharth.musitify.ui.elements.ShadowBox
import com.yatharth.musitify.ui.theme.adaptiveTypography
import com.yatharth.musitify.ui.theme.danger
import com.yatharth.musitify.ui.theme.itemsBg
import androidx.compose.ui.graphics.compositeOver
import com.yatharth.musitify.ui.theme.dotGridBackground
import com.yatharth.musitify.ui.theme.primaryAction
import com.yatharth.musitify.ui.theme.text
import com.yatharth.musitify.ui.theme.textSecondary

/**
 * Log in or create an account on the sync server. The library works without an account,
 * so the user can also carry on offline; changes are queued until they sign in.
 */
@Composable
fun AuthScreen(
    onContinueOffline: () -> Unit,
    viewModel: AuthViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val focus = LocalFocusManager.current
    val signedOutMessage = remember { viewModel.signedOutMessage }
    val isSignUp = state.mode == AuthMode.SIGN_UP
    val locked = state.lockedSeconds > 0

    Box(
        modifier = Modifier
            .fillMaxSize()
            .dotGridBackground()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "MUSITIFY",
                style = adaptiveTypography().headlineMedium,
                color = text,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 3.sp
            )
            Text(
                text = "Sign in to sync your library and playlists across your devices.",
                style = adaptiveTypography().bodyMedium,
                color = textSecondary
            )

            if (signedOutMessage != null) {
                // Opaque: ShadowBox draws its dark shadow underneath, which would show through.
                ShadowBox(bgColor = danger.copy(alpha = 0.12f).compositeOver(itemsBg), alignment = Alignment.TopStart) {
                    Text(
                        text = signedOutMessage,
                        style = adaptiveTypography().bodyMedium,
                        color = text,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }

            ShadowBox(alignment = Alignment.TopStart) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    SegmentedControl(
                        options = listOf("LOG IN", "SIGN UP"),
                        selectedIndex = if (isSignUp) 1 else 0,
                        onSelect = { viewModel.setMode(if (it == 1) AuthMode.SIGN_UP else AuthMode.LOG_IN) },
                        selectedColor = primaryAction
                    )

                    AuthField(
                        label = "USERNAME",
                        value = state.username,
                        onValueChange = viewModel::onUsername,
                        error = state.usernameError,
                        placeholder = if (isSignUp) "3-32 letters, digits, _ - ." else "",
                        contentType = if (isSignUp) ContentType.NewUsername else ContentType.Username,
                        enabled = !state.busy
                    )
                    AuthField(
                        label = "PASSWORD",
                        value = state.password,
                        onValueChange = viewModel::onPassword,
                        error = state.passwordError,
                        placeholder = if (isSignUp) "At least 8 characters" else "",
                        isPassword = true,
                        contentType = if (isSignUp) ContentType.NewPassword else ContentType.Password,
                        imeAction = if (isSignUp) ImeAction.Next else ImeAction.Done,
                        onImeAction = {
                            if (isSignUp) focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Down)
                            else { focus.clearFocus(); viewModel.submit() }
                        },
                        enabled = !state.busy
                    )
                    if (isSignUp) {
                        AuthField(
                            label = "CONFIRM PASSWORD",
                            value = state.confirmPassword,
                            onValueChange = viewModel::onConfirm,
                            error = state.confirmError,
                            isPassword = true,
                            contentType = ContentType.NewPassword,
                            imeAction = ImeAction.Done,
                            onImeAction = { focus.clearFocus(); viewModel.submit() },
                            enabled = !state.busy
                        )
                    }

                    state.error?.let {
                        Text(
                            text = if (locked) "$it Try again in ${formatCountdown(state.lockedSeconds)}." else it,
                            color = danger,
                            style = adaptiveTypography().bodySmall
                        )
                    }

                    AuthButton(
                        label = when {
                            state.busy -> if (isSignUp) "CREATING ACCOUNT…" else "LOGGING IN…"
                            locked -> "WAIT ${formatCountdown(state.lockedSeconds)}"
                            isSignUp -> "CREATE ACCOUNT"
                            else -> "LOG IN"
                        },
                        onClick = { focus.clearFocus(); viewModel.submit() },
                        enabled = !state.busy && !locked,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            ShadowBox(alignment = Alignment.TopStart) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AuthField(
                        label = "SERVER",
                        value = state.serverUrl,
                        onValueChange = viewModel::onServerUrl,
                        error = state.serverError,
                        placeholder = "http://192.168.1.5:8080",
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                        onImeAction = { focus.clearFocus() },
                        enabled = !state.busy
                    )
                    Text(
                        text = "Your Musitify server. Use HTTPS for anything outside your home network.",
                        style = adaptiveTypography().labelSmall,
                        color = textSecondary
                    )
                }
            }

            Spacer(Modifier.height(4.dp))
            Text(
                text = "CONTINUE WITHOUT AN ACCOUNT",
                style = adaptiveTypography().labelMedium,
                color = textSecondary,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.2.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !state.busy, onClick = onContinueOffline)
                    .padding(12.dp)
            )
        }
    }
}

internal fun formatCountdown(seconds: Long): String = "%d:%02d".format(seconds / 60, seconds % 60)
