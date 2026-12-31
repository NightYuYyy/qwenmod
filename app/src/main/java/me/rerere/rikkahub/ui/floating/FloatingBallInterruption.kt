package me.rerere.rikkahub.ui.floating

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.pages.chat.createVoiceAsr
import okhttp3.OkHttpClient
import kotlin.math.min
import kotlin.uuid.Uuid

internal enum class FloatingBallExecutionMode {
    NONE,
    VIRTUAL_SCREEN,
    MAIN_SCREEN,
}

internal data class FloatingBallTarget(
    val conversationId: Uuid,
    val mode: FloatingBallExecutionMode,
)

internal enum class FloatingBallPhase {
    IDLE,
    ARMED,
    DRAGGING,
    RECORDING,
    TRANSCRIBING,
    CONFIRMING,
    SENT,
    CANCELLED,
    PROMPT,
    ERROR,
}

internal data class FloatingBallInteractionState(
    val phase: FloatingBallPhase = FloatingBallPhase.IDLE,
    val mode: FloatingBallExecutionMode = FloatingBallExecutionMode.NONE,
    val conversationId: Uuid? = null,
    val transcript: String = "",
    val finalText: String = "",
    val remainingMillis: Long = 0L,
    val message: String? = null,
)

internal fun floatingBallConfirmationTimeout(text: String): Long =
    (2_000L + (text.length / 20) * 500L).coerceAtMost(4_000L)

/**
 * Pure gesture arbitration for the floating ball. The host owns pointer delivery and this class
 * guarantees that each press has one outcome, and that the press-time target cannot be replaced by
 * a later conversation or execution-screen update.
 */
