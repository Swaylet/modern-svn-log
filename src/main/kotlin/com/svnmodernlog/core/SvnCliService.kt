package com.svnmodernlog.core

import com.svnmodernlog.model.SvnBranchTarget
import com.svnmodernlog.model.SvnChangedPath
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.model.SvnWorkingCopy
import com.svnmodernlog.settings.SvnLogSettings
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory

object SvnCliService {

    private val fileContentCache: MutableMap<String, ByteArray> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ByteArray>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 80
        }
    )

    fun getVersion(svnExe: String = SvnLogSettings.getInstance().resolveSvnExecutable()): String {
        val output = runCommandBytes(listOf(svnExe, "--version", "--quiet"), null, 10, null)
        return String(output, StandardCharsets.UTF_8).trim()
    }

    fun enrichWorkingCopyInfo(wc: SvnWorkingCopy, activeProcess: AtomicReference<Process?>? = null): SvnWorkingCopy {
        val info = fetchInfo(wc.localPath, File(wc.localPath), activeProcess)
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
        activeProcess: AtomicReference<Process?>? = null
    ): SvnInfoResult {
        val svnExe = SvnLogSettings.getInstance().resolveSvnExecutable()
        val bytes = runCommandBytes(
            listOf(svnExe, "info", "--xml", "--non-interactive", target),
            workDir,
            20,
            activeProcess
        )
        val doc = parseXml(bytes)
        val entry = doc.getElementsByTagName("entry").item(0) as? Element
            ?: throw IllegalStateException("svn info 未返回有效 entry: $target")
        val rev = entry.getAttribute("revision").toLongOrNull() ?: -1L
        val url = entry.getElementsByTagName("url").item(0)?.textContent?.trim().orEmpty()
        val root = entry.getElementsByTagName("root").item(0)?.textContent?.trim().orEmpty()
        return SvnInfoResult(url = url, repoRoot = root, revision = rev)
    }

    fun fetchLog(
        targetUrlOrPath: String,
        revisionRange: String? = null,
        limit: Int? = null,
        workDir: File? = null,
        activeProcess: AtomicReference<Process?>? = null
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
        args.add(targetUrlOrPath)

        val bytes = runCommandBytes(args, workDir, 90, activeProcess)
        return parseLogXml(bytes)
    }

    /**
     * Runs `svn diff --summarize --xml -r olderRev:newerRev <targetUrl>` to compute the exact net
     * changed files between any two revisions.
     */
    fun fetchDiffSummarize(
        targetUrl: String,
        repoRoot: String,
        olderRev: Long,
        newerRev: Long,
        workDir: File? = null
    ): List<SvnChangedPath> {
        val svnExe = SvnLogSettings.getInstance().resolveSvnExecutable()
        val bytes = runCommandBytes(
            listOf(
                svnExe, "diff", "--summarize", "--xml", "--non-interactive",
                "-r", "$olderRev:$newerRev",
                targetUrl
            ),
            workDir,
            60,
            null
        )
        val doc = parseXml(bytes)
        val nodes = doc.getElementsByTagName("path")
        val cleanRoot = repoRoot.trimEnd('/')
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
            val decoded = try {
                java.net.URLDecoder.decode(fullOrRel, StandardCharsets.UTF_8)
            } catch (_: Exception) {
                fullOrRel
            }
            val repoRel = if (cleanRoot.isNotEmpty() && decoded.startsWith(cleanRoot)) {
                decoded.removePrefix(cleanRoot).ifEmpty { "/" }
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
        revision: Long,
        workDir: File? = null
    ): ByteArray {
        val cleanRoot = repoRoot.trimEnd('/')
        val cleanPath = if (repoRelativePath.startsWith("/")) repoRelativePath else "/$repoRelativePath"
        val cacheKey = "$cleanRoot$cleanPath@$revision"
        fileContentCache[cacheKey]?.let { return it }

        val fullUrl = buildEncodedSvnUrl(cleanRoot, cleanPath)
        val svnExe = SvnLogSettings.getInstance().resolveSvnExecutable()
        val bytes = runCommandBytes(
            listOf(svnExe, "cat", "--non-interactive", "-r", revision.toString(), "$fullUrl@$revision"),
            workDir,
            30,
            null
        )
        fileContentCache[cacheKey] = bytes
        return bytes
    }

    /**
     * Discovers sibling branches for the given working copy by recognizing standard SVN layouts
     * (trunk/branches/tags or BaseLine/Branch/Tags).
     */
    fun discoverSiblingBranches(
        wc: SvnWorkingCopy,
        workDir: File? = null
    ): List<SvnBranchTarget> {
        if (wc.url.isBlank() || wc.repoRoot.isBlank()) return emptyList()
        val results = mutableListOf<SvnBranchTarget>()
        val cleanUrl = wc.url.trimEnd('/')
        val cleanRoot = wc.repoRoot.trimEnd('/')
        val relPath = cleanUrl.removePrefix(cleanRoot)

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

        // Pattern 1: .../Branch/<branchName>/<module...> or .../branches/<branchName>/<module...>
        val branchRegex = Regex("""^(.*?)/(Branch|branches)/([^/]+)(/.*)?$""")
        val branchMatch = branchRegex.matchEntire(relPath)
        if (branchMatch != null) {
            val prefix = branchMatch.groupValues[1]
            val branchDir = branchMatch.groupValues[2]
            val currentBranch = branchMatch.groupValues[3]
            val moduleSuffix = branchMatch.groupValues[4]

            // Add BaseLine / trunk candidate if matching
            val trunkNames = if (branchDir == "Branch") listOf("BaseLine", "Trunk", "trunk") else listOf("trunk", "BaseLine")
            for (trunkName in trunkNames) {
                val candidateUrl = "$cleanRoot$prefix/$trunkName$moduleSuffix"
                if (urlExists(candidateUrl, workDir)) {
                    results.add(
                        SvnBranchTarget(
                            displayName = "$trunkName (基线)",
                            url = candidateUrl,
                            repoRoot = cleanRoot,
                            workingCopy = wc
                        )
                    )
                    break
                }
            }

            // List sibling branches
            val branchesContainerUrl = "$cleanRoot$prefix/$branchDir"
            val siblings = listDirectoryNames(branchesContainerUrl, workDir)
                .filter { it != currentBranch }
                .take(40)
            for (sibling in siblings) {
                val siblingUrl = "$cleanRoot$prefix/$branchDir/$sibling$moduleSuffix"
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

        // Pattern 2: .../BaseLine/... or .../trunk/...
        val trunkRegex = Regex("""^(.*?)/(BaseLine|Trunk|trunk)(/.*)?$""")
        val trunkMatch = trunkRegex.matchEntire(relPath)
        if (trunkMatch != null) {
            val prefix = trunkMatch.groupValues[1]
            val trunkDir = trunkMatch.groupValues[2]
            val moduleSuffix = trunkMatch.groupValues[3]
            val branchDirCandidates = if (trunkDir == "BaseLine") listOf("Branch", "branches") else listOf("branches", "Branch")
            for (branchDir in branchDirCandidates) {
                val containerUrl = "$cleanRoot$prefix/$branchDir"
                val siblings = listDirectoryNames(containerUrl, workDir)
                if (siblings.isNotEmpty()) {
                    for (sibling in siblings.take(40)) {
                        results.add(
                            SvnBranchTarget(
                                displayName = "$branchDir/$sibling",
                                url = "$containerUrl/$sibling$moduleSuffix",
                                repoRoot = cleanRoot,
                                workingCopy = wc
                            )
                        )
                    }
                    break
                }
            }
        }

        return results.distinctBy { it.url }
    }

    private fun extractBranchLabel(relPath: String, fallback: String): String {
        val branchRegex = Regex("""^.*/(Branch|branches)/([^/]+)(/.*)?$""")
        branchRegex.matchEntire(relPath)?.let {
            return "${it.groupValues[1]}/${it.groupValues[2]}"
        }
        val trunkRegex = Regex("""^.*/(BaseLine|Trunk|trunk)(/.*)?$""")
        trunkRegex.matchEntire(relPath)?.let {
            return "${it.groupValues[1]} (当前)"
        }
        return "当前 ($fallback)"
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
                listOf(svnExe, "list", "--non-interactive", url),
                workDir,
                10,
                null
            )
            String(bytes, StandardCharsets.UTF_8)
                .lineSequence()
                .map { it.trim() }
                .filter { it.endsWith("/") }
                .map { it.removeSuffix("/") }
                .filter { it.isNotBlank() }
                .toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun buildEncodedSvnUrl(repoRoot: String, repoRelativePath: String): String {
        val cleanRoot = repoRoot.trimEnd('/')
        val cleanPath = repoRelativePath.trimStart('/')
        if (cleanPath.isEmpty()) return cleanRoot
        val encodedSegments = cleanPath.split('/').joinToString("/") { segment ->
            try {
                // Keep already-ASCII safe characters unencoded while encoding spaces & CJK properly
                URI(null, null, "/$segment", null).rawPath.removePrefix("/")
            } catch (_: Exception) {
                URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20")
            }
        }
        return "$cleanRoot/$encodedSegments"
    }

    private fun parseLogXml(bytes: ByteArray): List<SvnCommit> {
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
                    val pText = pElem.textContent?.trim().orEmpty()
                    if (pText.isNotEmpty()) {
                        changedPaths.add(
                            SvnChangedPath(
                                action = action,
                                path = pText,
                                kind = kind,
                                copyFromPath = copyFromPath,
                                copyFromRev = copyFromRev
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
        activeProcess: AtomicReference<Process?>?
    ): ByteArray {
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
                process.inputStream.use { it.copyTo(stdout) }
            }.apply { isDaemon = true; start() }

            val errThread = Thread {
                process.errorStream.use { it.copyTo(stderr) }
            }.apply { isDaemon = true; start() }

            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                throw IllegalStateException("SVN 命令执行超时 (${timeoutSeconds}s): ${command.joinToString(" ")}")
            }
            outThread.join(5000)
            errThread.join(5000)

            val exitCode = process.exitValue()
            if (exitCode != 0) {
                val errText = String(stderr.toByteArray(), StandardCharsets.UTF_8).trim()
                    .ifEmpty { String(stderr.toByteArray()).trim() }
                throw IllegalStateException(
                    if (errText.isNotEmpty()) errText else "SVN 命令退出码 $exitCode"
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
}
