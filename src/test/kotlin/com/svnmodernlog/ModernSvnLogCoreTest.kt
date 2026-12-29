package com.svnmodernlog

import com.svnmodernlog.core.SvnCliService
import com.svnmodernlog.core.SvnDiffHelper
import com.svnmodernlog.core.SvnWorkingCopyDetector
import com.svnmodernlog.i18n.ModernSvnLogBundle
import com.svnmodernlog.model.DatePreset
import com.svnmodernlog.model.SvnChangedPath
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.model.SvnLogFilter
import com.svnmodernlog.model.SvnWorkingCopy
import com.svnmodernlog.ui.SvnFilterEngine
import com.svnmodernlog.ui.SvnLogTabPanel
import com.svnmodernlog.util.SvnCodec
import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId

class ModernSvnLogCoreTest {

    @Test
    fun testPercentDecodePreservesPlusAndDecodesChineseAndSpaces() {
        val raw = "http://svn.example.com/repo/%E4%B8%AD%E6%96%87%20%E5%88%86%E6%94%AF/c++%20file@2x.txt"
        val decoded = SvnCodec.decodePercent(raw)
        assertEquals("http://svn.example.com/repo/中文 分支/c++ file@2x.txt", decoded)

        // Encoded %2B becomes '+' while literal '+' also stays '+'
        assertEquals("a+b+c", SvnCodec.decodePercent("a+b%2Bc"))
        // Malformed trailing '%' does not throw
        assertEquals("100%real%ZZ", SvnCodec.decodePercent("100%real%ZZ"))
    }

    @Test
    fun testFormatTargetWithPegProtectsAtSignInFilenames() {
        assertEquals("D:\\wc\\icon@2x.png@", SvnCodec.formatTargetWithPeg("D:\\wc\\icon@2x.png", null))
        assertEquals(
            "http://svn.example.com/trunk/icon@2x.png@128",
            SvnCodec.formatTargetWithPeg("http://svn.example.com/trunk/icon@2x.png", 128L)
        )
    }

    @Test
    fun testBuildEncodedUrlHandlesChineseSpacesPlusAndPercent() {
        val url = SvnCodec.buildEncodedUrl("http://svn.example.com/repo", "/分支 A/100% c++@2x.txt")
        assertEquals("http://svn.example.com/repo/%E5%88%86%E6%94%AF%20A/100%25%20c++@2x.txt", url)
        assertEquals("http://svn.example.com/repo/分支 A/100% c++@2x.txt", SvnCodec.decodePercent(url))
    }

    @Test
    fun testStrictUtf8PreservesValidReplacementCharAndStripsBomAndFallsBackToGbk() {
        // Valid UTF-8 containing literal U+FFFD and Chinese text must NOT be misdecoded as GBK
        val validUtf8WithReplacement = "\uFEFF正常UTF8文本包含替换符\uFFFD不应乱码"
        val bytes = validUtf8WithReplacement.toByteArray(StandardCharsets.UTF_8)
        assertEquals("正常UTF8文本包含替换符\uFFFD不应乱码", SvnCodec.decodeBytes(bytes, stripBom = true))

        // Genuine GBK bytes (invalid UTF-8) fall back cleanly to GBK
        val gbkCharset = runCatching { Charset.forName("GBK") }.getOrNull()
        if (gbkCharset != null) {
            val gbkMsg = "svn: E160013: 路径不存在"
            val gbkBytes = gbkMsg.toByteArray(gbkCharset)
            assertEquals(gbkMsg, SvnCodec.decodeBytes(gbkBytes))
        }
    }

