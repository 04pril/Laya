package com.music.laya.ios

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

fun main() = runBlocking {
    val song = mutableStateOf("Restored")
    val playing = mutableStateOf(false)
    val position = mutableStateOf(0)
    val displays = Channel<Pair<String, Boolean>>(Channel.UNLIMITED)
    val progressApplied = Channel<Unit>(Channel.CONFLATED)
    val progressObserver = Snapshot.registerApplyObserver { changes, _ ->
        if (position in changes) progressApplied.trySend(Unit)
    }
    val publisher = launch {
        widgetSnapshots { song.value to playing.value }.collect { displays.send(it) }
    }

    try {
        withTimeout(5_000) {
            check(displays.receive() == ("Restored" to false))
            playing.value = true
            check(displays.receive() == ("Restored" to true))
            position.value = 1
            progressApplied.receive()
            song.value = "Next"
            check(displays.receive() == ("Next" to true))
            playing.value = false
            check(displays.receive() == ("Next" to false))
        }
    } finally {
        publisher.cancel()
        progressObserver.dispose()
    }
    println("PASS: headless widget snapshots follow playback, not progress")
}
