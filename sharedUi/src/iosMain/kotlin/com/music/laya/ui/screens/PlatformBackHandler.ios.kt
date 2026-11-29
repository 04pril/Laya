package com.music.laya.ui.screens

import androidx.compose.runtime.Composable
import com.music.laya.ui.IosBackHandler

/** iOS: the left-edge back swipe (see [IosBackHandler]). */
@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) = IosBackHandler(enabled, onBack)
