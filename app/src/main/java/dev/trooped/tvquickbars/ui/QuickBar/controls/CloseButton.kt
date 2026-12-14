package dev.trooped.tvquickbars.ui.QuickBar.controls

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.trooped.tvquickbars.R
import dev.trooped.tvquickbars.ui.AnimatedIconButton

@Composable
internal fun CloseButton(
    onClose: () -> Unit,
    contentColor: Color,
    backgroundColor: Color,
    focusRequester: FocusRequester,
    size: Dp = 40.dp
) {
    AnimatedIconButton(
        icon = Icons.Default.Close,
        contentDescription = stringResource(R.string.numeric_value_close),
        onClick = onClose,
        contentColor = contentColor,
        backgroundColor = backgroundColor,
        modifier = Modifier.focusRequester(focusRequester),
        size = size
    )
}
