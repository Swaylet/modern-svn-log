package com.svnmodernlog.core

import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.SvnBranchTarget
import com.svnmodernlog.model.SvnChangedPath
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.model.SvnWorkingCopy
import com.svnmodernlog.settings.SvnLogSettings
import com.svnmodernlog.util.SvnCodec
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory

object SvnCliService {

    private const val MAX_CACHE_TOTAL_BYTES = 32L * 1024 * 1024 // 32 MB total budget
    private const val MAX_CACHE_SINGLE_BYTES = 4 * 1024 * 1024  // Skip caching single files > 4 MB
    private const val MAX_CACHE_ENTRIES = 120

    private val cacheLock = Any()
    private var cachedBytesTotal = 0L
    private val fileContentCache = object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {}

    private fun getCachedContent(key: String): ByteArray? = synchronized(cacheLock) {
        fileContentCache[key]
    }

    private fun putCachedContent(key: String, bytes: ByteArray) {
        if (bytes.size > MAX_CACHE_SINGLE_BYTES) return
        synchronized(cacheLock) {
            fileContentCache.remove(key)?.let { old -> cachedBytesTotal -= old.size }
            fileContentCache[key] = bytes
            cachedBytesTotal += bytes.size
            val iter = fileContentCache.entries.iterator()
            while (iter.hasNext() && (fileContentCache.size > MAX_CACHE_ENTRIES || cachedBytesTotal > MAX_CACHE_TOTAL_BYTES)) {
                val eldest = iter.next()
                cachedBytesTotal -= eldest.value.size
                iter.remove()
            }
        }
    }

    fun getVersion(
        svnExe: String = SvnLogSettings.getInstance().resolveSvnExecutable(),
        activeProcess: AtomicReference<Process?>? = null,
        indicator: ProgressIndicator? = null
    ): String {
        val output = runCommandBytes(listOf(svnExe, "--version", "--quiet"), null, 10, activeProcess, indicator)
        return SvnCodec.decodeBytes(output).trim()
    }

    fun enrichWorkingCopyInfo(
        wc: SvnWorkingCopy,
        activeProcess: AtomicReference<Process?>? = null,
        indicator: ProgressIndicator? = null
    ): SvnWorkingCopy {
        val info = fetchInfo(wc.localPath, workDir = File(wc.localPath), activeProcess = activeProcess, indicator = indicator)
        return wc.copy(
            url = info.url,
            repoRoot = info.repoRoot,
            currentRevision = info.revision
        )
    }

    data class SvnInfoResult(
        val url: String,
        val repoRoot: String,
        val revision: Long
    )

    fun fetchInfo(
        target: String,
        workDir: File? = null,
        activeProcess: AtomicReference<Process?>? = null,
        operativeRevision: Long? = null,
        pegRevision: Long? = null,
        indicator: ProgressIndicator? = null
    ): SvnInfoResult {
        val svnExe = SvnLogSettings.getInstance().resolveSvnExecutable()
        val args = mutableListOf(svnExe, "info", "--xml", "--non-interactive")
        if (operativeRevision != null && operativeRevision > 0L) {
            args.add("-r")
            args.add(operativeRevision.toString())
        }
        args.add(SvnCodec.formatTargetWithPeg(target, pegRevision))
        val bytes = runCommandBytes(args, workDir, 20, activeProcess, indicator)
        val doc = parseXml(bytes)
        val entry = doc.getElementsByTagName("entry").item(0) as? Element
            ?: throw IllegalStateException(message("cli.error.invalid.info", target))
        val rev = entry.getAttribute("revision").toLongOrNull() ?: -1L
        val url = entry.getElementsByTagName("url").item(0)?.textContent?.trim().orEmpty()
        val root = entry.getElementsByTagName("root").item(0)?.textContent?.trim().orEmpty()
        return SvnInfoResult(url = url, repoRoot = root, revision = rev)
    }

