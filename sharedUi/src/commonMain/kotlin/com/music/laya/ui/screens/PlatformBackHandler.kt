package com.music.laya.ui.screens

import androidx.compose.runtime.Composable

/** System Back while [enabled]: Android's back, iOS's left-edge swipe; a no-op on the desktop. */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)
