package com.prnv.agent.core

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Atomic app-private JSON store for Update 4 session memory.
 * Never stores screenshots, API keys, cookies, passwords, typed text, or full URLs.
 */
internal class SessionStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, FILE_NAME)
    private val tmpFile = File(context.applicationContext.filesDir, "$FILE_NAME.tmp")

    data class LoadResult(
        val sessions: List<SavedSession>,
        val notice: String = ""
    )

    @Synchronized
    fun loadAll(): LoadResult {
        if (!file.exists()) return LoadResult(emptyList())
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        return when (val decoded = SessionCodec.decodeStore(raw)) {
            is SessionCodec.DecodeResult.Ok -> LoadResult(decoded.sessions)
            SessionCodec.DecodeResult.Empty -> LoadResult(emptyList())
            is SessionCodec.DecodeResult.Discarded -> {
                Log.w(AgentConstants.LOG_TAG, "session_store_discarded reason=\"${decoded.reason}\"")
                runCatching { file.delete() }
                runCatching { tmpFile.delete() }
                LoadResult(emptyList(), decoded.reason)
            }
        }
    }

    @Synchronized
    fun loadLatestResumable(): Pair<SavedSession?, String> {
        val res = loadAll()
        val resumable = res.sessions.firstOrNull { !it.finished && it.checklist.isNotEmpty() }
        return resumable to res.notice
    }

    @Synchronized
    fun loadLatestAny(): Pair<SavedSession?, String> {
        val res = loadAll()
        return res.sessions.firstOrNull() to res.notice
    }

    @Synchronized
    fun saveSession(session: SavedSession) {
        val existing = loadAll().sessions.filterNot { it.id == session.id }
        val merged = SessionCodec.boundSessions(listOf(session) + existing)
        writeAtomic(SessionCodec.encodeStore(merged))
    }

    @Synchronized
    fun deleteSession(sessionId: String) {
        val remaining = loadAll().sessions.filterNot { it.id == sessionId }
        if (remaining.isEmpty()) {
            clearAll()
        } else {
            writeAtomic(SessionCodec.encodeStore(remaining))
        }
    }

    @Synchronized
    fun clearAll() {
        runCatching { file.delete() }
        runCatching { tmpFile.delete() }
        Log.i(AgentConstants.LOG_TAG, "session_store_cleared")
    }

    private fun writeAtomic(json: String) {
        try {
            file.parentFile?.mkdirs()
            tmpFile.writeText(json, Charsets.UTF_8)
            if (!tmpFile.renameTo(file)) {
                file.writeText(json, Charsets.UTF_8)
                tmpFile.delete()
            }
        } catch (e: Exception) {
            Log.w(AgentConstants.LOG_TAG, "session_store_write_failed err=${e.javaClass.simpleName}")
            runCatching { tmpFile.delete() }
        }
    }

    companion object {
        private const val FILE_NAME = "prnv_session_memory_v1.json"
    }
}
