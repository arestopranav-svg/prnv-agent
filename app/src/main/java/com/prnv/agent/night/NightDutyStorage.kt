package com.prnv.agent.night

import android.content.Context
import com.prnv.agent.ScopeAuditStorage
import com.prnv.agent.core.audit.AuditResumeState
import com.prnv.agent.core.audit.CheckpointCodec
import com.prnv.agent.core.audit.MorningQueueItem
import com.prnv.agent.core.audit.MorningReport
import com.prnv.agent.core.audit.NightDutyCodec
import com.prnv.agent.core.audit.NightDutyPersistence
import com.prnv.agent.core.audit.NightDutyPlan
import com.prnv.agent.core.audit.NightDutyState
import com.prnv.agent.core.audit.NightDutyStatus
import java.io.File

/**
 * Credential-encrypted private storage for Update 8 ("Night Duty").
 * Uses atomic temp-file renames for checkpoints, state, and Morning Report so crashes/reboots
 * never corrupt budget, rate-limit state, completed modules, or the persistent Stop flag.
 * Stores ZERO API keys.
 */
class NightDutyStorage(context: Context) : NightDutyPersistence {
    private val appContext = context.applicationContext
    private val auditStorage = ScopeAuditStorage(appContext)
    private val dir = File(appContext.filesDir, DIR_NAME).apply { mkdirs() }
    private val planFile = File(dir, "plan.json")
    private val stateFile = File(dir, "state.json")
    private val reportFile = File(dir, "morning_report.json")
    private val stopPrefs = appContext.getSharedPreferences(STOP_PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun savePlan(plan: NightDutyPlan?): Boolean {
        return if (plan == null) {
            runCatching { planFile.delete() }.getOrDefault(true)
        } else {
            writeAtomic(planFile, NightDutyCodec.encodePlan(plan))
        }
    }

    @Synchronized
    fun loadPlan(): NightDutyPlan? =
        readText(planFile)?.let { NightDutyCodec.decodePlan(it) }

    @Synchronized
    fun clearStoppedFlag() {
        stopPrefs.edit().putBoolean(KEY_STOPPED, false).remove(KEY_STOP_REASON).commit()
    }

    @Synchronized
    fun prepareFreshDuty(plan: NightDutyPlan) {
        clearStoppedFlag()
        // Remove stale checkpoints for the new duty ID.
        dir.listFiles { f -> f.isFile && f.name.startsWith("cp_") }?.forEach { runCatching { it.delete() } }
        savePlan(plan)
        saveState(
            NightDutyState(
                dutyId = plan.dutyId,
                status = NightDutyStatus.PAUSED_WAITING_FOR_WINDOW,
                running = true,
                stoppedByUser = false,
                statusReason = "Starting Night Duty…",
                updatedAtMs = System.currentTimeMillis()
            )
        )
    }

    @Synchronized
    override fun loadState(): NightDutyState? =
        readText(stateFile)?.let { NightDutyCodec.decodeState(it) }

    @Synchronized
    override fun saveState(state: NightDutyState) {
        writeAtomic(stateFile, NightDutyCodec.encodeState(state))
    }

    @Synchronized
    override fun loadProgramCheckpoint(entryId: String): AuditResumeState? {
        val f = checkpointFileFor(entryId)
        val raw = readText(f) ?: return null
        return when (val res = CheckpointCodec.decodeWithStatus(raw)) {
            is CheckpointCodec.DecodeResult.Ok -> res.state
            is CheckpointCodec.DecodeResult.Corrupt -> {
                runCatching { f.delete() }
                null
            }
            CheckpointCodec.DecodeResult.Missing -> null
        }
    }

    @Synchronized
    override fun saveProgramCheckpoint(entryId: String, state: AuditResumeState?) {
        val f = checkpointFileFor(entryId)
        if (state == null) {
            runCatching { f.delete() }
        } else {
            writeAtomic(f, CheckpointCodec.encode(state))
        }
    }

    @Synchronized
    override fun loadMorningReport(): MorningReport? =
        readText(reportFile)?.let { NightDutyCodec.decodeMorningReport(it) }

    @Synchronized
    override fun saveMorningReport(report: MorningReport) {
        writeAtomic(reportFile, NightDutyCodec.encodeMorningReport(report))
    }

    @Synchronized
    override fun loadMorningQueue(): List<MorningQueueItem> =
        auditStorage.loadMorningQueue()

    @Synchronized
    override fun addMorningQueueItem(item: MorningQueueItem) {
        auditStorage.addMorningQueueItem(item)
    }

    @Synchronized
    override fun isStoppedByUser(): Boolean =
        stopPrefs.getBoolean(KEY_STOPPED, false)

    @Synchronized
    override fun markStoppedByUser(reason: String) {
        stopPrefs.edit()
            .putBoolean(KEY_STOPPED, true)
            .putString(KEY_STOP_REASON, reason.take(200))
            .commit()
        val cur = loadState()
        if (cur != null) {
            saveState(
                cur.copy(
                    status = NightDutyStatus.STOPPED,
                    running = false,
                    stoppedByUser = true,
                    statusReason = reason.take(200),
                    updatedAtMs = System.currentTimeMillis()
                )
            )
        }
    }

    private fun checkpointFileFor(entryId: String): File {
        val safe = entryId.replace(Regex("""[^A-Za-z0-9_\-]"""), "_").take(48).ifEmpty { "default" }
        return File(dir, "cp_$safe.json")
    }

    private fun writeAtomic(target: File, content: String): Boolean {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        return runCatching {
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrElse {
            runCatching { tmp.delete() }
            false
        }
    }

    private fun readText(file: File): String? =
        if (file.exists()) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null

    companion object {
        private const val DIR_NAME = "night_duty"
        private const val STOP_PREFS = "night_duty_stop"
        private const val KEY_STOPPED = "stopped_by_user"
        private const val KEY_STOP_REASON = "stop_reason"
    }
}
