package com.music.laya.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.laya.data.settings.DockLayout
import com.music.laya.data.settings.DockPreferences
import com.music.laya.data.settings.DockTab
import com.music.laya.sharedui.resources.*
import com.music.laya.ui.components.BottomTab
import com.music.laya.ui.components.DragHandle
import com.music.laya.ui.components.rememberReorderState
import com.music.laya.ui.components.reorderableRow
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun DockTab.localizedTab(): BottomTab = when (this) {
    DockTab.Home -> BottomTab(stringResource(Res.string.dock_tab_home), Icons.Filled.Home)
    DockTab.Explore -> BottomTab(stringResource(Res.string.explore), Icons.Filled.Explore)
    DockTab.Radio -> BottomTab(stringResource(Res.string.radio), Icons.Filled.Radio)
    DockTab.Library -> BottomTab(stringResource(Res.string.library), Icons.Filled.LibraryMusic)
    DockTab.Search -> BottomTab(stringResource(Res.string.search), Icons.Filled.Search)
}

@Composable
internal fun DockPreview(
    layout: DockLayout,
    availableTabs: List<DockTab> = DockTab.entries,
    modifier: Modifier = Modifier,
) {
    val visible = layout.visible(availableTabs)
    val detachSearch = visible.size > 1 && visible.last() == DockTab.Search
    val pillTabs = if (detachSearch) visible.dropLast(1) else visible
    val pillShape = RoundedCornerShape(percent = 50)
    val pillHeight = if (layout.showLabels) 54.dp else 46.dp
    val surface = MaterialTheme.colorScheme.surface
    val border = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
    val selectedBg = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    val selectedColor = MaterialTheme.colorScheme.onSurface
    val unselectedColor = MaterialTheme.colorScheme.onSurfaceVariant

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(pillHeight)
                    .clip(pillShape)
                    .background(surface)
                    .border(1.dp, border, pillShape)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                pillTabs.forEachIndexed { index, tab ->
                    val item = tab.localizedTab()
                    val selected = index == 0
                    val tint = if (selected) selectedColor else unselectedColor
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .height(pillHeight - 8.dp)
                            .clip(pillShape)
                            .background(if (selected) selectedBg else surface.copy(alpha = 0f))
                            .padding(horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(item.icon, contentDescription = null, tint = tint, modifier = Modifier.size(19.dp))
                        if (layout.showLabels) {
                            Text(
                                text = item.label,
                                color = tint,
                                fontSize = 10.sp,
                                lineHeight = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (detachSearch) {
                val search = DockTab.Search.localizedTab()
                Box(
                    modifier = Modifier
                        .size(pillHeight)
                        .clip(CircleShape)
                        .background(surface)
                        .border(1.dp, border, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(search.icon, contentDescription = null, tint = unselectedColor, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
internal fun DockTabEditor(layout: DockLayout) {
    val reorder = rememberReorderState(layout.orderedTabs, DockPreferences::setOrder)
    reorder.order.forEachIndexed { index, tab ->
        key(tab) {
            val item = tab.localizedTab()
            val moveUp = stringResource(Res.string.home_move_section_up, item.label)
            val moveDown = stringResource(Res.string.home_move_section_down, item.label)
            val visible = tab !in layout.hidden
            if (index > 0) RowDivider()
            Row(
                modifier = Modifier.fillMaxWidth().reorderableRow(reorder, tab)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .heightIn(min = 56.dp).padding(start = 4.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DragHandle(
                    reorder, tab, stringResource(Res.string.drag_to_reorder),
                    Modifier.size(44.dp).padding(10.dp).semantics {
                        customActions = buildList {
                            if (index > 0) add(CustomAccessibilityAction(moveUp) { DockPreferences.move(tab, -1) })
                            if (index < reorder.order.lastIndex) {
                                add(CustomAccessibilityAction(moveDown) { DockPreferences.move(tab, 1) })
                            }
                        }
                    },
                )
                Icon(item.icon, contentDescription = null, modifier = Modifier.size(22.dp))
                Text(item.label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Switch(
                    checked = visible,
                    onCheckedChange = { DockPreferences.setVisible(tab, it) },
                    enabled = !visible || layout.canHide(tab),
                    modifier = Modifier.semantics { contentDescription = item.label },
                )
            }
        }
    }
    if (layout != DockLayout()) {
        RowDivider()
        TextButton(onClick = DockPreferences::reset, modifier = Modifier.padding(horizontal = 12.dp)) {
            Text(stringResource(Res.string.dock_reset))
        }
    }
}