    fun fetchLog(
        targetUrlOrPath: String,
        revisionRange: String? = null,
        limit: Int? = null,
        pegRevision: Long? = null,
        workDir: File? = null,
        activeProcess: AtomicReference<Process?>? = null,
        timeoutSeconds: Long = 90,
        indicator: ProgressIndicator? = null
    ): List<SvnCommit> {
        val svnExe = SvnLogSettings.getInstance().resolveSvnExecutable()
        val args = mutableListOf(svnExe, "log", "-v", "--xml", "--non-interactive")
        if (!revisionRange.isNullOrBlank()) {
            args.add("-r")
            args.add(revisionRange)
        }
        if (limit != null && limit > 0) {
            args.add("--limit")
            args.add(limit.toString())
        }
        args.add(SvnCodec.formatTargetWithPeg(targetUrlOrPath, pegRevision))

        val bytes = runCommandBytes(args, workDir, timeoutSeconds, activeProcess, indicator)
        return parseLogXml(bytes)
    }

    /**
     * Runs `svn diff --summarize --xml -r olderRev:newerRev <targetUrl>@<pegRevision>` to compute
     * the exact net changed files between any two revisions (including across branch creation).
     */
    fun fetchDiffSummarize(
        targetUrl: String,
        repoRoot: String,
        olderRev: Long,
        newerRev: Long,
        pegRevision: Long? = newerRev,
        workDir: File? = null,
        activeProcess: AtomicReference<Process?>? = null,
        indicator: ProgressIndicator? = null
    ): List<SvnChangedPath> {
        val svnExe = SvnLogSettings.getInstance().resolveSvnExecutable()
        val bytes = runCommandBytes(
            listOf(
                svnExe, "diff", "--summarize", "--xml", "--non-interactive",
                "-r", "$olderRev:$newerRev",
                SvnCodec.formatTargetWithPeg(targetUrl, pegRevision)
            ),
            workDir,
            60,
            activeProcess,
            indicator
        )
        val doc = parseXml(bytes)
        val nodes = doc.getElementsByTagName("path")
        val cleanRootDecoded = SvnCodec.decodePercent(repoRoot.trimEnd('/'))
        val results = ArrayList<SvnChangedPath>(nodes.length)
        for (i in 0 until nodes.length) {
            val elem = nodes.item(i) as? Element ?: continue
            val itemStatus = elem.getAttribute("item").lowercase()
            val kind = elem.getAttribute("kind").orEmpty()
            val fullOrRel = elem.textContent?.trim().orEmpty()
            if (fullOrRel.isEmpty()) continue

            val action = when (itemStatus) {
                "added" -> "A"
                "deleted" -> "D"
                "replaced" -> "R"
                else -> "M"
            }
            val decoded = SvnCodec.decodePercent(fullOrRel)
            val repoRel = if (cleanRootDecoded.isNotEmpty() && decoded.startsWith(cleanRootDecoded)) {
                decoded.removePrefix(cleanRootDecoded).ifEmpty { "/" }
            } else {
                decoded
            }
            results.add(
                SvnChangedPath(
                    action = action,
                    path = repoRel,
                    kind = kind
                )
            )
        }
        return results
    }

    fun fetchFileContent(
        repoRoot: String,
        repoRelativePath: String,
        operativeRevision: Long,
        pegRevision: Long = operativeRevision,
        workDir: File? = null,
        activeProcess: AtomicReference<Process?>? = null,
        indicator: ProgressIndicator? = null
    ): ByteArray {
        val cleanRoot = repoRoot.trimEnd('/')
        val cleanPath = if (repoRelativePath.startsWith("/")) repoRelativePath else "/$repoRelativePath"
        val cacheKey = "$cleanRoot$cleanPath@$operativeRevision(peg=$pegRevision)"
        getCachedContent(cacheKey)?.let { return it }

        val fullUrl = buildEncodedSvnUrl(cleanRoot, cleanPath)
        val svnExe = SvnLogSettings.getInstance().resolveSvnExecutable()
        val bytes = runCommandBytes(
            listOf(
                svnExe, "cat", "--non-interactive",
                "-r", operativeRevision.toString(),
                SvnCodec.formatTargetWithPeg(fullUrl, pegRevision)
            ),
            workDir,
            30,
            activeProcess,
            indicator
        )
        putCachedContent(cacheKey, bytes)
        return bytes
    }

