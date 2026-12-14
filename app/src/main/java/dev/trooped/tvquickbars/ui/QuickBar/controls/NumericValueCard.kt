package dev.trooped.tvquickbars.ui.QuickBar.controls

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.trooped.tvquickbars.R
import dev.trooped.tvquickbars.data.EntityAction
import dev.trooped.tvquickbars.data.EntityItem
import dev.trooped.tvquickbars.data.PressType
import dev.trooped.tvquickbars.ha.ConnectionState
import dev.trooped.tvquickbars.ha.HomeAssistantClient
import dev.trooped.tvquickbars.persistence.SavedEntitiesManager
import dev.trooped.tvquickbars.ui.AnimatedIconButton
import dev.trooped.tvquickbars.ui.EntityIconMapper
import dev.trooped.tvquickbars.ui.QuickBar.entities.cards.light.rememberDebouncedAction
import dev.trooped.tvquickbars.ui.ValuePill
import dev.trooped.tvquickbars.utils.EntityActionExecutor
import kotlinx.coroutines.delay
import java.math.BigDecimal
import java.text.DecimalFormatSymbols

private const val ExpandDurationMillis = 300

@Composable
internal fun NumericValueCard(
    entity: EntityItem,
    haClient: HomeAssistantClient?,
    savedEntitiesManager: SavedEntitiesManager,
    modifier: Modifier,
    isHorizontal: Boolean,
    isEntityInitialized: Boolean,
    onSetValue: (Double) -> Unit
) {
    val attributes = entity.attributes
    val range = remember(attributes) {
        attributes?.let {
            NumericValueRange.from(it.optString("min"), it.optString("max"), it.optString("step"))
        }
    }
    val unit = attributes?.optString("unit_of_measurement").orEmpty().trim().takeUnless { it == "null" }.orEmpty()
    val currentValue = remember(entity.state) { entity.state.toEntityDecimal() }
    val connection = haClient?.connectionState?.collectAsState()?.value
    val canEdit = connection is ConnectionState.Connected && entity.isAvailable && currentValue != null && range != null

    var expanded by remember(entity.id) { mutableStateOf(false) }
    var restoreFocus by remember(entity.id) { mutableStateOf(false) }
    val cardFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    val bringIntoView = remember { BringIntoViewRequester() }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val backgroundColor = colorResource(R.color.md_theme_surfaceVariant)
    val contentColor = colorResource(R.color.md_theme_onSurface)
    val decimalSeparator = DecimalFormatSymbols.getInstance().decimalSeparator

    fun display(value: BigDecimal) = value.toPlainString().replace('.', decimalSeparator)

    val sendValue by rememberUpdatedState<(BigDecimal?) -> Unit> { value ->
        if (canEdit && value != null && range?.accepts(value) == true && haClient?.isConnected() == true) {
            onSetValue(value.toDouble())
        }
    }
    val (localValue, updateValue) = rememberDebouncedAction(currentValue, onSend = { sendValue(it) })

    LaunchedEffect(expanded) {
        if (expanded) {
            closeFocus.requestFocus()
            delay(ExpandDurationMillis.toLong())
            bringIntoView.bringIntoView()
        } else if (restoreFocus) {
            cardFocus.requestFocus()
            restoreFocus = false
        }
    }

    fun handlePress(press: PressType) {
        if (!isEntityInitialized) return
        EntityActionExecutor.perform(entity, press, haClient, savedEntitiesManager, onExpand = {
            if (canEdit) expanded = true
        })
    }

    val doubleAction = entity.pressActions[PressType.DOUBLE]
    val onDoubleClick: (() -> Unit)? = if (doubleAction != null && doubleAction != EntityAction.Default) {
        { handlePress(PressType.DOUBLE) }
    } else null
    Card(
        modifier = modifier
            .bringIntoViewRequester(bringIntoView)
            .then(if (expanded) Modifier else Modifier.focusRequester(cardFocus).combinedClickable(
                interactionSource = interaction,
                indication = ripple(),
                onClick = { handlePress(PressType.SINGLE) },
                onLongClick = { handlePress(PressType.LONG) },
                onDoubleClick = onDoubleClick
            )),
        shape = RoundedCornerShape(8.dp),
        border = if (focused && !expanded) BorderStroke(3.dp, Color.White) else null,
        colors = CardDefaults.cardColors(containerColor = backgroundColor, contentColor = contentColor)
    ) {
        val unavailable = stringResource(R.string.numeric_value_unavailable)
        fun valueText(value: BigDecimal?) = when {
            value == null -> unavailable
            unit == "%" -> "${display(value)}%"
            unit.isBlank() -> display(value)
            else -> "${display(value)} $unit"
        }
        val summary: @Composable (Modifier) -> Unit = { summaryModifier ->
            Column(
                modifier = summaryModifier.padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(painterResource(EntityIconMapper.getDisplayIconForEntity(entity)), null, Modifier.size(24.dp))
                Text(
                    entity.customName.ifBlank { entity.friendlyName.ifBlank { entity.id } },
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                // Reserve the collapsed value's line height while the value is shown in the controls.
                Text(
                    text = if (expanded) "" else valueText(currentValue),
                    minLines = 1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        val controls: @Composable () -> Unit = {
            val decrease = localValue?.let { range?.previous(it) }
            val increase = localValue?.let { range?.next(it) }
            val buttonSize = if (isHorizontal) 36.dp else 32.dp
            Row(
                modifier = if (isHorizontal) Modifier else Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AnimatedIconButton(
                    icon = Icons.Default.Remove,
                    contentDescription = stringResource(R.string.numeric_value_decrease),
                    onClick = { if (canEdit && decrease != null) updateValue(decrease) },
                    contentColor = contentColor,
                    backgroundColor = backgroundColor,
                    size = buttonSize,
                    enabled = expanded && canEdit && decrease != null
                )
                ValuePill(
                    text = valueText(localValue),
                    contentColor = contentColor,
                    backgroundColor = backgroundColor,
                    minWidth = 44.dp,
                    height = buttonSize,
                    modifier = if (isHorizontal) Modifier.widthIn(max = 100.dp) else Modifier.weight(1f, fill = false),
                    fitSingleLine = true
                )
                AnimatedIconButton(
                    icon = Icons.Default.Add,
                    contentDescription = stringResource(R.string.numeric_value_increase),
                    onClick = { if (canEdit && increase != null) updateValue(increase) },
                    contentColor = contentColor,
                    backgroundColor = backgroundColor,
                    size = buttonSize,
                    enabled = expanded && canEdit && increase != null
                )
            }
        }
        val close: @Composable () -> Unit = {
            CloseButton(
                onClose = {
                    expanded = false
                    restoreFocus = true
                },
                contentColor = contentColor,
                backgroundColor = backgroundColor,
                focusRequester = closeFocus,
                size = 36.dp
            )
        }

        if (isHorizontal) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                summary(
                    Modifier.heightIn(min = 88.dp)
                        .animateContentSize(tween(ExpandDurationMillis))
                        .then(if (expanded) Modifier.widthIn(min = 56.dp, max = 120.dp) else Modifier.width(120.dp))
                )
                AnimatedVisibility(
                    visible = expanded,
                    enter = expandHorizontally(tween(ExpandDurationMillis), expandFrom = Alignment.Start),
                    exit = shrinkHorizontally(tween(ExpandDurationMillis), shrinkTowards = Alignment.Start)
                ) {
                    Row(
                        modifier = Modifier.padding(end = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        VerticalDivider(Modifier.height(52.dp), color = contentColor.copy(alpha = 0.2f))
                        controls()
                        close()
                    }
                }
            }
        } else {
            Column(Modifier.fillMaxWidth()) {
                summary(Modifier.fillMaxWidth())
                AnimatedVisibility(
                    visible = expanded,
                    enter = expandVertically(tween(ExpandDurationMillis), expandFrom = Alignment.Top),
                    exit = shrinkVertically(tween(ExpandDurationMillis), shrinkTowards = Alignment.Top)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(bottom = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HorizontalDivider(color = contentColor.copy(alpha = 0.2f))
                        controls()
                        close()
                    }
                }
            }
        }
    }
}
