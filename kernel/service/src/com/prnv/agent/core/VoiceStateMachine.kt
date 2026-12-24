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

    fun ttsGuardRemainingMs(nowMs: Long = System.currentTimeMillis()): Long = synchronized(lock) {
        (ttsGuardUntilMs - nowMs).coerceAtLeast(0L)
    }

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
    fun transitionTo(next: State): Boolean {
        var prevName = ""
        var changed = false
        var allowed = true
        var micName = ""
        synchronized(lock) {
            prevName = state.name
            micName = micOwner.name
            if (state == next) return true
            allowed = when (state) {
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
            if (!allowed) return@synchronized
            state = next
            changed = true
            if (next != State.LISTENING_COMMAND && next != State.TASK_RUNNING && next != State.ASKING && next != State.CONFIRMING) {
                mutableUi.value = mutableUi.value.copy(rmsLevel = 0f)
            }
            publishLocked()
        }
        if (changed) {
            VoiceDebugLog.event("state", "$prevName->$next", stateOverride = next.name, micOverride = micName)
        } else if (!allowed) {
            VoiceDebugLog.event("state_denied", "$prevName->$next", stateOverride = prevName, micOverride = micName)
        }
        return allowed
    }

    fun setInPhoneCall(active: Boolean) {
        synchronized(lock) { inPhoneCall = active }
    }

    fun isInPhoneCall(): Boolean = synchronized(lock) { inPhoneCall }

    fun markSpeechFinished(nowMs: Long = System.currentTimeMillis()) {
        val untilMs: Long
        synchronized(lock) {
            ttsGuardUntilMs = nowMs + AgentConstants.TTS_POST_SPEECH_GUARD_MS
            untilMs = ttsGuardUntilMs
        }
        VoiceDebugLog.event("tts_guard_set", "guardUntilMs=$untilMs durMs=${AgentConstants.TTS_POST_SPEECH_GUARD_MS}")
    }

    fun setTtsActive(active: Boolean) {
        synchronized(lock) { ttsActive = active }
        VoiceDebugLog.event("tts_active", "active=$active")
    }

    fun restoreFromSpeaking(fallback: State) {
        var didRestore = false
        var safeName = ""
        var micName = ""
        synchronized(lock) {
            if (state != State.SPEAKING) return@synchronized
            val safeTarget = if (fallback == State.SPEAKING) State.IDLE else fallback
            state = safeTarget
            safeName = safeTarget.name
            micName = micOwner.name
            didRestore = true
            if (safeTarget != State.LISTENING_COMMAND && safeTarget != State.TASK_RUNNING &&
                safeTarget != State.ASKING && safeTarget != State.CONFIRMING
            ) {
                mutableUi.value = mutableUi.value.copy(rmsLevel = 0f)
            }
            publishLocked()
        }
        if (didRestore) {
            VoiceDebugLog.event("state_restore", "SPEAKING->$safeName", stateOverride = safeName, micOverride = micName)
        }
    }

    fun isSpeechGuardActive(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        ttsActive || state == State.SPEAKING || nowMs < ttsGuardUntilMs
    }

    /** Single-owner microphone arbitration. Command recognizer always beats wake word. */
    fun acquireMic(requester: MicOwner, nowMs: Long = System.currentTimeMillis()): Boolean {
        val granted: Boolean
        val denyReason: String
        val prevOwner: String
        val curState: String
        val curCall: Boolean
        val curTts: Boolean
        val guardRemainMs: Long
        val guardUntil: Long
        val finalOwner: String
        synchronized(lock) {
            prevOwner = micOwner.name
            curState = state.name
            curCall = inPhoneCall
            curTts = ttsActive
            guardUntil = ttsGuardUntilMs
            guardRemainMs = (ttsGuardUntilMs - nowMs).coerceAtLeast(0L)
            when {
                requester == MicOwner.NONE -> {
                    granted = false
                    denyReason = "requester_none"
                }
                inPhoneCall -> {
                    granted = false
                    denyReason = "in_phone_call"
                }
                ttsActive -> {
                    granted = false
                    denyReason = "tts_active"
                }
                state == State.SPEAKING -> {
                    granted = false
                    denyReason = "state_speaking"
                }
                nowMs < ttsGuardUntilMs -> {
                    granted = false
                    denyReason = "tts_guard_${guardRemainMs}ms"
                }
                requester == MicOwner.WAKE_WORD && micOwner == MicOwner.COMMAND_RECOGNIZER -> {
                    granted = false
                    denyReason = "cmd_holds_mic"
                }
                requester == MicOwner.WAKE_WORD && state in setOf(
                    State.LISTENING_COMMAND, State.TASK_RUNNING, State.ASKING, State.CONFIRMING
                ) -> {
                    granted = false
                    denyReason = "state_$curState"
                }
                else -> {
                    micOwner = requester
                    granted = true
                    denyReason = "none"
                }
            }
            finalOwner = micOwner.name
        }
        // Always log COMMAND_RECOGNIZER attempts and any WAKE_WORD denial (avoid spamming steady WAKE_WORD acquires).
        if (requester == MicOwner.COMMAND_RECOGNIZER || !granted) {
            VoiceDebugLog.event(
                "mic_acquire",
                "req=$requester granted=$granted reason=$denyReason prev=$prevOwner curState=$curState inCall=$curCall ttsActive=$curTts guardRemainMs=$guardRemainMs guardUntilMs=$guardUntil",
                stateOverride = curState,
                micOverride = finalOwner
            )
        }
        return granted
    }

    fun releaseMic(owner: MicOwner) {
        val released: Boolean
        val prevOwner: String
        val finalOwner: String
        val curState: String
        synchronized(lock) {
            prevOwner = micOwner.name
            curState = state.name
            released = micOwner == owner
            if (released) micOwner = MicOwner.NONE
            finalOwner = micOwner.name
        }
        if (released || owner == MicOwner.COMMAND_RECOGNIZER) {
            VoiceDebugLog.event(
                "mic_release",
                "owner=$owner released=$released prev=$prevOwner",
                stateOverride = curState,
                micOverride = finalOwner
            )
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