    /**
     * Discovers sibling branches for the given working copy by recognizing standard SVN layouts
     * (trunk/branches/tags or Base/BaseLine/Branch/Tags), prioritizing branches referenced in loaded commits
     * and sorting newest branch names first using `svn list --xml` (UTF-8 safe for non-ASCII branch names).
     */
    fun discoverSiblingBranches(
        wc: SvnWorkingCopy,
        loadedCommits: List<SvnCommit> = emptyList(),
        workDir: File? = null
    ): List<SvnBranchTarget> {
        if (wc.url.isBlank() || wc.repoRoot.isBlank()) return emptyList()
        val results = mutableListOf<SvnBranchTarget>()
        val cleanUrl = wc.url.trimEnd('/')
        val cleanRoot = wc.repoRoot.trimEnd('/')
        val decodedUrl = SvnCodec.decodePercent(cleanUrl)
        val decodedRoot = SvnCodec.decodePercent(cleanRoot)
        val relPath = if (decodedUrl.startsWith(decodedRoot)) {
            decodedUrl.removePrefix(decodedRoot)
        } else {
            cleanUrl.removePrefix(cleanRoot)
        }

        // Always include current working copy first
        results.add(
            SvnBranchTarget(
                displayName = extractBranchLabel(relPath, wc.displayName),
                url = cleanUrl,
                repoRoot = cleanRoot,
                workingCopy = wc,
                isCurrentWorkingCopy = true
            )
        )

        // Extract branches referenced in loaded commits
        val referencedBranches = LinkedHashSet<String>()
        val msgBranchRegex = Regex("""(Branch|branches)/([^/\s:,]+)""")
        for (c in loadedCommits) {
            msgBranchRegex.findAll(c.message).forEach { m -> referencedBranches.add(m.groupValues[2]) }
            for (cp in c.changedPaths) {
                cp.copyFromPath?.let { p ->
                    msgBranchRegex.find(p)?.let { m -> referencedBranches.add(m.groupValues[2]) }
                }
            }
        }

        // Pattern 1: .../(Branch|branches|Release|releases|Tags|tags)/<branchName>/<module...>
        val branchRegex = Regex("""^(.*?)/(Branch|branches|Release|releases|Tags|tags)/([^/]+)(/.*)?$""")
        val branchMatch = branchRegex.matchEntire(relPath)
        if (branchMatch != null) {
            val prefix = branchMatch.groupValues[1]
            val branchDir = branchMatch.groupValues[2]
            val currentBranch = branchMatch.groupValues[3]
            val moduleSuffix = branchMatch.groupValues[4]

            val trunkNames = when (branchDir) {
                "Branch" -> listOf("Base", "BaseLine", "Trunk", "trunk", "main")
                else -> listOf("trunk", "main", "master", "Base", "BaseLine", "Trunk")
            }
            for (trunkName in trunkNames) {
                val candidateUrl = buildEncodedSvnUrl(cleanRoot, "$prefix/$trunkName$moduleSuffix")
                if (urlExists(candidateUrl, workDir)) {
                    results.add(
                        SvnBranchTarget(
                            displayName = "$trunkName (${message("filter.branch.main.suffix")})",
                            url = candidateUrl,
                            repoRoot = cleanRoot,
                            workingCopy = wc
                        )
                    )
                    break
                }
            }

            val branchesContainerUrl = buildEncodedSvnUrl(cleanRoot, "$prefix/$branchDir")
            val allSiblings = listDirectoryNames(branchesContainerUrl, workDir)
                .filter { it != currentBranch }
            val prioritized =
                allSiblings.filter { it in referencedBranches }.sortedWith(NATURAL_DESC_COMPARATOR) +
                    allSiblings.filter { it !in referencedBranches }.sortedWith(NATURAL_DESC_COMPARATOR)
            for (sibling in prioritized) {
                val siblingUrl = buildEncodedSvnUrl(cleanRoot, "$prefix/$branchDir/$sibling$moduleSuffix")
                results.add(
                    SvnBranchTarget(
                        displayName = "$branchDir/$sibling",
                        url = siblingUrl,
                        repoRoot = cleanRoot,
                        workingCopy = wc
                    )
                )
            }
            return results.distinctBy { it.url }
        }

        // Pattern 2: .../(trunk|main|master|Base|BaseLine|Trunk)/...
        val trunkRegex = Regex("""^(.*?)/(trunk|main|master|Base|BaseLine|Trunk)(/.*)?$""")
        val trunkMatch = trunkRegex.matchEntire(relPath)
        if (trunkMatch != null) {
            val prefix = trunkMatch.groupValues[1]
            val trunkDir = trunkMatch.groupValues[2]
            val moduleSuffix = trunkMatch.groupValues[3]
            val branchDirCandidates = if (trunkDir == "Base" || trunkDir == "BaseLine" || trunkDir == "Trunk") {
                listOf("Branch", "branches", "Release", "releases")
            } else {
                listOf("branches", "Branch", "releases", "Release")
            }
            for (branchDir in branchDirCandidates) {
                val containerUrl = buildEncodedSvnUrl(cleanRoot, "$prefix/$branchDir")
                val allSiblings = listDirectoryNames(containerUrl, workDir)
                if (allSiblings.isNotEmpty()) {
                    val prioritized =
                        allSiblings.filter { it in referencedBranches }.sortedWith(NATURAL_DESC_COMPARATOR) +
                            allSiblings.filter { it !in referencedBranches }.sortedWith(NATURAL_DESC_COMPARATOR)
                    for (sibling in prioritized) {
                        results.add(
                            SvnBranchTarget(
                                displayName = "$branchDir/$sibling",
                                url = buildEncodedSvnUrl(cleanRoot, "$prefix/$branchDir/$sibling$moduleSuffix"),
                                repoRoot = cleanRoot,
                                workingCopy = wc
                            )
                        )
                    }
                    break
                }
            }
            return results.distinctBy { it.url }
        }

        // Pattern 3 (Universal fallback for non-standard SVN layouts): list sibling folders under parent URL
        val parentRelPath = relPath.trimEnd('/').substringBeforeLast('/', "")
        val currentLeaf = relPath.trimEnd('/').substringAfterLast('/')
        if (relPath.trim('/').isNotEmpty()) {
            val parentUrl = buildEncodedSvnUrl(cleanRoot, parentRelPath)
            val siblings = listDirectoryNames(parentUrl, workDir)
                .filter { it != currentLeaf }
                .sortedWith(NATURAL_DESC_COMPARATOR)
            for (sibling in siblings) {
                results.add(
                    SvnBranchTarget(
                        displayName = sibling,
                        url = buildEncodedSvnUrl(parentUrl, sibling),
                        repoRoot = cleanRoot,
                        workingCopy = wc
                    )
                )
            }
        }

        return results.distinctBy { it.url }
    }

