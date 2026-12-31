package me.rerere.rikkahub.service

import java.util.concurrent.CopyOnWriteArrayList

/** Lets microphone entry stop this app's own speech without taking system audio focus. */
internal object TtsPlaybackInterlock {
    private val stopCallbacks = CopyOnWriteArrayList<() -> Unit>()

    fun register(stop: () -> Unit): AutoCloseable {
        stopCallbacks += stop
        return AutoCloseable { stopCallbacks.remove(stop) }
    }

    fun stopPlayback() {
        stopCallbacks.forEach { callback ->
            try {
                callback()
            } catch (_: Throwable) {
                // A disposed player must not prevent other registered players from stopping.
            }
        }
    }
}
