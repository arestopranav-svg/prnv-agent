package com.prnv.agent.core

import android.content.Intent
import android.content.pm.PackageManager
import java.util.Locale

/**
 * Caches installed launcher apps in memory for instant open_app resolution
 * and parses single-intent local commands (open <app>, wait <N>s) so they skip API calls.
 */
internal class AppLauncherCache(private val pm: PackageManager) {
    data class AppEntry(
        val packageName: String,
        val label: String,
        val normalizedLabel: String
    )

    sealed class FastCommand {
        data class OpenApp(val target: String) : FastCommand()
        data class Wait(val seconds: Int) : FastCommand()
    }

    @Volatile
    private var entries: List<AppEntry> = emptyList()

    fun warmUp() {
        if (entries.isEmpty()) refresh()
    }

    fun refresh() {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(query, 0) }.getOrDefault(emptyList())
        val map = LinkedHashMap<String, AppEntry>(resolved.size)
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg == AgentConstants.OWN_PACKAGE || map.containsKey(pkg)) continue
            val label = runCatching { info.loadLabel(pm).toString().trim() }.getOrDefault("")
            if (label.isEmpty()) continue
            map[pkg] = AppEntry(
                packageName = pkg,
                label = label,
                normalizedLabel = normalize(label)
            )
        }
        entries = map.values.toList()
    }

    fun resolve(pkgOrName: String): AppEntry? {
        val query = pkgOrName.trim()
        if (query.isEmpty()) return null
        warmUp()

        findMatch(query)?.let { return it }

        // Retry once after refreshing in case a new app was installed.
        refresh()
        findMatch(query)?.let { return it }

        // Package name fallback even if label was not cached.
        if (pm.getLaunchIntentForPackage(query) != null) {
            val appLabel = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(query, 0)).toString().trim()
            }.getOrDefault(query)
            return AppEntry(query, appLabel.ifBlank { query }, normalize(appLabel.ifBlank { query }))
        }
        return null
    }

    fun launchIntentFor(pkg: String): Intent? {
        if (pkg.isBlank()) return null
        return pm.getLaunchIntentForPackage(pkg)
    }

    private fun findMatch(raw: String): AppEntry? {
        val trimmed = raw.trim()
        val norm = normalize(trimmed)
        if (norm.isEmpty()) return null
        entries.firstOrNull { it.packageName.equals(trimmed, ignoreCase = true) }?.let { return it }
        entries.firstOrNull { it.normalizedLabel == norm }?.let { return it }
        entries.firstOrNull { it.normalizedLabel.startsWith(norm) }?.let { return it }
        return entries.firstOrNull { it.normalizedLabel.contains(norm) }
    }

    companion object {
        private val whitespaceRegex = Regex("""\s+""")
        private val multiClauseRegex = Regex(
            pattern = """\b(and|then|after|aur|phir|fir|uske\s+baad|check|read|find|search|send|bhej|bhejo|type|likh|reply|message|msg|play|call|like|comment|scroll|swipe|tap|click|delete|pay|buy|install|batao|btao|dikhao|dekh|padh|list|report|what|who|show|tell)\b""",
            option = RegexOption.IGNORE_CASE
        )

        private val waitOnlyRegex = Regex(
            pattern = """^(?:please\s+)?(?:wait|pause|hold|ruko|ruk|intezaar|wait\s+for)\s+(\d{1,3})\s*(?:s|sec|secs|second|seconds|सेकंड)?\s*[.!?]*$""",
            option = RegexOption.IGNORE_CASE
        )
        private val waitHindiLeadingRegex = Regex(
            pattern = """^(\d{1,3})\s*(?:s|sec|secs|second|seconds|सेकंड)\s+(?:wait|ruko|ruk)(?:\s+karo)?\s*[.!?]*$""",
            option = RegexOption.IGNORE_CASE
        )

        private val openLeadingRegex = Regex(
            pattern = """^(?:please\s+)?(?:open|launch|start|kholo|khol)\s+(?:the\s+)?(.+?)(?:\s+app)?\s*[.!?]*$""",
            option = RegexOption.IGNORE_CASE
        )
        private val openTrailingRegex = Regex(
            pattern = """^(.+?)(?:\s+app)?\s+(?:kholo|khol\s+do|open\s+karo)\s*[.!?]*$""",
            option = RegexOption.IGNORE_CASE
        )

        fun normalize(value: String): String =
            value.trim().lowercase(Locale.ROOT).replace(whitespaceRegex, " ")

        /** Parses strict single-intent local commands that do not need Gemini. */
        fun parseFastCommand(rawCommand: String): FastCommand? {
            val cleaned = rawCommand.trim().replace(whitespaceRegex, " ")
            if (cleaned.isEmpty() || cleaned.length > 60) return null

            waitOnlyRegex.matchEntire(cleaned)?.let { m ->
                val sec = m.groupValues[1].toIntOrNull() ?: return null
                return FastCommand.Wait(sec.coerceIn(AgentConstants.WAIT_MIN_SECONDS, AgentConstants.WAIT_MAX_SECONDS))
            }
            waitHindiLeadingRegex.matchEntire(cleaned)?.let { m ->
                val sec = m.groupValues[1].toIntOrNull() ?: return null
                return FastCommand.Wait(sec.coerceIn(AgentConstants.WAIT_MIN_SECONDS, AgentConstants.WAIT_MAX_SECONDS))
            }

            if (multiClauseRegex.containsMatchIn(cleaned)) return null

            val openTarget = openLeadingRegex.matchEntire(cleaned)?.groupValues?.getOrNull(1)
                ?: openTrailingRegex.matchEntire(cleaned)?.groupValues?.getOrNull(1)
            if (!openTarget.isNullOrBlank()) {
                val target = openTarget.trim().trim('"', '\'')
                if (target.isNotEmpty() && target.split(' ').size <= 4) {
                    return FastCommand.OpenApp(target)
                }
            }
            return null
        }
    }
}
