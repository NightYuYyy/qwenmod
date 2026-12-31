package me.rerere.rikkahub.ui.floating

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRVoiceTurn
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.AdmissionRejectReason
import me.rerere.rikkahub.service.FloatingBallForegroundStartHandshake
import me.rerere.rikkahub.service.InputAdmissionDecision
import me.rerere.rikkahub.service.SteerTiming
import me.rerere.rikkahub.service.TtsPlaybackInterlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class FloatingBallInterruptionControllerTest {
    // Only the Android start/stop requests are fake. Admission, token expiry and timeouts run as in the service.
    private class Service : FloatingBallRecordingLease {
        val handshake = FloatingBallForegroundStartHandshake()
        val starts = mutableListOf<String>()
        var releases = 0

        override suspend fun acquire() = handshake.acquire(start = { starts += it }, release = ::release)

        override fun release() {
            releases++
        }
    }

    private class Recorder : ASRController {
        override val state = MutableStateFlow(ASRState())
        lateinit var transcript: (String) -> Unit
        var starts = 0
        var stops = 0
        var disposals = 0

        override fun start(onTranscriptChange: (String) -> Unit) {
            starts++
            transcript = onTranscriptChange
        }

        override fun stop() {
            stops++
        }

        override fun dispose() {
            disposals++
        }
    }

    private class Rig(private val scope: TestScope) {
        val id = Uuid.random()
        var mode = FloatingBallExecutionMode.VIRTUAL_SCREEN
        var permission = true
        val service = Service()
        val recorders = mutableListOf<Recorder>()
        val stopped = mutableListOf<Uuid>()
        val sent = mutableListOf<Pair<Uuid, String>>()
        val drafts = mutableListOf<Pair<Uuid, String>>()
        val saved = CompletableDeferred<Boolean>()
        val notices = mutableListOf<Int>()
        var decision: InputAdmissionDecision = InputAdmissionDecision.Reject(AdmissionRejectReason.EMPTY)
        val controller = FloatingBallInterruptionController(
            scope = scope,
            currentTarget = { FloatingBallTarget(id, mode) },
            currentMode = { mode },
            recordingLease = service,
            isScreenInteractive = { true },
            hasPermission = { permission },
            createAsr = { Recorder().also { recorders += it } },
            stopGeneration = { stopped += it },
            enqueue = { conversation, parts ->
                sent += conversation to (parts.single() as UIMessagePart.Text).text
                decision
            },
            saveDraft = { conversation, text ->
                drafts += conversation to text
                saved.await()
            },
            strings = { "string-$it" },
            show = { notices += it },
            elapsedRealtime = { scope.testScheduler.currentTime },
        )
        val state get() = controller.state.value

        fun hold() {
            controller.onPointerDown()
            controller.onLongPress()
            scope.runCurrent()
        }

        fun record(): Recorder {
            hold()
            assertTrue(service.handshake.complete(service.starts.last(), true))
            scope.runCurrent()
            return recorders.last()
        }

        fun releaseWithFinal(text: String) {
            record().state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = text))
            assertFalse(controller.onPointerUp())
            scope.runCurrent()
            assertEquals(FloatingBallPhase.CONFIRMING, state.phase)
            scope.advanceTimeBy(floatingBallConfirmationTimeout(text))
            scope.runCurrent()
        }

        fun assertPendingDraft(text: String, phase: FloatingBallPhase) {
            // Stay suspended past the normal feedback clear time.
            scope.advanceTimeBy(1_000)
            scope.runCurrent()
            assertEquals(listOf(id to text), drafts)
            assertEquals(phase, state.phase)
            assertEquals(text, state.finalText.ifBlank { state.transcript })
            assertTrue(notices.isEmpty())
        }

        fun assertRetainedError(text: String) {
            scope.advanceTimeBy(5_000)
            scope.runCurrent()
            assertEquals(FloatingBallPhase.ERROR, state.phase)
            assertEquals(id, state.conversationId)
            assertEquals(text, state.finalText)
            assertEquals("string-${R.string.floating_ball_draft_save_failed}", state.message)
            assertEquals(listOf(R.string.floating_ball_draft_save_failed), notices)
        }
    }

    @Test
    fun onlyTheMatchingForegroundAcknowledgementCanConstructAndStartAsr() = runTest {
        val r = Rig(this)
        var startsAtTtsStop = -1
        val registration = TtsPlaybackInterlock.register { startsAtTtsStop = r.recorders.single().starts }
        try {
            r.hold()
            r.controller.onLongPress() // FloatingX and the pointer loop may both report this hold.
            assertFalse(r.service.handshake.complete("unrelated", true))
            advanceTimeBy(2_999)
            runCurrent()
            assertTrue(r.recorders.isEmpty())
            val token = r.service.starts.single()
            assertTrue(r.service.handshake.complete(token, true))
            runCurrent()
            assertFalse(r.service.handshake.complete(token, true))
            assertEquals(0, startsAtTtsStop)
            assertEquals(1, r.recorders.single().starts)
            assertEquals(FloatingBallPhase.RECORDING, r.state.phase)
            r.controller.onPointerCancel()
            assertEquals(1, r.recorders.single().stops)
            assertEquals(1, r.recorders.single().disposals)
            assertEquals(1, r.service.releases)
        } finally {
            registration.close()
        }
    }

    @Test
    fun permissionAndForegroundDenialNeverConstructAsr() = runTest {
        val r = Rig(this)
        r.permission = false
        r.hold()
        assertTrue(r.service.starts.isEmpty())
        assertEquals(R.string.floating_ball_mic_permission, r.notices.single())
        assertFalse(r.controller.onPointerUp())

        r.permission = true
        r.hold()
        val token = r.service.starts.single()
        assertTrue(r.service.handshake.complete(token, false))
        runCurrent()
        assertEquals(FloatingBallPhase.ERROR, r.state.phase)
        assertEquals(R.string.floating_ball_recording_service_failed, r.notices.last())
        assertFalse(r.service.handshake.complete(token, true))
        assertTrue(r.recorders.isEmpty())
        assertFalse(r.controller.onPointerUp())
    }

    @Test
    fun timedOutStartStopsServiceAndLateSuccessCannotAdmitTheNextHold() = runTest {
        val r = Rig(this)
        r.hold()
        val expired = r.service.starts.single()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(1, r.service.releases)
        assertEquals(R.string.floating_ball_recording_service_failed, r.notices.single())
        assertFalse(r.controller.onPointerUp())

        r.hold()
        assertFalse(r.service.handshake.complete(expired, true))
        advanceTimeBy(800)
        runCurrent()
        assertTrue(r.recorders.isEmpty())
        assertTrue(r.service.handshake.complete(r.service.starts.last(), true))
        runCurrent()
        assertEquals(1, r.recorders.single().starts)
        assertEquals(1, r.service.releases)
        r.controller.onPointerCancel()
    }

    @Test
    fun releasingBeforeAdmissionAndCancellingAnUndeliveredSuccessBothReleaseTheLease() = runTest {
        val r = Rig(this)
        r.hold()
        val token = r.service.starts.single()
        assertFalse(r.controller.onPointerUp())
        runCurrent()
        assertEquals(1, r.service.releases)
        assertFalse(r.service.handshake.complete(token, true))

        r.hold()
        assertTrue(r.service.handshake.complete(r.service.starts.last(), true))
        r.controller.onPointerCancel()
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(2, r.service.releases)
        assertTrue(r.recorders.isEmpty())
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
    }

    @Test
    fun destroyedServiceDisposesCaptureWithoutStartingAnotherStopRequest() = runTest {
        val r = Rig(this)
        val old = r.record()
        r.controller.cleanup(releaseRecordingService = false)
        assertEquals(1, old.stops)
        assertEquals(1, old.disposals)
        assertEquals(0, r.service.releases)
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
        assertFalse(r.controller.onPointerUp())

        val current = r.record()
        current.transcript("new")
        old.transcript("late")
        assertEquals("new", r.state.transcript)
        r.controller.onPointerCancel()
        assertEquals(1, r.service.releases)
    }

    @Test
    fun cancellationDuringFinalizationCannotDisposeTwiceOrClearAnImmediateRetry() = runTest {
        val r = Rig(this)
        val old = r.record()
        assertFalse(r.controller.onPointerUp())
        runCurrent()
        assertEquals(1, old.stops)
        r.controller.onModeChanged(FloatingBallExecutionMode.MAIN_SCREEN)
        assertEquals(FloatingBallPhase.CANCELLED, r.state.phase)

        val next = r.record()
        old.state.value = ASRState(voiceTurn = ASRVoiceTurn(speechEnded = true, finalText = "late"))
        advanceTimeBy(16_000)
        assertEquals(1, old.stops)
        assertEquals(1, old.disposals)
        assertEquals(1, r.service.releases)
        assertEquals(0, next.disposals)
        assertEquals(FloatingBallPhase.RECORDING, r.state.phase)
        assertTrue(r.sent.isEmpty())
        assertTrue(r.drafts.isEmpty())
        r.controller.onPointerCancel()
    }

    @Test
    fun onlyTapRequestsExpansionAndMainScreenLongPressStopsOnce() = runTest {
        val r = Rig(this)
        r.controller.onPointerDown()
        assertTrue(r.controller.onPointerUp())
        assertFalse(r.controller.onPointerUp())
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)

        r.controller.onPointerDown()
        r.controller.onDragStart()
        r.controller.onLongPress()
        assertFalse(r.controller.onPointerUp())
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)

        r.mode = FloatingBallExecutionMode.MAIN_SCREEN
        r.hold()
        r.controller.onLongPress()
        assertFalse(r.controller.onPointerUp())
        assertFalse(r.controller.onPointerUp())
        advanceTimeBy(701)
        assertEquals(listOf(r.id), r.stopped)
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
        assertTrue(r.service.starts.isEmpty())
        assertEquals(0, r.service.releases)
    }

    @Test
    fun initialIdleAndPermissionLossNeverInstallAnInteractionWindow() = runTest {
        val r = Rig(this)
        val visibility = mutableListOf<Boolean>()
        var disposed = false
        fun render(permitted: Boolean = true) {
            disposed = false
            renderFloatingBallInteraction(r.state.phase, permitted, { disposed = true }) { visibility += it }
        }

        render()
        assertTrue(visibility.isEmpty())
        r.record()
        render()
        assertEquals(listOf(true), visibility)
        render(permitted = false)
        assertTrue(disposed)
        r.controller.onPointerCancel()
        advanceTimeBy(701)
        render()
        assertEquals(listOf(true), visibility)
        assertTrue(disposed)
    }

    @Test
    fun providerFailureWaitsForPartialDraftBeforeShowingErrorAndClearing() = runTest {
        val r = Rig(this)
        val recorder = r.record()
        recorder.transcript("early")
        recorder.state.value = ASRState(transcript = "partial", errorMessage = "offline")
        assertFalse(r.controller.onPointerUp())
        r.assertPendingDraft("partial", FloatingBallPhase.TRANSCRIBING)
        assertEquals(1, recorder.disposals)
        assertEquals(1, r.service.releases)
        r.saved.complete(true)
        runCurrent()
        assertEquals(R.string.floating_ball_asr_failed, r.notices.single())
        assertEquals("partial", r.state.transcript)
        advanceTimeBy(701)
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
        assertTrue(r.sent.isEmpty())
    }

    @Test
    fun recognitionTimeoutNeverSendsPartialTextAndRetainsItOnWriteException() = runTest {
        val r = Rig(this)
        r.record().transcript("unfinished")
        assertFalse(r.controller.onPointerUp())
        advanceTimeBy(15_000)
        runCurrent()
        r.assertPendingDraft("unfinished", FloatingBallPhase.TRANSCRIBING)
        r.saved.completeExceptionally(IOException("disk full"))
        r.assertRetainedError("unfinished")
        assertTrue(r.sent.isEmpty())
    }

    @Test
    fun admittedFinalsShowSentOrQueuedWithoutSavingDrafts() = runTest {
        val r = Rig(this)
        r.decision = InputAdmissionDecision.Steer("first", SteerTiming.NEXT_STEP)
        r.releaseWithFinal("first")
        assertEquals(FloatingBallPhase.SENT, r.state.phase)
        r.decision = InputAdmissionDecision.Queue()
        r.releaseWithFinal("second")
        assertEquals(FloatingBallPhase.QUEUED, r.state.phase)
        assertEquals(listOf(r.id to "first", r.id to "second"), r.sent)
        assertEquals(listOf(R.string.floating_ball_sent, R.string.floating_ball_queued), r.notices)
        assertTrue(r.drafts.isEmpty())
    }

    @Test
    fun rejectedFinalReportsDraftedOnlyAfterSuccessfulWrite() = runTest {
        val r = Rig(this)
        r.releaseWithFinal("change course")
        assertEquals(listOf(r.id to "change course"), r.sent)
        r.assertPendingDraft("change course", FloatingBallPhase.CONFIRMING)
        r.saved.complete(true)
        runCurrent()
        assertEquals(FloatingBallPhase.DRAFTED, r.state.phase)
        assertEquals(R.string.floating_ball_rejected, r.notices.single())
        assertEquals("change course", r.state.finalText)
        advanceTimeBy(701)
        assertEquals(FloatingBallPhase.IDLE, r.state.phase)
    }

    @Test
    fun rejectedFinalSurvivesFailedWriteWithoutASuccessNoticeOrDelayedClear() = runTest {
        val r = Rig(this)
        r.releaseWithFinal("keep this")
        r.assertPendingDraft("keep this", FloatingBallPhase.CONFIRMING)
        r.saved.complete(false)
        r.assertRetainedError("keep this")
        assertEquals(listOf(r.id to "keep this"), r.sent)
    }
}