internal class FloatingBallGestureArbiter(
    private val touchSlop: Float = 12f,
) {
    private var phase = FloatingBallPhase.IDLE
    private var target: FloatingBallTarget? = null
    private var downX = 0f
    private var downY = 0f

    internal sealed interface Effect {
        data object None : Effect
        data object Tap : Effect
        data object Drag : Effect
        data object Prompt : Effect
        data class Record(val target: FloatingBallTarget) : Effect
        data class Stop(val target: FloatingBallTarget) : Effect
        data class FinishRecording(val target: FloatingBallTarget) : Effect
        data object CancelRecording : Effect
        data object Cancel : Effect
    }

    fun press(target: FloatingBallTarget?, x: Float = 0f, y: Float = 0f): Effect {
        if (phase != FloatingBallPhase.IDLE) return Effect.None
        this.target = target
        downX = x
        downY = y
        phase = FloatingBallPhase.ARMED
        return Effect.None
    }

    fun move(x: Float, y: Float): Effect {
        if (phase == FloatingBallPhase.ARMED &&
            (kotlin.math.abs(x - downX) > touchSlop || kotlin.math.abs(y - downY) > touchSlop)
        ) {
            phase = FloatingBallPhase.DRAGGING
            return Effect.Drag
        }
        if (phase == FloatingBallPhase.RECORDING) {
            phase = FloatingBallPhase.CANCELLED
            return Effect.CancelRecording
        }
        return Effect.None
    }

    fun dragStart(): Effect = when (phase) {
        FloatingBallPhase.ARMED -> {
            phase = FloatingBallPhase.DRAGGING
            Effect.Drag
        }

        FloatingBallPhase.RECORDING -> {
            phase = FloatingBallPhase.CANCELLED
            Effect.CancelRecording
        }

        else -> Effect.None
    }

    fun longPress(currentMode: FloatingBallExecutionMode): Effect {
        if (phase != FloatingBallPhase.ARMED) return Effect.None
        val locked = target
        if (locked == null) {
            phase = FloatingBallPhase.PROMPT
            return Effect.Prompt
        }
        if (currentMode != locked.mode) {
            phase = FloatingBallPhase.CANCELLED
            return Effect.Cancel
        }
        return when (locked.mode) {
            FloatingBallExecutionMode.VIRTUAL_SCREEN -> {
                phase = FloatingBallPhase.RECORDING
                Effect.Record(locked)
            }

            FloatingBallExecutionMode.MAIN_SCREEN -> {
                phase = FloatingBallPhase.SENT
                Effect.Stop(locked)
            }

            FloatingBallExecutionMode.NONE -> {
                phase = FloatingBallPhase.PROMPT
                Effect.Prompt
            }
        }
    }

    fun release(): Effect = when (phase) {
        FloatingBallPhase.ARMED -> {
            phase = FloatingBallPhase.IDLE
            target = null
            Effect.Tap
        }

        FloatingBallPhase.DRAGGING -> {
            phase = FloatingBallPhase.IDLE
            target = null
            Effect.None
        }

        FloatingBallPhase.RECORDING -> {
            val locked = target
            if (locked == null) {
                phase = FloatingBallPhase.IDLE
                Effect.CancelRecording
            } else {
                phase = FloatingBallPhase.TRANSCRIBING
                Effect.FinishRecording(locked)
            }
        }

        FloatingBallPhase.CANCELLED,
        FloatingBallPhase.PROMPT,
        FloatingBallPhase.SENT -> {
            phase = FloatingBallPhase.IDLE
            target = null
            Effect.None
        }

        else -> Effect.None
    }

    fun cancel(): Effect {
        val wasRecording = phase == FloatingBallPhase.RECORDING || phase == FloatingBallPhase.TRANSCRIBING
        phase = FloatingBallPhase.CANCELLED
        target = null
        return if (wasRecording) Effect.CancelRecording else Effect.Cancel
    }

    fun modeChanged(currentMode: FloatingBallExecutionMode): Effect {
        val locked = target ?: return Effect.None
        if (phase == FloatingBallPhase.ARMED || phase == FloatingBallPhase.RECORDING ||
            phase == FloatingBallPhase.TRANSCRIBING ||
            phase == FloatingBallPhase.CONFIRMING) {
            // A task finishing is allowed to leave a confirmed utterance queued. A switch to the
            // other execution screen invalidates the gesture and its old transcript.
            if (currentMode != FloatingBallExecutionMode.NONE && currentMode != locked.mode) {
                val wasRecording = phase == FloatingBallPhase.RECORDING || phase == FloatingBallPhase.TRANSCRIBING
                phase = FloatingBallPhase.CANCELLED
                target = null
                return if (wasRecording) Effect.CancelRecording else Effect.Cancel
            }
        }
        return Effect.None
    }

    fun beginConfirming() {
        if (phase == FloatingBallPhase.TRANSCRIBING) phase = FloatingBallPhase.CONFIRMING
    }

    fun confirmSent() {
        phase = FloatingBallPhase.SENT
        target = null
    }

    fun confirmCancelled() {
        phase = FloatingBallPhase.IDLE
        target = null
    }

    fun isConfirming(): Boolean = phase == FloatingBallPhase.CONFIRMING

    fun phase(): FloatingBallPhase = phase
}

