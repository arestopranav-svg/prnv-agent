package com.prnv.agent.core

import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-device ring-buffer logger and live snapshot for Phase A voice debugging.
 * Format: time | session | state | event | detail
 * Never persists logs to disk, never sends logs over network, and masks typed text after "type"/"write".
 */
internal object VoiceDebugLog {
    private const val MAX_LINES = 400
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val lines = ArrayDeque<String>()

    private var sessionSeq = 0
    private var sessionLabel = "IDLE"
    private var sessionStartElapsedMs = 0L
    private var wakeTriggeredAtElapsedMs = 0L
    private var ttsStartElapsedMs = 0L
    private var ttsDoneElapsedMs = 0L
    private var listenStartElapsedMs = 0L
    private var firstPartialElapsedMs = 0L

    data class DebugSnapshot(
        val sessionLabel: String = "IDLE",
        val state: String = "IDLE",
        val micOwner: String = "NONE",
        val wakeMatch: String = "-",
        val partialTranscript: String = "-",
        val finalTranscript: String = "-",
        val parserResult: String = "-",
        val actionResult: String = "-",
        val lastError: String = "-",
        val stageTimes: String = "-",
        val recentLog: String = "",
        val totalLines: Int = 0
    )

    private val mutableSnapshot = MutableStateFlow(DebugSnapshot())
    val snapshot: StateFlow<DebugSnapshot> = mutableSnapshot.asStateFlow()

    private val typeContentRegex = Regex(
        pattern = """\b(type|write|likho|likh)\s+(.+)$""",
        option = RegexOption.IGNORE_CASE
    )

    fun startSession(mode: String, forceNew: Boolean = true): String {
        val label = synchronized(lock) {
            if (!forceNew && sessionLabel.startsWith(mode)) {
                return@synchronized sessionLabel
            }
            sessionSeq++
            sessionLabel = "$mode#$sessionSeq"
            sessionStartElapsedMs = SystemClock.elapsedRealtime()
            if (mode == "WAKE") {
                wakeTriggeredAtElapsedMs = sessionStartElapsedMs
            } else {
                wakeTriggeredAtElapsedMs = 0L
            }
            ttsStartElapsedMs = 0L
            ttsDoneElapsedMs = 0L
            listenStartElapsedMs = 0L
            firstPartialElapsedMs = 0L
            val prev = mutableSnapshot.value
            mutableSnapshot.value = prev.copy(
                sessionLabel = sessionLabel,
                partialTranscript = "-",
                finalTranscript = "-",
                parserResult = "-",
                actionResult = "-",
                lastError = "-",
                stageTimes = "-"
            )
            sessionLabel
        }
        event("session_start", "mode=$mode label=$label")
        return label
    }

    fun currentSessionLabel(): String = synchronized(lock) { sessionLabel }

