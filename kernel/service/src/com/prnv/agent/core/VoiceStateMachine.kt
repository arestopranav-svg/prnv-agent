package com.prnv.agent.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single authoritative voice state machine, microphone arbitration coordinator,
 * 5-turn session context buffer, and max-3 FIFO command queue.
 */
internal object VoiceStateMachine {
    enum class State {
        IDLE,
        WAKE_LISTENING,
        LISTENING_COMMAND,
        TASK_RUNNING,
        ASKING,
        CONFIRMING,
        SPEAKING
    }

    enum class MicOwner {
        NONE,
        WAKE_WORD,
        COMMAND_RECOGNIZER
    }

    data class SessionTurn(
        val command: String,
        val result: String,
        val foregroundPackage: String
    )

    data class PendingQuestion(
        val question: String,
        val isConfirmation: Boolean = false
    )

    data class UiSnapshot(
        val state: State = State.IDLE,
        val liveTranscript: String = "",
        val rmsLevel: Float = 0f,
        val queue: List<String> = emptyList(),
        val pendingQuestion: PendingQuestion? = null,
        val sessionActive: Boolean = false,
        val wakeStatus: String = ""
    )

    private val lock = Any()
    private val mutableUi = MutableStateFlow(UiSnapshot())
    val ui: StateFlow<UiSnapshot> = mutableUi.asStateFlow()

    @Volatile
    private var state: State = State.IDLE

    @Volatile
    private var micOwner: MicOwner = MicOwner.NONE

    @Volatile
    private var ttsGuardUntilMs: Long = 0L

    @Volatile
    private var ttsActive: Boolean = false

    @Volatile
    private var inPhoneCall: Boolean = false

    @Volatile
    private var sessionActive: Boolean = false

    @Volatile
    private var continueFromCurrentScreen: Boolean = false

    @Volatile
    private var pendingLockedCommand: String? = null

    @Volatile
    private var pendingLockedAtMs: Long = 0L

    private val commandQueue = ArrayDeque<String>()
    private val sessionTurns = ArrayDeque<SessionTurn>()

    fun currentState(): State = synchronized(lock) { state }

    fun currentMicOwner(): MicOwner = synchronized(lock) { micOwner }

    fun isTtsActive(): Boolean = synchronized(lock) { ttsActive }

    fun currentGuardUntilMs(): Long = synchronized(lock) { ttsGuardUntilMs }

    fun ttsGuardRemainingMs(nowMs: Long = System.currentTimeMillis()): Long = synchronized(lock) { (ttsGuardUntilMs - nowMs).coerceAtLeast(0L) }

    fun isSessionActive(): Boolean = synchronized(lock) { sessionActive }

    fun shouldContinueFromCurrentScreen(): Boolean = synchronized(lock) { continueFromCurrentScreen }

    fun setContinueFromCurrentScreen(value: Boolean) {
        synchronized(lock) { continueFromCurrentScreen = value }
    }

    fun startSession() {
        synchronized(lock) {
            sessionActive = true
            publishLocked()
        }
    }

    fun endSession() {
        synchronized(lock) {
            sessionActive = false
            continueFromCurrentScreen = false
            commandQueue.clear()
            sessionTurns.clear()
            publishLocked(clearTranscript = true, clearQuestion = true)
        }
    }

    fun clearTranscript() {
        synchronized(lock) { publishLocked(clearTranscript = true) }
    }

    fun setLiveTranscript(text: String) {
        synchronized(lock) {
            mutableUi.value = mutableUi.value.copy(liveTranscript = text)
        }
    }

    fun setRmsLevel(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        mutableUi.value = mutableUi.value.copy(rmsLevel = clamped)
    }

    fun setWakeStatus(status: String) {
        mutableUi.value = mutableUi.value.copy(wakeStatus = status)
    }

    fun setPendingQuestion(question: PendingQuestion?) {
        synchronized(lock) {
            mutableUi.value = mutableUi.value.copy(pendingQuestion = question)
        }
    }

    /** Transitions state through one central guard; ignores invalid no-op transitions safely. */
    fun transitionTo(next: State): Boolean = synchronized(lock) {
        if (state == next) return@synchronized true
        val allowed = when (state) {
            State.IDLE -> next in setOf(
                State.WAKE_LISTENING, State.LISTENING_COMMAND, State.TASK_RUNNING, State.SPEAKING
            )
            State.WAKE_LISTENING -> next in setOf(
                State.IDLE, State.LISTENING_COMMAND, State.TASK_RUNNING, State.SPEAKING
            )
            State.LISTENING_COMMAND -> next in setOf(
                State.IDLE, State.WAKE_LISTENING, State.TASK_RUNNING, State.ASKING, State.CONFIRMING, State.SPEAKING
            )
            State.TASK_RUNNING -> next in setOf(
                State.IDLE, State.WAKE_LISTENING, State.LISTENING_COMMAND, State.ASKING, State.CONFIRMING, State.SPEAKING
            )
            State.ASKING -> next in setOf(
                State.IDLE, State.WAKE_LISTENING, State.LISTENING_COMMAND, State.TASK_RUNNING, State.SPEAKING
            )
            State.CONFIRMING -> next in setOf(
                State.IDLE, State.WAKE_LISTENING, State.LISTENING_COMMAND, State.TASK_RUNNING, State.SPEAKING
            )
            State.SPEAKING -> next in setOf(
                State.IDLE, State.WAKE_LISTENING, State.LISTENING_COMMAND, State.TASK_RUNNING, State.ASKING, State.CONFIRMING
            )
        }
        if (!allowed) return@synchronized false
        state = next
        if (next != State.LISTENING_COMMAND && next != State.TASK_RUNNING && next != State.ASKING && next != State.CONFIRMING) {
            mutableUi.value = mutableUi.value.copy(rmsLevel = 0f)
        }
        publishLocked()
        true
    }