/** Coordinates the non-focus-stealing long-press voice turn and the main-screen stop action. */
internal class FloatingBallInterruptionController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settingsStore: SettingsStore,
    private val httpClient: OkHttpClient,
    private val chatService: ChatService,
    private val currentTarget: () -> FloatingBallTarget?,
    private val currentMode: () -> FloatingBallExecutionMode,
) {
    private val arbiter = FloatingBallGestureArbiter()
    private val mutableState = MutableStateFlow(FloatingBallInteractionState())
    val state: StateFlow<FloatingBallInteractionState> = mutableState.asStateFlow()

    private var recorder: ASRController? = null
    private var transcribeJob: Job? = null
    private var confirmationJob: Job? = null
    fun onPointerDown() {
        if (arbiter.phase() != FloatingBallPhase.IDLE) return
        val target = currentTarget()
        arbiter.press(target)
        mutableState.value = FloatingBallInteractionState(
            phase = FloatingBallPhase.ARMED,
            mode = target?.mode ?: FloatingBallExecutionMode.NONE,
            conversationId = target?.conversationId,
        )
    }

    fun onPointerUp() {
        apply(arbiter.release())
    }

    fun onPointerCancel() {
        when (arbiter.phase()) {
            FloatingBallPhase.IDLE -> return
            FloatingBallPhase.ARMED,
            FloatingBallPhase.DRAGGING -> {
                arbiter.release()
                mutableState.value = FloatingBallInteractionState()
                return
            }
            else -> Unit
        }
        apply(arbiter.cancel())
        if (mutableState.value.phase != FloatingBallPhase.IDLE) clearSoon()
    }

    fun onDragStart() {
        apply(arbiter.dragStart())
    }

    fun onLongPress() {
        apply(arbiter.longPress(currentMode()))
    }

    fun onModeChanged(mode: FloatingBallExecutionMode) {
        apply(arbiter.modeChanged(mode))
    }

    fun cancelConfirmation() {
        if (!arbiter.isConfirming()) return
        confirmationJob?.cancel()
        arbiter.confirmCancelled()
        mutableState.value = FloatingBallInteractionState()
        show(R.string.floating_ball_cancelled)
    }

    fun rerecord() {
        if (!arbiter.isConfirming()) return
        confirmationJob?.cancel()
        arbiter.confirmCancelled()
        mutableState.value = FloatingBallInteractionState()
        show(R.string.floating_ball_rerecord)
    }

    private fun apply(effect: FloatingBallGestureArbiter.Effect) {
        when (effect) {
            FloatingBallGestureArbiter.Effect.None -> Unit
            FloatingBallGestureArbiter.Effect.Tap -> Unit
            FloatingBallGestureArbiter.Effect.Drag -> {
                cancelRecorder()
                mutableState.value = FloatingBallInteractionState(phase = FloatingBallPhase.DRAGGING)
            }

            FloatingBallGestureArbiter.Effect.Prompt -> {
                mutableState.value = mutableState.value.copy(phase = FloatingBallPhase.PROMPT)
                show(R.string.floating_ball_no_task)
                clearSoon()
            }

            is FloatingBallGestureArbiter.Effect.Record -> startRecording(effect.target)
            is FloatingBallGestureArbiter.Effect.Stop -> {
                // The arbiter enters SENT before this call, making repeated long-press callbacks harmless.
                scope.launch { chatService.stopGeneration(effect.target.conversationId) }
                mutableState.value = mutableState.value.copy(
                    phase = FloatingBallPhase.SENT,
                    message = context.getString(R.string.floating_ball_stopped),
                )
                show(R.string.floating_ball_stopped)
                clearSoon()
            }

            is FloatingBallGestureArbiter.Effect.FinishRecording -> finishRecording(effect.target)
            FloatingBallGestureArbiter.Effect.CancelRecording,
            FloatingBallGestureArbiter.Effect.Cancel -> {
                cancelRecorder()
                confirmationJob?.cancel()
                mutableState.value = FloatingBallInteractionState(phase = FloatingBallPhase.CANCELLED)
                show(R.string.floating_ball_mode_changed)
                clearSoon()
            }
        }
    }

    private fun startRecording(target: FloatingBallTarget) {
        if (recorder != null || transcribeJob?.isActive == true) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            show(R.string.floating_ball_mic_permission)
            arbiter.confirmCancelled()
            mutableState.value = FloatingBallInteractionState()
            return
        }
        val provider = settingsStore.settingsFlow.value.getSelectedASRProvider()
        if (provider == null) {
            show(R.string.floating_ball_asr_setup)
            arbiter.confirmCancelled()
            mutableState.value = FloatingBallInteractionState()
            return
        }
        val asr = runCatching { createVoiceAsr(context, httpClient, provider, assistantSession = true) }
            .getOrElse {
                show(R.string.floating_ball_asr_failed)
                arbiter.confirmCancelled()
                mutableState.value = FloatingBallInteractionState()
                return
            }
        recorder = asr
        mutableState.value = mutableState.value.copy(
            phase = FloatingBallPhase.RECORDING,
            mode = target.mode,
            conversationId = target.conversationId,
            transcript = "",
            message = context.getString(R.string.floating_ball_recording),
        )
        try {
            asr.start { text ->
                if (arbiter.phase() == FloatingBallPhase.RECORDING) {
                    mutableState.value = mutableState.value.copy(transcript = text)
                }
            }
        } catch (error: Throwable) {
            cancelRecorder()
            arbiter.confirmCancelled()
            mutableState.value = FloatingBallInteractionState(phase = FloatingBallPhase.ERROR)
            show(R.string.floating_ball_asr_failed)
        }
    }

    private fun finishRecording(target: FloatingBallTarget) {
        if (transcribeJob?.isActive == true) return
        val asr = recorder ?: run {
            arbiter.confirmCancelled()
            mutableState.value = FloatingBallInteractionState()
            return
        }
        mutableState.value = mutableState.value.copy(
            phase = FloatingBallPhase.TRANSCRIBING,
            message = context.getString(R.string.floating_ball_transcribing),
        )
        transcribeJob = scope.launch {
            val current = runCatching {
                asr.stop()
                withTimeoutOrNull(15_000L) {
                    asr.state.first { it.voiceTurn.isComplete || it.errorMessage != null }
                }
            }.getOrNull()
            val text = current?.voiceTurn?.finalText.orEmpty().trim()
                .ifEmpty { current?.transcript.orEmpty().trim() }
                .ifEmpty { mutableState.value.transcript.trim() }
            runCatching { asr.dispose() }
            recorder = null
            if (arbiter.phase() != FloatingBallPhase.TRANSCRIBING) return@launch
            if (text.isBlank()) {
                arbiter.confirmCancelled()
                mutableState.value = FloatingBallInteractionState(phase = FloatingBallPhase.ERROR)
                show(R.string.floating_ball_asr_empty)
                clearSoon()
                return@launch
            }
            arbiter.beginConfirming()
            val timeout = floatingBallConfirmationTimeout(text)
            mutableState.value = mutableState.value.copy(
                phase = FloatingBallPhase.CONFIRMING,
                finalText = text,
                remainingMillis = timeout,
                message = context.getString(R.string.floating_ball_confirmation),
            )
            confirmationJob?.cancel()
            confirmationJob = launchConfirmation(target, text, timeout)
        }
    }

    private fun launchConfirmation(target: FloatingBallTarget, text: String, timeout: Long) = scope.launch {
        val started = SystemClock.elapsedRealtime()
        while (arbiter.isConfirming()) {
            val remaining = timeout - (SystemClock.elapsedRealtime() - started)
            if (remaining <= 0L) break
            mutableState.value = mutableState.value.copy(remainingMillis = remaining)
            delay(min(100L, remaining))
        }
        if (!arbiter.isConfirming()) return@launch
        if (currentMode() == FloatingBallExecutionMode.MAIN_SCREEN) {
            arbiter.confirmCancelled()
            mutableState.value = FloatingBallInteractionState(phase = FloatingBallPhase.CANCELLED)
            show(R.string.floating_ball_mode_changed)
            clearSoon()
            return@launch
        }
        chatService.enqueueFloatingMessage(target.conversationId, listOf(UIMessagePart.Text(text)))
        arbiter.confirmSent()
        mutableState.value = FloatingBallInteractionState(
            phase = FloatingBallPhase.SENT,
            mode = target.mode,
            conversationId = target.conversationId,
            finalText = text,
            message = context.getString(R.string.floating_ball_sent),
        )
        show(R.string.floating_ball_sent)
        delay(700L)
        mutableState.value = FloatingBallInteractionState()
    }

    private fun cancelRecorder() {
        transcribeJob?.cancel()
        transcribeJob = null
        recorder?.let { asr ->
            runCatching { asr.stop() }
            runCatching { asr.dispose() }
        }
        recorder = null
    }

    private fun clearSoon() {
        scope.launch {
            delay(700L)
            if (arbiter.phase() != FloatingBallPhase.CONFIRMING) {
                mutableState.value = FloatingBallInteractionState()
                arbiter.confirmCancelled()
            }
        }
    }

    private fun show(message: Int) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
