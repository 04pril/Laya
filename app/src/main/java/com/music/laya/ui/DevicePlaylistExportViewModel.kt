package com.music.laya.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.laya.ui.screens.DevicePlaylistExports

/** Holds the exports across the activity recreations a day/night change causes. */
class DevicePlaylistExportViewModel : ViewModel() {
    val exports = DevicePlaylistExports(viewModelScope)
}
