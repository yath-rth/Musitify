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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yatharth.musitify.ui.theme.adaptiveTypography
import com.yatharth.musitify.ui.theme.cardBorder
import com.yatharth.musitify.ui.theme.danger
import com.yatharth.musitify.ui.theme.itemsBg
import com.yatharth.musitify.ui.theme.text
import com.yatharth.musitify.ui.theme.textSecondary

/**
 * A labelled Tracknix input (outlined card, hard shadow) with an error line under it.
 * Password fields hide their text, offer a show/hide toggle and tell autofill what they are.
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
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Next,
    onImeAction: () -> Unit = {},
    contentType: ContentType? = null,
    enabled: Boolean = true,
) {
    var revealed by rememberSaveable { mutableStateOf(false) }
    val shape = RoundedCornerShape(5.dp)
    val borderColor = if (error != null) danger else cardBorder

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            style = adaptiveTypography().labelMedium,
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
                    .then(
                        if (contentType != null) Modifier.semantics { this.contentType = contentType }
                        else Modifier
                    ),
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                placeholder = {
                    Text(placeholder, style = adaptiveTypography().bodyMedium, color = textSecondary)
                },
                singleLine = true,
                isError = error != null,
                textStyle = adaptiveTypography().bodyMedium,
                visualTransformation =
                    if (isPassword && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (isPassword) KeyboardType.Password else keyboardType,
                    imeAction = imeAction,
                    autoCorrectEnabled = false,
                ),
                keyboardActions = KeyboardActions(onAny = { onImeAction() }),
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
                style = adaptiveTypography().labelSmall,
                modifier = Modifier.padding(start = 4.dp)
            )
        }
    }
}

/** Full-width action button. [enabled] = false greys it out and ignores taps. */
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
        !enabled -> com.yatharth.musitify.ui.theme.disableButtonColor
        destructive -> danger.copy(alpha = 0.15f)
        primary -> com.yatharth.musitify.ui.theme.primaryAction.copy(alpha = 0.2f)
        else -> itemsBg
    }
    CustomButton(
        modifier = modifier,
        onClick = { if (enabled) onClick() },
        bgColor = tint
    ) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = androidx.compose.ui.Alignment.Center) {
            Text(
                text = label,
                style = adaptiveTypography().labelLarge,
                color = when {
                    !enabled -> textSecondary
                    destructive -> danger
                    else -> text
                },
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.5.sp,
                modifier = Modifier.padding(vertical = 14.dp, horizontal = 16.dp)
            )
        }
    }
}
