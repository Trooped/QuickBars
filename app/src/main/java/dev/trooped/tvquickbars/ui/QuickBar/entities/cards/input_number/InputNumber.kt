package dev.trooped.tvquickbars.ui.QuickBar.entities.cards.input_number

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.trooped.tvquickbars.data.EntityItem
import dev.trooped.tvquickbars.ha.HomeAssistantClient
import dev.trooped.tvquickbars.persistence.SavedEntitiesManager
import dev.trooped.tvquickbars.ui.QuickBar.controls.NumericValueCard
import org.json.JSONObject

@Composable
fun InputNumberEntityCard(
    entity: EntityItem,
    haClient: HomeAssistantClient?,
    savedEntitiesManager: SavedEntitiesManager,
    modifier: Modifier,
    isHorizontal: Boolean,
    isEntityInitialized: Boolean
) {
    NumericValueCard(
        entity = entity,
        haClient = haClient,
        savedEntitiesManager = savedEntitiesManager,
        modifier = modifier,
        isHorizontal = isHorizontal,
        isEntityInitialized = isEntityInitialized,
        onSetValue = { value ->
            haClient?.callServiceAwaitingResult(
                "input_number", "set_value", entity.id, JSONObject().put("value", value)
            ) == true
        }
    )
}
