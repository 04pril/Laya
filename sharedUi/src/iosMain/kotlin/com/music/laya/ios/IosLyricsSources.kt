package com.music.laya.ios

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.music.laya.data.lyrics.LyricsSource
import com.music.laya.data.settings.AppSettings
import com.music.laya.ui.screens.RowDivider
import com.music.laya.ui.screens.SettingsGroup
import com.music.laya.ui.screens.SettingsRow

/**
 * Which lyric databases the iOS player asks, and in what order — the iOS
 * counterpart of Android's LyricsSourcesDialog, as a pushed settings page.
 *
 * Tap a row to switch the source on or off; the arrows move it up or down.
 * Priority and participation are independent, as on Android: a switched-off
 * source keeps its place for when it is switched back on. The last source
 * left on cannot be switched off — an empty list is the same as lyrics off,
 * and there is already a switch for that.
 */
@Composable
internal fun IosLyricsSourcesScreen(bottom: Dp) {
    val savedOrder by AppSettings.lyricsSourceOrder.collectAsState()
    val selected by AppSettings.lyricsSources.collectAsState()
    val prioritizeSyllableSync by AppSettings.prioritizeSyllableSync.collectAsState()
    val paxSenixApiKey by AppSettings.paxSenixApiKey.collectAsState()
    val order = remember(savedOrder) { LyricsSource.ordered(savedOrder) }
    var editingPaxSenixKey by remember { mutableStateOf(false) }

    fun move(source: LyricsSource, by: Int) {
        val from = order.indexOf(source)
        val to = (from + by).coerceIn(0, order.lastIndex)
        if (from < 0 || from == to) return
        AppSettings.setLyricsSourceOrder(order.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun toggle(source: LyricsSource) {
        val on = source in selected
        if (on && selected.size <= 1) return
        AppSettings.setLyricsSources(if (on) selected - source else selected + source)
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = 62.dp, bottom = bottom + 24.dp),
    ) {
        SettingsGroup(
            header = iosText("가사 제공자", "Lyrics providers"),
            footer = iosText(
                "위에 있는 제공자의 가사를 먼저 사용합니다. 눌러서 켜고 끄고, 화살표로 순서를 바꿉니다.",
                "Lyrics from providers higher up are used first. Tap to switch one on or off; use the arrows to reorder.",
            ),
        ) {
            order.forEachIndexed { index, source ->
                if (index > 0) RowDivider()
                val on = source in selected
                SettingsRow(
                    title = source.label,
                    subtitle = source.detail,
                    onClick = { toggle(source) },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                tint = if (on) MaterialTheme.colorScheme.primary else Color.Transparent,
                                modifier = Modifier.size(20.dp),
                            )
                            IconButton(onClick = { move(source, -1) }, enabled = index > 0) {
                                Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = iosText("위로", "Move up"))
                            }
                            IconButton(onClick = { move(source, 1) }, enabled = index < order.lastIndex) {
                                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = iosText("아래로", "Move down"))
                            }
                        }
                    },
                )
            }
        }

        SettingsGroup(
            footer = iosText(
                "켜면 줄 단위 가사를 찾아도 바로 쓰지 않고, 순서대로 음절 단위 가사를 더 찾아봅니다.",
                "When on, a line-synced lyric is held back while the rest of the list is checked for a word-synced one.",
            ),
        ) {
            SettingsRow(
                title = iosText("음절 싱크 가사 우선", "Prefer word-synced lyrics"),
                onClick = { AppSettings.setPrioritizeSyllableSync(!prioritizeSyllableSync) },
                trailing = {
                    Switch(
                        checked = prioritizeSyllableSync,
                        onCheckedChange = AppSettings::setPrioritizeSyllableSync,
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = MaterialTheme.colorScheme.primary,
                            checkedBorderColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                },
            )
            RowDivider()
            SettingsRow(
                title = iosText("PaxSenix API 키", "PaxSenix API key"),
                value = if (paxSenixApiKey.isBlank()) iosText("없음", "Not set") else iosText("설정됨", "Set"),
                onClick = { editingPaxSenixKey = true },
            )
            RowDivider()
            SettingsRow(
                title = iosText("기본값으로 되돌리기", "Reset to default"),
                onClick = AppSettings::resetLyricsSourceSettings,
            )
        }
    }

    if (editingPaxSenixKey) {
        var input by remember { mutableStateOf(paxSenixApiKey) }
        AlertDialog(
            onDismissRequest = { editingPaxSenixKey = false },
            title = { Text(iosText("PaxSenix API 키", "PaxSenix API key")) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    AppSettings.setPaxSenixApiKey(input)
                    editingPaxSenixKey = false
                }) { Text(iosText("저장", "Save")) }
            },
            dismissButton = {
                TextButton(onClick = { editingPaxSenixKey = false }) { Text(iosText("취소", "Cancel")) }
            },
        )
    }
}
