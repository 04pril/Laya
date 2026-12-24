package com.music.laya.ios

import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch

internal fun <T> widgetSnapshots(read: () -> T) = channelFlow {
    val writes = Channel<Unit>(Channel.CONFLATED)
    // Without Compose UI there is no snapshot manager to flush global player-state writes.
    val registration = Snapshot.registerGlobalWriteObserver { writes.trySend(Unit) }
    val notifications = launch {
        for (write in writes) Snapshot.sendApplyNotifications()
    }
    try {
        snapshotFlow(read).collect { send(it) }
    } finally {
        registration.dispose()
        writes.close()
        notifications.cancel()
    }
}
