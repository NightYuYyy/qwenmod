package me.rerere.tts.controller

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsPlaybackInterlockTest {
    @Test
    fun closingTheSameRegistrationTwiceDoesNotDetachAnotherOwnerOfTheSameCallback() {
        var stops = 0
        val stop = { stops += 1 }
        val first = TtsPlaybackInterlock.register(stop)
        val second = TtsPlaybackInterlock.register(stop)
        try {
            first.close()
            first.close()
            TtsPlaybackInterlock.stopPlayback()
            assertEquals(1, stops)
        } finally {
            second.close()
        }
        TtsPlaybackInterlock.stopPlayback()
        assertEquals(1, stops)
    }

    @Test
    fun disposalDuringAStopSkipsTheDisposedPlayerAndStillStopsTheNextOne() {
        val stops = mutableListOf<String>()
        lateinit var second: AutoCloseable
        val first = TtsPlaybackInterlock.register {
            stops += "first"
            second.close()
        }
        second = TtsPlaybackInterlock.register { stops += "disposed" }
        val last = TtsPlaybackInterlock.register { stops += "last" }
        try {
            TtsPlaybackInterlock.stopPlayback()
            assertEquals(listOf("first", "last"), stops)
        } finally {
            first.close()
            second.close()
            last.close()
        }
    }
}
