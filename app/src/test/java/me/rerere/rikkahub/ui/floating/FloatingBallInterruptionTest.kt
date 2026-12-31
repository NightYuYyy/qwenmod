package me.rerere.rikkahub.ui.floating

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class FloatingBallInterruptionTest {
    private val conversation = Uuid.random()
    private val virtual = FloatingBallTarget(conversation, FloatingBallExecutionMode.VIRTUAL_SCREEN)
    private val main = FloatingBallTarget(conversation, FloatingBallExecutionMode.MAIN_SCREEN)

    @Test
    fun tapAndDragAreArbitratedBeforeLongPress() {
        val tap = FloatingBallGestureArbiter()
        tap.press(virtual)
        assertEquals(FloatingBallGestureArbiter.Effect.Tap, tap.release())

        val drag = FloatingBallGestureArbiter(touchSlop = 8f)
        drag.press(virtual, x = 10f, y = 10f)
        assertEquals(FloatingBallGestureArbiter.Effect.Drag, drag.move(19f, 10f))
        assertEquals(FloatingBallGestureArbiter.Effect.None, drag.longPress(FloatingBallExecutionMode.VIRTUAL_SCREEN))
        assertEquals(FloatingBallGestureArbiter.Effect.None, drag.release())
    }

    @Test
    fun longPressLocksTargetAndCancelsOnScreenSwitch() {
        val arbiter = FloatingBallGestureArbiter()
        arbiter.press(virtual)
        assertEquals(
            FloatingBallGestureArbiter.Effect.Record(virtual),
            arbiter.longPress(FloatingBallExecutionMode.VIRTUAL_SCREEN)
        )
        assertEquals(
            FloatingBallGestureArbiter.Effect.CancelRecording,
            arbiter.modeChanged(FloatingBallExecutionMode.MAIN_SCREEN)
        )
        assertEquals(FloatingBallGestureArbiter.Effect.None, arbiter.release())
    }

    @Test
    fun mainScreenLongPressStopsOnceAndNeverRecords() {
        val arbiter = FloatingBallGestureArbiter()
        arbiter.press(main)
        assertEquals(
            FloatingBallGestureArbiter.Effect.Stop(main),
            arbiter.longPress(FloatingBallExecutionMode.MAIN_SCREEN)
        )
        assertEquals(FloatingBallGestureArbiter.Effect.None, arbiter.longPress(FloatingBallExecutionMode.MAIN_SCREEN))
        assertTrue(arbiter.release() == FloatingBallGestureArbiter.Effect.None)
    }

    @Test
    fun noTaskIsPromptedWithoutMicOrStopAction() {
        val arbiter = FloatingBallGestureArbiter()
        arbiter.press(null)
        assertEquals(FloatingBallGestureArbiter.Effect.Prompt, arbiter.longPress(FloatingBallExecutionMode.NONE))
        assertEquals(FloatingBallGestureArbiter.Effect.None, arbiter.release())
    }

    @Test
    fun confirmationTimeoutIsShortAndBounded() {
        assertEquals(2_000L, floatingBallConfirmationTimeout("short"))
        assertTrue(floatingBallConfirmationTimeout("x".repeat(200)) in 2_000L..4_000L)
        assertEquals(4_000L, floatingBallConfirmationTimeout("x".repeat(400)))
    }
}
