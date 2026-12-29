package com.svnmodernlog.ui

import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.DatePreset
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.model.SvnLogFilter
import java.time.LocalDate
import java.time.ZoneId
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

object SvnFilterEngine {

    data class FilterResult(
        val commits: List<SvnCommit>,
        val regexError: String? = null
    )

    fun apply(
        allCommits: List<SvnCommit>,
        filter: SvnLogFilter,
        newestFirst: Boolean
    ): FilterResult {
        var regexPattern: Pattern? = null
        val trimmedQuery = filter.query.trim()
        val revQuery = trimmedQuery.removePrefix("r").removePrefix("R").toLongOrNull()

        if (trimmedQuery.isNotEmpty() && filter.useRegex) {
            try {
                val flags = if (filter.matchCase) 0 else (Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
                regexPattern = Pattern.compile(trimmedQuery, flags)
            } catch (ex: PatternSyntaxException) {
                return FilterResult(emptyList(), ex.description ?: message("filter.regex.error"))
            }
        }

        val (dateFrom, dateTo) = resolveDateRange(filter)
        val normalizedPathFilter = filter.pathFilter.trim().replace('\\', '/').trim('/')

        val filtered = allCommits.filter { commit ->
            // 1. Author filter
            if (filter.selectedAuthors.isNotEmpty() && commit.author !in filter.selectedAuthors) {
                return@filter false
            }

            // 2. Date filter
            if (dateFrom != null && commit.timestampMillis < dateFrom) {
                return@filter false
            }
            if (dateTo != null && commit.timestampMillis > dateTo) {
                return@filter false
            }

            // 3. Path filter
            if (normalizedPathFilter.isNotEmpty()) {
                val matchesPath = commit.changedPaths.any { cp ->
                    cp.path.contains(normalizedPathFilter, ignoreCase = true)
                }
                if (!matchesPath) return@filter false
            }

            // 4. Text / Revision / Regex filter
            if (trimmedQuery.isNotEmpty()) {
                if (revQuery != null && commit.revision == revQuery) {
                    return@filter true
                }
                if (regexPattern != null) {
                    val matched = regexPattern.matcher(commit.message).find() ||
                        regexPattern.matcher(commit.author).find() ||
                        regexPattern.matcher("r${commit.revision}").find() ||
                        commit.changedPaths.any { regexPattern.matcher(it.path).find() }
                    if (!matched) return@filter false
                } else {
                    val ignoreCase = !filter.matchCase
                    val matched = commit.message.contains(trimmedQuery, ignoreCase = ignoreCase) ||
                        commit.author.contains(trimmedQuery, ignoreCase = ignoreCase) ||
                        commit.revision.toString().contains(trimmedQuery) ||
                        commit.changedPaths.any { it.path.contains(trimmedQuery, ignoreCase = ignoreCase) }
                    if (!matched) return@filter false
                }
            }

            true
        }

        val sorted = if (newestFirst) {
            filtered.sortedByDescending { it.revision }
        } else {
            filtered.sortedBy { it.revision }
        }
        return FilterResult(sorted, null)
    }

    private fun resolveDateRange(filter: SvnLogFilter): Pair<Long?, Long?> {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        return when (filter.datePreset) {
            DatePreset.ALL -> null to null
            DatePreset.TODAY -> today.atStartOfDay(zone).toInstant().toEpochMilli() to null
            DatePreset.LAST_7_DAYS -> today.minusDays(7).atStartOfDay(zone).toInstant().toEpochMilli() to null
            DatePreset.LAST_30_DAYS -> today.minusDays(30).atStartOfDay(zone).toInstant().toEpochMilli() to null
            DatePreset.LAST_90_DAYS -> today.minusDays(90).atStartOfDay(zone).toInstant().toEpochMilli() to null
            DatePreset.THIS_YEAR -> LocalDate.of(today.year, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli() to null
            DatePreset.CUSTOM -> filter.customDateFromMillis to filter.customDateToMillis
        }
    }
}