    fun setInPhoneCall(active: Boolean) {
        synchronized(lock) { inPhoneCall = active }
    }

    fun isInPhoneCall(): Boolean = synchronized(lock) { inPhoneCall }

    fun markSpeechFinished(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ttsGuardUntilMs = nowMs + AgentConstants.TTS_POST_SPEECH_GUARD_MS
        }
    }

    fun setTtsActive(active: Boolean) {
        synchronized(lock) { ttsActive = active }
    }

    fun restoreFromSpeaking(fallback: State) {
        synchronized(lock) {
            if (state != State.SPEAKING) return@synchronized
            val safeTarget = if (fallback == State.SPEAKING) State.IDLE else fallback
            state = safeTarget
            if (safeTarget != State.LISTENING_COMMAND && safeTarget != State.TASK_RUNNING &&
                safeTarget != State.ASKING && safeTarget != State.CONFIRMING
            ) {
                mutableUi.value = mutableUi.value.copy(rmsLevel = 0f)
            }
            publishLocked()
        }
    }

    fun isSpeechGuardActive(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        ttsActive || state == State.SPEAKING || nowMs < ttsGuardUntilMs
    }

    /** Single-owner microphone arbitration. Command recognizer always beats wake word. */
    fun acquireMic(requester: MicOwner, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        if (requester == MicOwner.NONE) return@synchronized false
        if (inPhoneCall || ttsActive || state == State.SPEAKING || nowMs < ttsGuardUntilMs) return@synchronized false
        if (requester == MicOwner.WAKE_WORD) {
            if (micOwner == MicOwner.COMMAND_RECOGNIZER) return@synchronized false
            if (state in setOf(State.LISTENING_COMMAND, State.TASK_RUNNING, State.ASKING, State.CONFIRMING)) {
                return@synchronized false
            }
            micOwner = MicOwner.WAKE_WORD
            return@synchronized true
        }
        // COMMAND_RECOGNIZER has priority over WAKE_WORD.
        micOwner = MicOwner.COMMAND_RECOGNIZER
        true
    }

    fun releaseMic(owner: MicOwner) {
        synchronized(lock) {
            if (micOwner == owner) micOwner = MicOwner.NONE
        }
    }

    fun enqueueCommand(raw: String): Boolean = synchronized(lock) {
        val clean = raw.trim()
        if (clean.isEmpty() || commandQueue.size >= AgentConstants.MAX_COMMAND_QUEUE) return@synchronized false
        commandQueue.addLast(clean)
        publishLocked()
        true
    }

    fun dequeueCommand(): String? = synchronized(lock) {
        val next = commandQueue.removeFirstOrNull()
        publishLocked()
        next
    }

    fun clearQueue() {
        synchronized(lock) {
            commandQueue.clear()
            publishLocked()
        }
    }

    fun recordTurn(command: String, result: String, foregroundPackage: String) {
        synchronized(lock) {
            val oneLine = result.lineSequence().firstOrNull().orEmpty().trim().take(140)
            sessionTurns.addLast(SessionTurn(command.trim().take(140), oneLine, foregroundPackage))
            while (sessionTurns.size > AgentConstants.MAX_SESSION_CONTEXT_ITEMS) {
                sessionTurns.removeFirst()
            }
        }
    }

    fun formatSessionContext(currentPackage: String): String = synchronized(lock) {
        if (sessionTurns.isEmpty() && !sessionActive) return ""
        buildString {
            appendLine("SESSION CONTEXT (continue from current screen, do NOT press Home or relaunch app unless asked):")
            appendLine("Current foreground app: ${currentPackage.ifBlank { "unknown" }}")
            if (sessionTurns.isNotEmpty()) {
                appendLine("Recent commands in this session:")
                sessionTurns.forEachIndexed { idx, turn ->
                    appendLine("${idx + 1}. \"${turn.command}\" -> ${turn.result} (in ${turn.foregroundPackage.ifBlank { "unknown" }})")
                }
            }
        }.trim()
    }

    fun stashLockedCommand(command: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            pendingLockedCommand = command.trim()
            pendingLockedAtMs = nowMs
        }
    }

    fun takeLockedCommand(nowMs: Long = System.currentTimeMillis()): String? = synchronized(lock) {
        val cmd = pendingLockedCommand ?: return@synchronized null
        val age = nowMs - pendingLockedAtMs
        pendingLockedCommand = null
        pendingLockedAtMs = 0L
        if (age in 0..AgentConstants.LOCKED_QUEUE_TIMEOUT_MS) cmd else null
    }

    private fun publishLocked(clearTranscript: Boolean = false, clearQuestion: Boolean = false) {
        val prev = mutableUi.value
        mutableUi.value = prev.copy(
            state = state,
            liveTranscript = if (clearTranscript) "" else prev.liveTranscript,
            queue = commandQueue.toList(),
            pendingQuestion = if (clearQuestion) null else prev.pendingQuestion,
            sessionActive = sessionActive
        )
    }
}
