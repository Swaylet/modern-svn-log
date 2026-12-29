package com.svnmodernlog.model

import com.svnmodernlog.i18n.ModernSvnLogBundle
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class SvnWorkingCopy(
    val localPath: String,
    val displayName: String,
    val url: String = "",
    val repoRoot: String = "",
    val currentRevision: Long = -1L
) {
    val repoRelativePrefix: String
        get() {
            if (url.isBlank() || repoRoot.isBlank()) return ""
            val cleanUrl = url.trimEnd('/')
            val cleanRoot = repoRoot.trimEnd('/')
            return if (cleanUrl.startsWith(cleanRoot)) {
                cleanUrl.removePrefix(cleanRoot).ifEmpty { "/" }
            } else {
                ""
            }
        }
}

data class SvnChangedPath(
    val action: String, // "M", "A", "D", "R"
    val path: String,
    val kind: String = "",
    val copyFromPath: String? = null,
    val copyFromRev: Long? = null
) {
    val fileName: String
        get() = path.substringAfterLast('/')

    val parentDir: String
        get() = path.substringBeforeLast('/', "")
}

data class SvnCommit(
    val revision: Long,
    val author: String,
    val timestampMillis: Long,
    val message: String,
    val changedPaths: List<SvnChangedPath> = emptyList()
) {
    val firstLineMessage: String
        get() {
            val trimmed = message.trim()
            if (trimmed.isEmpty()) return ModernSvnLogBundle.message("table.no.message")
            val idx = trimmed.indexOf('\n')
            return if (idx >= 0) trimmed.substring(0, idx).trim() else trimmed
        }

    val isMergeLike: Boolean
        get() {
            val lower = firstLineMessage.lowercase()
            return lower.startsWith("merged ") ||
                lower.contains("merge ") ||
                firstLineMessage.contains("合并")
        }

    val isTagLike: Boolean
        get() {
            val lower = firstLineMessage.lowercase()
            return lower.contains("tag") && (firstLineMessage.contains("创建") || lower.contains("create") || firstLineMessage.contains("上线"))
        }

    /**
     * Extracts a compact badge label for merge / tag commits (e.g. "Merge", "B2999", "Tag").
     */
    fun extractBadge(): Pair<String, BadgeKind>? {
        if (isTagLike) return "Tag" to BadgeKind.TAG
        if (isMergeLike) {
            val branchMatch = Regex("""Branch/([A-Za-z0-9_-]+)""").find(firstLineMessage)
            if (branchMatch != null) {
                val raw = branchMatch.groupValues[1]
                val shortCode = raw.substringBefore('-').take(10)
                return "Merge $shortCode" to BadgeKind.MERGE
            }
            return "Merge" to BadgeKind.MERGE
        }
        return null
    }

    enum class BadgeKind { MERGE, TAG }

    fun formattedDate(): String {
        if (timestampMillis <= 0L) return ""
        return DATE_TIME_FORMATTER.format(Instant.ofEpochMilli(timestampMillis))
    }

    fun formattedFullDate(): String {
        if (timestampMillis <= 0L) return ""
        return FULL_DATE_TIME_FORMATTER.format(Instant.ofEpochMilli(timestampMillis))
    }

    companion object {
        private val DATE_TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm").withZone(ZoneId.systemDefault())
        private val FULL_DATE_TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    }
}

data class SvnBranchTarget(
    val displayName: String,
    val url: String,
    val repoRoot: String,
    val workingCopy: SvnWorkingCopy? = null,
    val isCurrentWorkingCopy: Boolean = false
)

enum class DatePreset(private val key: String) {
    ALL("filter.date.all"),
    TODAY("filter.date.today"),
    LAST_7_DAYS("filter.date.7d"),
    LAST_30_DAYS("filter.date.30d"),
    LAST_90_DAYS("filter.date.90d"),
    THIS_YEAR("filter.date.year"),
    CUSTOM("filter.date.custom");

    val label: String
        get() = ModernSvnLogBundle.message(key)
}

data class SvnLogFilter(
    val query: String = "",
    val useRegex: Boolean = false,
    val matchCase: Boolean = false,
    val selectedAuthors: Set<String> = emptySet(),
    val datePreset: DatePreset = DatePreset.ALL,
    val customDateFromMillis: Long? = null,
    val customDateToMillis: Long? = null,
    val pathFilter: String = ""
) {
    fun hasActiveDateFilter(): Boolean = datePreset != DatePreset.ALL
    fun hasActiveAuthorFilter(): Boolean = selectedAuthors.isNotEmpty()
    fun hasActivePathFilter(): Boolean = pathFilter.isNotBlank()
}
