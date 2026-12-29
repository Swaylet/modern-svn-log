package com.svnmodernlog.ui

import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.DatePreset
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.model.SvnLogFilter
import com.svnmodernlog.util.SvnCodec
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

object SvnFilterEngine {

    private const val DEFAULT_REGEX_TOTAL_BUDGET_MS = 2500L
    private const val DEFAULT_REGEX_PER_COMMIT_BUDGET_MS = 150L

    data class FilterResult(
        val commits: List<SvnCommit>,
        val regexError: String? = null,
        val timedOutCount: Int = 0
    )

    fun apply(
        allCommits: List<SvnCommit>,
        filter: SvnLogFilter,
        newestFirst: Boolean,
        totalBudgetMs: Long = DEFAULT_REGEX_TOTAL_BUDGET_MS,
        perCommitBudgetMs: Long = DEFAULT_REGEX_PER_COMMIT_BUDGET_MS,
        isCancelled: () -> Boolean = { false }
    ): FilterResult {
        var regexPattern: Pattern? = null
        val trimmedQuery = filter.query.trim()
        val revDigits = trimmedQuery.removePrefix("r").removePrefix("R")
        val isRevDigitsQuery = revDigits.isNotEmpty() && revDigits.all { it.isDigit() }
        val revQuery = if (isRevDigitsQuery) revDigits.toLongOrNull() else null

        if (trimmedQuery.isNotEmpty() && filter.useRegex) {
            try {
                val flags = if (filter.matchCase) 0 else (Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
                regexPattern = Pattern.compile(trimmedQuery, flags)
            } catch (ex: PatternSyntaxException) {
                return FilterResult(emptyList(), ex.description ?: message("filter.regex.error"), 0)
            }
        }

        val (dateFrom, dateTo) = resolveDateRange(filter)
        val normalizedPathFilter = filter.pathFilter.trim().replace('\\', '/').trim('/')
        val totalDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalBudgetMs)
        val perCommitBudgetNanos = TimeUnit.MILLISECONDS.toNanos(perCommitBudgetMs)
        var timedOutCount = 0

        val filtered = ArrayList<SvnCommit>(minOf(allCommits.size, 256))
        for (commit in allCommits) {
            if (isCancelled()) {
                return FilterResult(emptyList(), null, 0)
            }

            // 1. Author filter
            if (filter.selectedAuthors.isNotEmpty() && commit.author !in filter.selectedAuthors) {
                continue
            }

            // 2. Date filter
            if (dateFrom != null && commit.timestampMillis < dateFrom) {
                continue
            }
            if (dateTo != null && commit.timestampMillis > dateTo) {
                continue
            }

            // 3. Path filter
            if (normalizedPathFilter.isNotEmpty()) {
                val matchesPath = commit.changedPaths.any { cp ->
                    cp.path.contains(normalizedPathFilter, ignoreCase = true)
                }
                if (!matchesPath) continue
            }

            // 4. Text (commit message) / Revision / Regex filter
            if (trimmedQuery.isNotEmpty()) {
                if (revQuery != null && commit.revision == revQuery) {
                    filtered.add(commit)
                    continue
                }
                if (regexPattern != null) {
                    val now = System.nanoTime()
                    if (now > totalDeadlineNanos) {
                        timedOutCount++
                        continue
                    }
                    val commitDeadline = minOf(totalDeadlineNanos, now + perCommitBudgetNanos)
                    val matched = try {
                        val revText = commit.revision.toString()
                        regexPattern.matcher(SvnCodec.DeadlineCharSequence(commit.message, commitDeadline)).find() ||
                            regexPattern.matcher(SvnCodec.DeadlineCharSequence(revText, commitDeadline)).find()
                    } catch (_: SvnCodec.RegexTimeoutException) {
                        timedOutCount++
                        false
                    } catch (_: StackOverflowError) {
                        timedOutCount++
                        false
                    }
                    if (!matched) continue
                } else {
                    val ignoreCase = !filter.matchCase
                    val matched = commit.message.contains(trimmedQuery, ignoreCase = ignoreCase) ||
                        (isRevDigitsQuery && commit.revision.toString().contains(revDigits))
                    if (!matched) continue
                }
            }

            filtered.add(commit)
        }

        val sorted = if (newestFirst) {
            filtered.sortedByDescending { it.revision }
        } else {
            filtered.sortedBy { it.revision }
        }
        val err = if (timedOutCount > 0) message("filter.regex.too.complex", timedOutCount.toString()) else null
        return FilterResult(sorted, err, timedOutCount)
    }

    internal fun resolveDateRange(filter: SvnLogFilter, todayOverride: LocalDate? = null): Pair<Long?, Long?> {
        val zone = ZoneId.systemDefault()
        val today = todayOverride ?: LocalDate.now(zone)
        return when (filter.datePreset) {
            DatePreset.ALL -> null to null
            DatePreset.TODAY -> today.atStartOfDay(zone).toInstant().toEpochMilli() to null
            // Inclusive of today: today + previous 6 days = 7 calendar days
            DatePreset.LAST_7_DAYS -> today.minusDays(6).atStartOfDay(zone).toInstant().toEpochMilli() to null
            DatePreset.LAST_30_DAYS -> today.minusDays(29).atStartOfDay(zone).toInstant().toEpochMilli() to null
            DatePreset.LAST_90_DAYS -> today.minusDays(89).atStartOfDay(zone).toInstant().toEpochMilli() to null
            DatePreset.THIS_YEAR -> LocalDate.of(today.year, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli() to null
            DatePreset.CUSTOM -> filter.customDateFromMillis to filter.customDateToMillis
        }
    }
}
