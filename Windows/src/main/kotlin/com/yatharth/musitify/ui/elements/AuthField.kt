package com.yatharth.musitify.ui.elements

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yatharth.musitify.ui.theme.cardBorder
import com.yatharth.musitify.ui.theme.danger
import com.yatharth.musitify.ui.theme.itemsBg
import com.yatharth.musitify.ui.theme.primaryAction
import com.yatharth.musitify.ui.theme.text
import com.yatharth.musitify.ui.theme.textSecondary

/**
 * A labelled Tracknix input (outlined card, hard shadow) with an error line under it
 * (Android `AuthField`). Password fields hide their text and offer a show/hide toggle.
 * Enter calls [onSubmit] when given; Tab moves to the next field.
 */
@Composable
fun AuthField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    error: String? = null,
    placeholder: String = "",
    isPassword: Boolean = false,
    onSubmit: (() -> Unit)? = null,
    enabled: Boolean = true,
) {
    var revealed by remember { mutableStateOf(false) }
    val currentOnSubmit by rememberUpdatedState(onSubmit)
    val shape = RoundedCornerShape(5.dp)
    val borderColor = if (error != null) danger else cardBorder

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = textSecondary,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 1.2.sp
        )
        Box(modifier = Modifier.fillMaxWidth().padding(end = 4.dp, bottom = 4.dp)) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .offset(4.dp, 4.dp)
                    .background(borderColor, shape)
            )
            OutlinedTextField(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(itemsBg, shape)
                    .border(1.5.dp, borderColor, shape)
                    .trackTextFieldFocus()
                    .onPreviewKeyEvent { e ->
                        val submit = currentOnSubmit
                        if (submit != null && e.type == KeyEventType.KeyDown &&
                            (e.key == Key.Enter || e.key == Key.NumPadEnter)
                        ) {
                            submit()
                            true
                        } else false
                    },
                value = value,
                onValueChange = { v -> onValueChange(v.replace("\t", "").replace("\n", "")) },
                enabled = enabled,
                placeholder = {
                    Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = textSecondary)
                },
                singleLine = true,
                isError = error != null,
                textStyle = MaterialTheme.typography.bodyMedium,
                visualTransformation =
                    if (isPassword && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
                trailingIcon = if (isPassword) {
                    {
                        IconButton(onClick = { revealed = !revealed }) {
                            Icon(
                                imageVector = if (revealed) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                contentDescription = if (revealed) "Hide password" else "Show password",
                                tint = cardBorder
                            )
                        }
                    }
                } else null,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = text,
                    unfocusedTextColor = text,
                    disabledTextColor = textSecondary,
                    focusedContainerColor = itemsBg,
                    unfocusedContainerColor = itemsBg,
                    disabledContainerColor = itemsBg,
                    errorContainerColor = itemsBg,
                    errorTextColor = text,
                    cursorColor = text,
                    errorCursorColor = text,
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    disabledBorderColor = Color.Transparent,
                    errorBorderColor = Color.Transparent,
                )
            )
        }
        if (error != null) {
            Text(
                text = error,
                color = danger,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(start = 4.dp)
            )
        }
    }
}

/** Full-width action button. [enabled] = false greys it out and ignores clicks. */
@Composable
fun AuthButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    primary: Boolean = true,
) {
    val tint = when {
        !enabled -> cardBorder.copy(alpha = 0.08f)
        destructive -> danger.copy(alpha = 0.15f)
        primary -> primaryAction.copy(alpha = 0.2f)
        else -> itemsBg
    }
    CustomButton(
        modifier = modifier,
        onClick = { if (enabled) onClick() },
        bgColor = tint
    ) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = when {
                    !enabled -> textSecondary
                    destructive -> danger
                    else -> text
                },
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.5.sp,
                modifier = Modifier.padding(vertical = 12.dp, horizontal = 16.dp)
            )
        }
    }
}
