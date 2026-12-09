package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.maxLength
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.ui.component.MaxSavedEditorLength
import com.leejlredstar.redefinencm.kmp.ui.component.SearchEditorCorner
import com.leejlredstar.redefinencm.kmp.ui.component.rememberEditorFocus
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons

/**
 * A catalog page's in-page filter field, shown above the rows it filters.
 *
 * The page composes it only while searching. [openRequest] changes each time the field is
 * opened afresh, which asks for the keyboard; a field restored with its page waits for a tap.
 */
@Composable
internal fun CatalogSearchField(
    state: TextFieldState,
    placeholder: String,
    isActive: Boolean,
    openRequest: Int,
    modifier: Modifier = Modifier,
) {
    val editor = rememberEditorFocus(isActive = isActive, openRequest = openRequest)
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(SearchEditorCorner)
    val keyboard = LocalSoftwareKeyboardController.current
    TextField(
        state = state,
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        lineLimits = TextFieldLineLimits.SingleLine,
        inputTransformation = InputTransformation.maxLength(MaxSavedEditorLength),
        leadingIcon = { Icon(AppIcons.Search, contentDescription = null) },
        trailingIcon = {
            if (state.text.isNotEmpty()) {
                IconButton(onClick = { state.setTextAndPlaceCursorAtEnd("") }) {
                    Icon(AppIcons.Clear, contentDescription = strings.clearSearch)
                }
            }
        },
        keyboardOptions = KeyboardOptions(
            imeAction = ImeAction.Search,
            showKeyboardOnFocus = editor.showKeyboardOnFocus,
        ),
        onKeyboardAction = { keyboard?.hide() },
        shape = shape,
        interactionSource = interaction,
        modifier = modifier
            .border(2.dp, if (focused) scheme.outline else Color.Transparent, shape)
            .then(editor.modifier)
            .semantics { contentDescription = placeholder },
        colors = TextFieldDefaults.colors(
            focusedContainerColor = scheme.surfaceContainerHigh,
            unfocusedContainerColor = scheme.surfaceContainerHigh,
            focusedLeadingIconColor = scheme.onSurface,
            unfocusedLeadingIconColor = scheme.onSurfaceVariant,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
    )
}
