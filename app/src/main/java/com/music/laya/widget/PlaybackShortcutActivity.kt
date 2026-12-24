package com.music.laya.widget

import android.app.Activity
import android.os.Bundle

class PlaybackShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MediaWidgetActions.togglePlayback(this)
        finish()
    }

    companion object {
        const val ACTION = "com.music.laya.action.TOGGLE_PLAYBACK"
    }
}
