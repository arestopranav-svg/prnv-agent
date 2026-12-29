package com.prnv.agent.core

/**
 * Keeps reports clean, concise, and free of raw coordinates, node indices, view IDs, or bounds.
 * Caps findings to the 8 most important unique items.
 */
internal object ReportSanitizer {
    private val coordsPairRegex = Regex("""\(?\b\d{1,4}\s*,\s*\d{1,4}\s*(?:->|→)\s*\d{1,4}\s*,\s*\d{1,4}\)?""")
    private val boundsRegex = Regex("""\[\s*\d+\s*,\s*\d+\s*\]\s*\[\s*\d+\s*,\s*\d+\s*\]""")
    private val indexTokenRegex = Regex("""\s*#\d+\b""")
    private val tapCoordRegex = Regex("""\b(?:tap|swipe|click)\s*\(\s*\d{1,4}\s*,\s*\d{1,4}[^)]*\)""", RegexOption.IGNORE_CASE)
    private val viewIdRegex = Regex("""\b(?:viewId|view_id|id)\s*[:=]\s*[A-Za-z0-9_.:/\-]+""", RegexOption.IGNORE_CASE)
    private val multiSpaceRegex = Regex("""[ \t]{2,}""")
    private val punctuationRegex = Regex("""[^\p{L}\p{N}\s]""")
    private val concreteSignalRegex = Regex("""\d|@|₹|\$|€|%|message|caption|result|price|score|error|failed|sent|opened""", RegexOption.IGNORE_CASE)

    fun normalizeKey(text: String): String =
        text.trim()
            .removePrefix("-")
            .removePrefix("•")
            .trim()
            .lowercase()
            .replace(punctuationRegex, "")
            .replace(Regex("""\s+"""), " ")

    /** Deduplicates and keeps up to [maxItems] most important findings (concrete numbers/names/messages beat generic text). */
    fun capFindings(items: List<String>, maxItems: Int = AgentConstants.MAX_FINDINGS): List<String> {
        val seen = LinkedHashSet<String>()
        val unique = mutableListOf<String>()
        for (raw in items) {
            val clean = stripTechnicalArtifacts(raw)
                .removePrefix("-")
                .removePrefix("•")
                .trim()
                .take(AgentConstants.MAX_FINDING_CHARS)
            if (clean.isEmpty()) continue
            val key = normalizeKey(clean)
            if (key.isEmpty() || !seen.add(key)) continue
            unique.add(clean)
        }
        if (unique.size <= maxItems) return unique

        // Score by concrete signals and recency; drop lowest-priority/oldest entries first.
        val ranked = unique.mapIndexed { idx, value ->
            val score = (if (concreteSignalRegex.containsMatchIn(value)) 20 else 0) +
                (if (value.length in 18..140) 5 else 0)
            Triple(idx, score, value)
        }
        val keptIndices = ranked
            .sortedWith(compareByDescending<Triple<Int, Int, String>> { it.second }.thenByDescending { it.first })
            .take(maxItems)
            .map { it.first }
            .toSet()

        return unique.filterIndexed { idx, _ -> idx in keptIndices }
    }

    /** Strips raw coordinates, #indices, bounds, view IDs, and any API key patterns from a report line/block. */
    fun stripTechnicalArtifacts(raw: String): String = ApiKeyRedactor.redact(
        raw
            .replace(boundsRegex, "")
            .replace(tapCoordRegex, "")
            .replace(coordsPairRegex, "")
            .replace(viewIdRegex, "")
            .replace(indexTokenRegex, "")
            .replace(multiSpaceRegex, " ")
            .trim()
    )

    fun sanitizeReport(rawReport: String): String {
        val lines = rawReport.lineSequence().map { line ->
            val trimmed = line.trimEnd()
            if (trimmed.startsWith("RESULT:") ||
                trimmed.startsWith("DETAILS SEEN:") ||
                trimmed.startsWith("STEPS DONE:") ||
                trimmed.startsWith("PROBLEMS:")
            ) {
                stripTechnicalArtifacts(trimmed)
            } else {
                stripTechnicalArtifacts(trimmed)
            }
        }
        return lines.joinToString("\n").trim()
    }
}