    @Test
    fun testWorkingCopyPercentEncodedUrlResolvesLocalFileCleanly() {
        val tempRoot = Files.createTempDirectory("svn-wc-test").toFile()
        try {
            val targetFile = tempRoot.resolve("src/c++ main@2x.cpp")
            targetFile.parentFile.mkdirs()
            targetFile.writeText("int main() { return 0; }")

            val wc = SvnWorkingCopy(
                localPath = tempRoot.absolutePath,
                displayName = "中文模块",
                url = "http://svn.example.com/repo/Branch/%E5%88%86%E6%94%AF%201/%E4%B8%AD%E6%96%87%E6%A8%A1%E5%9D%97",
                repoRoot = "http://svn.example.com/repo"
            )
            assertEquals("/Branch/分支 1/中文模块", wc.repoRelativePrefix)

            val cpSameBranch = SvnChangedPath(
                action = "M",
                path = "/Branch/分支 1/中文模块/src/c++ main@2x.cpp",
                kind = "file"
            )
            assertEquals(targetFile.canonicalFile, SvnDiffHelper.resolveLocalFile(cpSameBranch, wc)?.canonicalFile)

            // Cross-branch viewed URL (also percent-encoded) resolves to local file
            val cpOtherBranch = SvnChangedPath(
                action = "M",
                path = "/Branch/分支 2/中文模块/src/c++ main@2x.cpp",
                kind = "file"
            )
            val resolvedCross = SvnDiffHelper.resolveLocalFile(
                cpOtherBranch,
                wc,
                "http://svn.example.com/repo/Branch/%E5%88%86%E6%94%AF%202/%E4%B8%AD%E6%96%87%E6%A8%A1%E5%9D%97"
            )
            assertEquals(targetFile.canonicalFile, resolvedCross?.canonicalFile)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun testStructuralBadgesZeroTextGuessing() {
        // 1. Business commit whose message mentions "merge" and "tag" -> NO badge!
        val normalCommit = SvnCommit(
            revision = 100L,
            author = "alice",
            timestampMillis = 1000L,
            message = "修复订单合并金额及 create tag 失败问题",
            changedPaths = listOf(
                SvnChangedPath(action = "M", path = "/Base/mod/src/Order.java", kind = "file", textMods = true)
            )
        )
        assertNull(normalCommit.extractBadge())

        // 2. Branch creation copied from nested Tag -> BRANCH
        val branchFromNestedTag = SvnCommit(
            revision = 101L,
            author = "jenkins",
            timestampMillis = 2000L,
            message = "",
            changedPaths = listOf(
                SvnChangedPath(
                    action = "A",
                    path = "/Branch/B3368/1541-Risk",
                    kind = "dir",
                    copyFromPath = "/Tag/Risk/v1.6.3/1541-Risk",
                    copyFromRev = 99L
                )
            )
        )
        assertEquals("Branch" to SvnCommit.BadgeKind.BRANCH, branchFromNestedTag.extractBadge())

        // 3. Tag creation -> TAG
        val tagCommit = SvnCommit(
            revision = 102L,
            author = "jenkins",
            timestampMillis = 3000L,
            message = "",
            changedPaths = listOf(
                SvnChangedPath(
                    action = "A",
                    path = "/tags/v2.0.0",
                    kind = "dir",
                    copyFromPath = "/trunk",
                    copyFromRev = 101L
                )
            )
        )
        assertEquals("Tag" to SvnCommit.BadgeKind.TAG, tagCommit.extractBadge())

        // 4. Standard svn merge modifying existing files + root svn:mergeinfo property -> MERGE
        val propModMerge = SvnCommit(
            revision = 103L,
            author = "bob",
            timestampMillis = 4000L,
            message = "sync",
            changedPaths = listOf(
                SvnChangedPath(action = "M", path = "/Base/6101-Management", kind = "dir", propMods = true, textMods = false),
                SvnChangedPath(action = "M", path = "/Base/6101-Management/src/Service.java", kind = "file", propMods = false, textMods = true)
            )
        )
        assertEquals("Merge" to SvnCommit.BadgeKind.MERGE, propModMerge.extractBadge())

        // 5. Same-branch file rename -> NO badge
        val sameBranchRename = SvnCommit(
            revision = 104L,
            author = "bob",
            timestampMillis = 5000L,
            message = "rename class",
            changedPaths = listOf(
                SvnChangedPath(
                    action = "A",
                    path = "/Branch/B3368/mod/src/NewName.java",
                    kind = "file",
                    copyFromPath = "/Branch/B3368/mod/src/OldName.java",
                    copyFromRev = 103L
                ),
                SvnChangedPath(action = "D", path = "/Branch/B3368/mod/src/OldName.java", kind = "file")
            )
        )
        assertNull(sameBranchRename.extractBadge())
    }

    @Test
    fun testNormalDotStarRegexOnLongMultilineCommitDoesNotFalseAbort() {
        val longMultilineMessage = (1..20).joinToString("\n") { line ->
            "第${line}行详细业务说明：调整机构交易风控限额校验与清算批处理状态流转逻辑，补充异常日志输出。"
        } + "\n最后一行：修复并发幂等校验问题"
        val commits = listOf(
            SvnCommit(revision = 601L, author = "dev", timestampMillis = 1000L, message = longMultilineMessage),
            SvnCommit(revision = 602L, author = "dev", timestampMillis = 2000L, message = "普通重构说明".repeat(80))
        )
        val filter = SvnLogFilter(query = ".*修复.*", useRegex = true)
        val result = SvnFilterEngine.apply(commits, filter, newestFirst = true)
        assertNull("Normal .*修复.* regex must not trigger complexity error", result.regexError)
        assertEquals(listOf(601L), result.commits.map { it.revision })
    }

    @Test
    fun testCatastrophicRegexAbortsWithinTimeBudgetWithoutFreezing() {
        val commits = listOf(
            SvnCommit(
                revision = 500L,
                author = "dev",
                timestampMillis = 1000L,
                message = "a".repeat(60) + "!="
            )
        )
        val startMs = System.currentTimeMillis()
        val filter = SvnLogFilter(query = "((a+)+)+=", useRegex = true)
        val result = SvnFilterEngine.apply(
            allCommits = commits,
            filter = filter,
            newestFirst = true,
            totalBudgetMs = 300L,
            perCommitBudgetMs = 100L
        )
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue(result.commits.isEmpty())
        assertEquals(1, result.timedOutCount)
        assertNotNull(result.regexError)
        assertTrue("Expected abort within ~1.5s, took ${elapsedMs}ms", elapsedMs < 2000L)
    }

    @Test
    fun testRecursiveAlternationRegexStackOverflowHandledGracefully() {
        val hugeMessage = "x".repeat(20_000) + "\nfooter"
        val commits = listOf(
            SvnCommit(revision = 701L, author = "dev", timestampMillis = 1000L, message = hugeMessage),
            SvnCommit(revision = 702L, author = "dev", timestampMillis = 2000L, message = "short\nmatched KEY ok")
        )
        // `(.|\n)*KEY` overflows Java's recursive regex Branch stack on 20k chars without StackOverflowError guard
        val result = SvnFilterEngine.apply(
            allCommits = commits,
            filter = SvnLogFilter(query = "(.|\\n)*KEY", useRegex = true),
            newestFirst = true
        )
        assertEquals(listOf(702L), result.commits.map { it.revision })
        assertEquals(1, result.timedOutCount)
        assertNotNull(result.regexError)
    }

    @Test
    fun testLarge5000MultilineCommitsDotStarRegexMatchesAllWithoutDropping() {
        val msg = (1..10).joinToString("\n") { "line $it normal business description text" } + "\nline 11 target KEY matched"
        val commits = (1L..5000L).map { rev ->
            SvnCommit(revision = rev, author = "dev", timestampMillis = rev * 1000L, message = msg)
        }
        val result = SvnFilterEngine.apply(
            allCommits = commits,
            filter = SvnLogFilter(query = ".*KEY.*", useRegex = true),
            newestFirst = true
        )
        assertEquals(0, result.timedOutCount)
        assertNull(result.regexError)
        assertEquals(5000, result.commits.size)
    }

    @Test
    fun testRangeDiffPreBranchPathResolutionForDirectoryAndSingleFileTargets() {
        // Case 1: Single-file target (/Branch/B9/mod/a.txt), comparing r9 and r10 both before branch creation (/Base/mod/a.txt)
        val singleFileTargetPrefix = "/Branch/B9/mod/a.txt"
        val olderSinglePrefix = "/Base/mod/a.txt"
        val newerSinglePrefix = "/Base/mod/a.txt"
        val singleRel = SvnDiffHelper.extractRelativeSubPath(
            "/Branch/B9/mod/a.txt",
            listOf(singleFileTargetPrefix, newerSinglePrefix, olderSinglePrefix)
        )
        assertEquals("", singleRel)
        assertEquals("/Base/mod/a.txt", SvnDiffHelper.resolveVersionedPath("/Branch/B9/mod/a.txt", singleRel, olderSinglePrefix))
        assertEquals("/Base/mod/a.txt", SvnDiffHelper.resolveVersionedPath("/Branch/B9/mod/a.txt", singleRel, newerSinglePrefix))

        // Case 2: Directory/branch target (/Branch/B9/mod), comparing r9 (pre-branch /Base/mod) vs r12 (post-branch /Branch/B9/mod)
        val dirTargetPrefix = "/Branch/B9/mod"
        val olderDirPrefix = "/Base/mod"
        val newerDirPrefix = "/Branch/B9/mod"
        val dirRel = SvnDiffHelper.extractRelativeSubPath(
            "/Branch/B9/mod/src/Foo.java",
            listOf(dirTargetPrefix, newerDirPrefix, olderDirPrefix)
        )
        assertEquals("src/Foo.java", dirRel)
        assertEquals("/Base/mod/src/Foo.java", SvnDiffHelper.resolveVersionedPath("/Branch/B9/mod/src/Foo.java", dirRel, olderDirPrefix))
        assertEquals("/Branch/B9/mod/src/Foo.java", SvnDiffHelper.resolveVersionedPath("/Branch/B9/mod/src/Foo.java", dirRel, newerDirPrefix))
    }

    @Test
    fun testScrollAutoLoadPredicateAvoidsSpuriousResizeLoadAndSupportsDragAndAscending() {
        // Descending: layout resize without movement (currentVal == prevVal) must NOT auto-load
        assertFalse(
            SvnLogTabPanel.shouldTriggerScrollAutoLoad(
                newestFirst = true, currentVal = 400, prevVal = 400, maxScroll = 420
            )
        )
        // Descending: drag/wheel downward into bottom threshold -> triggers
        assertTrue(
            SvnLogTabPanel.shouldTriggerScrollAutoLoad(
                newestFirst = true, currentVal = 380, prevVal = 120, maxScroll = 420
            )
        )
        // Ascending: scrolling down to bottom (newest commits) must NOT load older history
        assertFalse(
            SvnLogTabPanel.shouldTriggerScrollAutoLoad(
                newestFirst = false, currentVal = 415, prevVal = 120, maxScroll = 420
            )
        )
        // Ascending: actively scrolling UP to top (oldest commits) -> triggers
        assertTrue(
            SvnLogTabPanel.shouldTriggerScrollAutoLoad(
                newestFirst = false, currentVal = 4, prevVal = 180, maxScroll = 420
            )
        )
    }

    @Test
    fun testLast7DaysIsExactly7CalendarDays() {
        val zone = ZoneId.systemDefault()
        val refToday = LocalDate.of(2026, 12, 29)
        val (fromMillis, _) = SvnFilterEngine.resolveDateRange(
            SvnLogFilter(datePreset = DatePreset.LAST_7_DAYS),
            todayOverride = refToday
        )
        val expectedStart = LocalDate.of(2026, 12, 23).atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals(expectedStart, fromMillis)
    }

    @Test
    fun testNaturalDescendingSortAndXmlLogParsing() {
        val branches = listOf("B985-Old", "B3368-New", "B1052-Mid", "feature-a", "feature-b")
        val sorted = branches.sortedWith(SvnCliService.NATURAL_DESC_COMPARATOR)
        assertEquals(listOf("feature-b", "feature-a", "B3368-New", "B1052-Mid", "B985-Old"), sorted)

        val sampleXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <log>
              <logentry revision="123456">
                <author>alice</author>
                <date>2026-12-29T08:00:00.000000Z</date>
                <paths>
                  <path kind="dir" action="M" prop-mods="true" text-mods="false">/trunk</path>
                  <path kind="file" action="M" prop-mods="false" text-mods="true">/trunk/c++.txt</path>
                </paths>
                <msg>merge changes</msg>
              </logentry>
            </log>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val parsed = SvnCliService.parseLogXml(sampleXml)
        assertEquals(1, parsed.size)
        assertEquals(123456L, parsed[0].revision)
        assertTrue(parsed[0].changedPaths[0].propMods)
        assertFalse(parsed[0].changedPaths[0].textMods)
        assertTrue(parsed[0].changedPaths[1].textMods)
        assertEquals("Merge" to SvnCommit.BadgeKind.MERGE, parsed[0].extractBadge())
    }

    @Test
    fun testDeepAncestorWorkingCopyDetectionBeyond15Levels() {
        val tempWc = Files.createTempDirectory("svn-deep-wc").toFile()
        try {
            tempWc.resolve(".svn").mkdirs()
            val deepDir = tempWc.resolve("a/b/c/d/e/f/g/h/i/j/k/l/m/n/o/p/q")
            deepDir.mkdirs()
            val found = SvnWorkingCopyDetector.findNearestWorkingCopyDir(deepDir)
            assertEquals(tempWc.canonicalFile, found?.canonicalFile)
        } finally {
            tempWc.deleteRecursively()
        }
    }

    @Test
    fun testBundleFormatsLargeRevisionWithoutThousandSeparators() {
        val formatted = ModernSvnLogBundle.message("table.menu.copy.rev", 123456L)
        assertTrue("Expected r123456 without comma, got: $formatted", formatted.contains("123456"))
        assertFalse("Must not contain thousand separator comma: $formatted", formatted.contains("123,456"))
    }
}