    /**
     * Given a branch+module URL like `.../Branch/B1052-IPv6Test/1541-Risk`, returns the parent branch root
     * `.../Branch/B1052-IPv6Test` if a module suffix was appended, or null otherwise.
     */
    fun extractBranchRootFallbackUrl(branchTargetUrl: String, repoRoot: String): String? {
        val cleanUrl = SvnCodec.decodePercent(branchTargetUrl.trimEnd('/'))
        val cleanRootDecoded = SvnCodec.decodePercent(repoRoot.trimEnd('/'))
        val cleanRootEncoded = repoRoot.trimEnd('/')
        if (cleanRootDecoded.isBlank() || !cleanUrl.startsWith(cleanRootDecoded)) return null
        val relPath = cleanUrl.removePrefix(cleanRootDecoded)
        val m = Regex("""^(.*?/(?:Branch|branches|Release|releases)/[^/]+)/.+$""").matchEntire(relPath) ?: return null
        return buildEncodedSvnUrl(cleanRootEncoded, m.groupValues[1])
    }

    private fun extractBranchLabel(relPath: String, fallback: String): String {
        val branchRegex = Regex("""^.*/(Branch|branches|Release|releases)/([^/]+)(/.*)?$""")
        branchRegex.matchEntire(relPath)?.let {
            return "${it.groupValues[1]}/${it.groupValues[2]}"
        }
        val trunkRegex = Regex("""^.*/(Base|BaseLine|Trunk|trunk|main|master)(/.*)?$""")
        trunkRegex.matchEntire(relPath)?.let {
            return it.groupValues[1]
        }
        return fallback
    }

