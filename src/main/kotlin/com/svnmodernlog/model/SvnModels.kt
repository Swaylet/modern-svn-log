package com.svnmodernlog.model

import com.svnmodernlog.i18n.ModernSvnLogBundle
import com.svnmodernlog.util.SvnCodec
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
            val cleanUrl = SvnCodec.decodePercent(url.trimEnd('/'))
            val cleanRoot = SvnCodec.decodePercent(repoRoot.trimEnd('/'))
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
    val copyFromRev: Long? = null,
    val propMods: Boolean = false,
    val textMods: Boolean = false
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
    @Transient
    private var badgeComputed: Boolean = false

    @Transient
    private var cachedBadge: Pair<String, BadgeKind>? = null

    val firstLineMessage: String
        get() {
            val trimmed = message.trim()
            if (trimmed.isEmpty()) return ModernSvnLogBundle.message("table.no.message")
            val idx = trimmed.indexOf('\n')
            return if (idx >= 0) trimmed.substring(0, idx).trim() else trimmed
        }

    /**
     * Classifies the commit strictly from SVN structural metadata (`changedPaths`, `copyFromPath`,
     * and `prop-mods`/`text-mods`), with zero reliance on user-written commit messages.
     *
     * Priority:
     * 1. TAG    — copy (`A`/`R` with `copyFromPath`) targeting an SVN tags container (`/tags/<name>` or `/tag/<name>`).
     * 2. BRANCH — directory-level copy (`A`/`R` with `copyFromPath`) into an SVN branch container at branch root
     *             (`relDepth == 0`) or top-level module (`relDepth == 1` without file edits), regardless of whether
     *             the source is trunk, baseline, a nested tag, or another branch.
     * 3. MERGE  — (a) cross-branch copy (`A`/`R` with `copyFromPath`) bringing files/subdirectories from another branch
     *                 (same-branch renames/moves are explicitly excluded), OR
     *             (b) standard `svn merge` modifying `svn:mergeinfo` (`kind="dir" action="M" prop-mods="true"
     *                 text-mods="false"`) on a branch/module root (or multiple subtrees) alongside file changes.
     */
    fun extractBadge(): Pair<String, BadgeKind>? {
        if (badgeComputed) return cachedBadge
        val computed = computeBadgeInternal()
        cachedBadge = computed
        badgeComputed = true
        return computed
    }

    private fun computeBadgeInternal(): Pair<String, BadgeKind>? {
        val copies = changedPaths.filter {
            (it.action == "A" || it.action == "R") && !it.copyFromPath.isNullOrBlank()
        }

        if (copies.isNotEmpty()) {
            // 1. TAG: copy targeting a recognized SVN tag directory
            val hasTagCopy = copies.any { cp ->
                val dst = parseBranchAnchor(cp.path) ?: return@any false
                if (dst.type != AnchorType.TAG) return@any false
                val src = parseBranchAnchor(cp.copyFromPath!!)
                src == null || !src.anchor.equals(dst.anchor, ignoreCase = true)
            }
            if (hasTagCopy) return "Tag" to BadgeKind.TAG

            // 2. BRANCH: directory copy into a branch container at branch root (relDepth == 0)
            //    or top-level module (relDepth == 1 without unrelated file edits), from any external source
            val hasFileModifyOrDelete = changedPaths.any {
                (it.kind == "file" || (it.kind.isEmpty() && it.fileName.contains('.'))) &&
                    (it.action == "M" || it.action == "D")
            }
            val isBranchCreation = copies.any { cp ->
                val isDir = cp.kind == "dir" || (cp.kind.isEmpty() && !cp.fileName.contains('.'))
                if (!isDir) return@any false
                val dst = parseBranchAnchor(cp.path) ?: return@any false
                if (dst.type != AnchorType.BRANCH) return@any false
                val src = parseBranchAnchor(cp.copyFromPath!!)
                if (src != null && src.anchor.equals(dst.anchor, ignoreCase = true)) return@any false
                dst.relDepth == 0 || (dst.relDepth == 1 && !hasFileModifyOrDelete)
            }
            if (isBranchCreation) return "Branch" to BadgeKind.BRANCH

            // 3a. MERGE: cross-branch file/subtree incorporation (excluding same-branch renames/moves)
            val hasCrossBranchCopy = copies.any { cp ->
                val dst = parseBranchAnchor(cp.path) ?: return@any false
                val src = parseBranchAnchor(cp.copyFromPath!!) ?: return@any false
                !dst.anchor.equals(src.anchor, ignoreCase = true)
            }
            if (hasCrossBranchCopy) return "Merge" to BadgeKind.MERGE
        }

        // 3b. MERGE (mergeinfo property metadata): `svn merge` with only modified/deleted existing files
        //     updates `svn:mergeinfo` on the target branch/module root (or multiple subtrees) alongside file changes.
        val dirPropMods = changedPaths.filter { cp ->
            cp.kind == "dir" && cp.action == "M" && cp.propMods && !cp.textMods
        }
        if (dirPropMods.isNotEmpty()) {
            val hasRootOrMultiDirPropMod = dirPropMods.size >= 2 || dirPropMods.any { isBranchOrModuleRoot(it.path) }
            val hasFileContentChange = changedPaths.any { cp ->
                val isFile = cp.kind == "file" || (cp.kind.isEmpty() && cp.fileName.contains('.'))
                isFile && (cp.textMods || cp.action == "A" || cp.action == "D" || cp.action == "R")
            }
            if (hasRootOrMultiDirPropMod && hasFileContentChange) {
                return "Merge" to BadgeKind.MERGE
            }
        }

        return null
    }

    enum class BadgeKind { BRANCH, MERGE, TAG }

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
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss").withZone(ZoneId.systemDefault())
        private val FULL_DATE_TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

        private enum class AnchorType { MAINLINE, BRANCH, TAG }

        private data class BranchAnchor(
            val anchor: String,
            val relDepth: Int,
            val type: AnchorType
        )

        private val MAINLINE_ROOTS = setOf("trunk", "main", "master", "base", "baseline", "develop", "dev")
        private val BRANCH_CONTAINERS = setOf("branches", "branch", "releases", "release", "features", "hotfix")
        private val TAG_CONTAINERS = setOf("tags", "tag")
        private val CODE_DIR_STOPS = setOf("src", "source", "app", "lib", "libs", "web", "test", "tests", "docs", "doc", "config", "resources")

        private fun parseBranchAnchor(rawPath: String): BranchAnchor? {
            val segments = rawPath.trim('/').split('/').filter { it.isNotEmpty() }
            if (segments.isEmpty()) return null
            val maxScanIdx = minOf(1, segments.lastIndex)
            for (i in 0..maxScanIdx) {
                val seg = segments[i]
                val lower = seg.lowercase()
                if (lower in CODE_DIR_STOPS) return null
                if (lower in TAG_CONTAINERS) {
                    if (i + 1 <= segments.lastIndex) {
                        val anchor = "/" + segments.take(i + 2).joinToString("/")
                        val relDepth = segments.size - (i + 2)
                        return BranchAnchor(anchor, relDepth, AnchorType.TAG)
                    }
                    return null
                }
                if (lower in BRANCH_CONTAINERS) {
                    if (i + 1 <= segments.lastIndex) {
                        val anchor = "/" + segments.take(i + 2).joinToString("/")
                        val relDepth = segments.size - (i + 2)
                        return BranchAnchor(anchor, relDepth, AnchorType.BRANCH)
                    }
                    return null
                }
                if (lower in MAINLINE_ROOTS) {
                    val anchor = "/" + segments.take(i + 1).joinToString("/")
                    val relDepth = segments.size - (i + 1)
                    return BranchAnchor(anchor, relDepth, AnchorType.MAINLINE)
                }
            }
            return null
        }

        private fun isBranchOrModuleRoot(rawPath: String): Boolean {
            val anchor = parseBranchAnchor(rawPath)
            if (anchor != null) return anchor.relDepth <= 1
            val segCount = rawPath.trim('/').split('/').count { it.isNotEmpty() }
            return segCount in 1..2
        }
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