    fun markTtsStart() {
        synchronized(lock) {
            ttsStartElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    fun markTtsDone() {
        synchronized(lock) {
            ttsDoneElapsedMs = SystemClock.elapsedRealtime()
        }
        updateStageTimes()
    }

    fun markListenStart() {
        synchronized(lock) {
            listenStartElapsedMs = SystemClock.elapsedRealtime()
            firstPartialElapsedMs = 0L
        }
        updateStageTimes()
    }

    fun markFirstPartial() {
        val shouldUpdate = synchronized(lock) {
            if (firstPartialElapsedMs == 0L && listenStartElapsedMs > 0L) {
                firstPartialElapsedMs = SystemClock.elapsedRealtime()
                true
            } else {
                false
            }
        }
        if (shouldUpdate) updateStageTimes()
    }

    fun setWakeMatch(value: String) {
        synchronized(lock) {
            mutableSnapshot.value = mutableSnapshot.value.copy(wakeMatch = redact(value))
        }
    }

    fun setPartial(text: String) {
        val clean = redact(text)
        synchronized(lock) {
            mutableSnapshot.value = mutableSnapshot.value.copy(partialTranscript = clean.ifBlank { "<blank>" })
        }
    }

    fun setFinal(text: String) {
        val clean = redact(text)
        synchronized(lock) {
            mutableSnapshot.value = mutableSnapshot.value.copy(finalTranscript = clean.ifBlank { "<blank>" })
        }
    }

    fun setParserResult(text: String) {
        synchronized(lock) {
            mutableSnapshot.value = mutableSnapshot.value.copy(parserResult = redact(text))
        }
    }

    fun setActionResult(text: String) {
        synchronized(lock) {
            mutableSnapshot.value = mutableSnapshot.value.copy(actionResult = redact(text))
        }
    }

    fun setLastError(text: String) {
        synchronized(lock) {
            mutableSnapshot.value = mutableSnapshot.value.copy(lastError = redact(text))
        }
    }

    fun updateOwnership(state: String, micOwner: String) {
        synchronized(lock) {
            mutableSnapshot.value = mutableSnapshot.value.copy(state = state, micOwner = micOwner)
        }
    }

    fun event(name: String, detail: String = "", stateOverride: String? = null, micOverride: String? = null) {
        val nowWall = Date()
        val snapState = stateOverride ?: VoiceStateMachine.currentState().name
        val snapMic = micOverride ?: VoiceStateMachine.currentMicOwner().name
        val line: String
        synchronized(lock) {
            val stamp = timeFormat.format(nowWall)
            val safeDetail = redact(detail).replace('\n', ' ').trim()
            line = "$stamp | $sessionLabel | $snapState | $name | $safeDetail"
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
            val tail = lines.toList().takeLast(20).joinToString("\n")
            mutableSnapshot.value = mutableSnapshot.value.copy(
                sessionLabel = sessionLabel,
                state = snapState,
                micOwner = snapMic,
                recentLog = tail,
                totalLines = lines.size
            )
        }
        Log.i(AgentConstants.LOG_TAG, line)
    }

    fun clear() {
        val snapState = VoiceStateMachine.currentState().name
        val snapMic = VoiceStateMachine.currentMicOwner().name
        synchronized(lock) {
            lines.clear()
            mutableSnapshot.value = DebugSnapshot(
                sessionLabel = sessionLabel,
                state = snapState,
                micOwner = snapMic
            )
        }
    }

    fun buildCopyableLog(appPackage: String): String = synchronized(lock) {
        buildString {
            appendLine(
                "OLENTU Phase A Log | sdk=${Build.VERSION.SDK_INT} | device=${Build.MANUFACTURER} ${Build.MODEL} | pkg=$appPackage | entries=${lines.size}"
            )
            appendLine("format: time | session | state | event | detail")
            appendLine("---")
            lines.forEach { appendLine(it) }
        }.trimEnd()
    }

    fun redact(raw: String): String {
        val urlSafe = ApiKeyRedactor.redact(UrlHelper.redactUrlsInText(raw))
        val match = typeContentRegex.find(urlSafe) ?: return urlSafe
        val verb = match.groupValues[1]
        val contentLen = match.groupValues[2].length
        return urlSafe.replaceRange(match.range, "$verb <redacted:$contentLen chars>")
    }

    private fun updateStageTimes() {
        val summary = synchronized(lock) {
            val parts = mutableListOf<String>()
            if (wakeTriggeredAtElapsedMs > 0L && ttsStartElapsedMs >= wakeTriggeredAtElapsedMs) {
                parts.add("wake->tts=${ttsStartElapsedMs - wakeTriggeredAtElapsedMs}ms")
            }
            if (ttsStartElapsedMs > 0L && ttsDoneElapsedMs >= ttsStartElapsedMs) {
                parts.add("tts=${ttsDoneElapsedMs - ttsStartElapsedMs}ms")
            }
            if (ttsDoneElapsedMs > 0L && listenStartElapsedMs >= ttsDoneElapsedMs) {
                parts.add("ttsDone->listen=${listenStartElapsedMs - ttsDoneElapsedMs}ms")
            } else if (sessionStartElapsedMs > 0L && listenStartElapsedMs >= sessionStartElapsedMs) {
                parts.add("start->listen=${listenStartElapsedMs - sessionStartElapsedMs}ms")
            }
            if (listenStartElapsedMs > 0L && firstPartialElapsedMs >= listenStartElapsedMs) {
                parts.add("listen->partial=${firstPartialElapsedMs - listenStartElapsedMs}ms")
            }
            if (parts.isEmpty()) "-" else parts.joinToString(" ")
        }
        synchronized(lock) {
            mutableSnapshot.value = mutableSnapshot.value.copy(stageTimes = summary)
        }
    }
}