    private fun urlExists(url: String, workDir: File?): Boolean {
        return try {
            fetchInfo(url, workDir, null)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun listDirectoryNames(url: String, workDir: File?): List<String> {
        return try {
            val svnExe = SvnLogSettings.getInstance().resolveSvnExecutable()
            val bytes = runCommandBytes(
                listOf(svnExe, "list", "--xml", "--non-interactive", SvnCodec.formatTargetWithPeg(url)),
                workDir,
                25,
                null
            )
            val doc = parseXml(bytes)
            val entries = doc.getElementsByTagName("entry")
            val names = ArrayList<String>(entries.length)
            for (i in 0 until entries.length) {
                val entry = entries.item(i) as? Element ?: continue
                if (!entry.getAttribute("kind").equals("dir", ignoreCase = true)) continue
                val name = entry.getElementsByTagName("name").item(0)?.textContent?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    names.add(name)
                }
            }
            names
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun buildEncodedSvnUrl(encodedBaseUrl: String, unencodedRelativePath: String): String {
        return SvnCodec.buildEncodedUrl(encodedBaseUrl, unencodedRelativePath)
    }

    internal fun parseLogXml(bytes: ByteArray): List<SvnCommit> {
        if (bytes.isEmpty()) return emptyList()
        val doc = parseXml(bytes)
        val entries = doc.getElementsByTagName("logentry")
        val list = ArrayList<SvnCommit>(entries.length)
        for (i in 0 until entries.length) {
            val entry = entries.item(i) as? Element ?: continue
            val rev = entry.getAttribute("revision").toLongOrNull() ?: continue
            val author = entry.getElementsByTagName("author").item(0)?.textContent?.trim().orEmpty()
                .ifEmpty { "(unknown)" }
            val dateStr = entry.getElementsByTagName("date").item(0)?.textContent?.trim().orEmpty()
            val ts = try {
                if (dateStr.isNotEmpty()) Instant.parse(dateStr).toEpochMilli() else 0L
            } catch (_: Exception) {
                0L
            }
            val msg = entry.getElementsByTagName("msg").item(0)?.textContent.orEmpty()

            val changedPaths = mutableListOf<SvnChangedPath>()
            val pathsNode = entry.getElementsByTagName("paths").item(0) as? Element
            if (pathsNode != null) {
                val pathNodes = pathsNode.getElementsByTagName("path")
                for (j in 0 until pathNodes.length) {
                    val pElem = pathNodes.item(j) as? Element ?: continue
                    val action = pElem.getAttribute("action").ifBlank { "M" }
                    val kind = pElem.getAttribute("kind").orEmpty()
                    val copyFromPath = pElem.getAttribute("copyfrom-path").takeIf { it.isNotBlank() }
                    val copyFromRev = pElem.getAttribute("copyfrom-rev").toLongOrNull()
                    val propMods = pElem.getAttribute("prop-mods").equals("true", ignoreCase = true)
                    val textMods = pElem.getAttribute("text-mods").equals("true", ignoreCase = true)
                    val pText = pElem.textContent?.trim().orEmpty()
                    if (pText.isNotEmpty()) {
                        changedPaths.add(
                            SvnChangedPath(
                                action = action,
                                path = pText,
                                kind = kind,
                                copyFromPath = copyFromPath,
                                copyFromRev = copyFromRev,
                                propMods = propMods,
                                textMods = textMods
                            )
                        )
                    }
                }
            }

            list.add(
                SvnCommit(
                    revision = rev,
                    author = author,
                    timestampMillis = ts,
                    message = msg,
                    changedPaths = changedPaths
                )
            )
        }
        return list
    }

    private fun parseXml(bytes: ByteArray): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isNamespaceAware = false
        }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    }

    private fun runCommandBytes(
        command: List<String>,
        workDir: File?,
        timeoutSeconds: Long,
        activeProcess: AtomicReference<Process?>?,
        indicator: ProgressIndicator? = null
    ): ByteArray {
        indicator?.checkCanceled()
        val pb = ProcessBuilder(command)
        if (workDir != null && workDir.isDirectory) {
            pb.directory(workDir)
        }
        pb.environment()["LC_ALL"] = "C.UTF-8"

        val process = pb.start()
        activeProcess?.set(process)
        try {
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()

            val outThread = Thread {
                runCatching { process.inputStream.use { it.copyTo(stdout) } }
            }.apply { isDaemon = true; start() }

            val errThread = Thread {
                runCatching { process.errorStream.use { it.copyTo(stderr) } }
            }.apply { isDaemon = true; start() }

            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            var finished = false
            while (System.nanoTime() < deadlineNanos) {
                if (indicator?.isCanceled == true) {
                    process.destroyForcibly()
                    throw ProcessCanceledException()
                }
                if (process.waitFor(120, TimeUnit.MILLISECONDS)) {
                    finished = true
                    break
                }
            }
            if (!finished) {
                process.destroyForcibly()
                throw IllegalStateException(message("cli.error.timeout", timeoutSeconds.toString(), command.joinToString(" ")))
            }
            outThread.join(5000)
            errThread.join(5000)

            val exitCode = process.exitValue()
            if (exitCode != 0) {
                if (indicator?.isCanceled == true) {
                    throw ProcessCanceledException()
                }
                val errText = SvnCodec.decodeBytes(stderr.toByteArray()).trim()
                throw IllegalStateException(
                    if (errText.isNotEmpty()) errText else message("cli.error.exit.code", exitCode.toString())
                )
            }
            return stdout.toByteArray()
        } finally {
            activeProcess?.compareAndSet(process, null)
            if (process.isAlive) {
                process.destroyForcibly()
            }
        }
    }

    /**
     * Natural numeric descending comparator so branch names like `B3368` sort above `B1052` and `B985`.
     */
    internal val NATURAL_DESC_COMPARATOR = Comparator<String> { a, b ->
        compareNatural(b, a)
    }

    internal fun compareNatural(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var za = ia
                while (za < a.length && a[za] == '0') za++
                var ea = za
                while (ea < a.length && a[ea].isDigit()) ea++

                var zb = ib
                while (zb < b.length && b[zb] == '0') zb++
                var eb = zb
                while (eb < b.length && b[eb].isDigit()) eb++

                val lenA = ea - za
                val lenB = eb - zb
                if (lenA != lenB) return lenA.compareTo(lenB)
                for (k in 0 until lenA) {
                    val d = a[za + k].compareTo(b[zb + k])
                    if (d != 0) return d
                }
                val rawLenDiff = (ea - ia).compareTo(eb - ib)
                if (rawLenDiff != 0) return rawLenDiff
                ia = ea
                ib = eb
            } else {
                val d = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (d != 0) return d
                ia++
                ib++
            }
        }
        return a.length.compareTo(b.length)
    }
}
