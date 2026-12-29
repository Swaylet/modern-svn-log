package com.svnmodernlog.core

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.chains.DiffRequestProducer
import com.intellij.diff.chains.DiffRequestProducerException
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.contents.DiffContent
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.UserDataHolder
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.LightVirtualFile
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.SvnChangedPath
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.model.SvnWorkingCopy
import com.svnmodernlog.util.SvnCodec
import java.io.File

object SvnDiffHelper {

    fun showSingleFileDiff(
        project: Project,
        commit: SvnCommit,
        changedPath: SvnChangedPath,
        repoRoot: String,
        workingCopy: SvnWorkingCopy?
    ) {
        if (changedPath.kind == "dir") {
            Messages.showInfoMessage(message("diff.dir.notice", changedPath.action, changedPath.path), message("plugin.title"))
            return
        }
        val workDir = workingCopy?.localPath?.let { File(it) }
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            message("diff.loading.single", changedPath.fileName, commit.revision.toString()),
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val request = buildSingleDiffRequest(project, commit, changedPath, repoRoot, workDir, indicator)
                    indicator.checkCanceled()
                    ApplicationManager.getApplication().invokeLater {
                        DiffManager.getInstance().showDiff(project, request)
                    }
                } catch (pce: ProcessCanceledException) {
                    throw pce
                } catch (ex: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(message("diff.error.single", ex.message ?: ""), message("plugin.title"))
                    }
                }
            }
        })
    }

    fun showCommitAllFilesDiff(
        project: Project,
        commit: SvnCommit,
        repoRoot: String,
        workingCopy: SvnWorkingCopy?,
        initialSelectedPath: SvnChangedPath? = null
    ) {
        val filePaths = commit.changedPaths.filter { it.kind != "dir" }
        if (filePaths.isEmpty()) {
            Messages.showInfoMessage(message("diff.no.files", commit.revision.toString()), message("plugin.title"))
            return
        }
        val workDir = workingCopy?.localPath?.let { File(it) }
        val producers = filePaths.map { cp ->
            object : DiffRequestProducer {
                override fun getName(): String = "${cp.fileName} (${cp.action}) — r${commit.revision}"

                override fun process(context: UserDataHolder, indicator: ProgressIndicator): DiffRequest {
                    try {
                        return buildSingleDiffRequest(project, commit, cp, repoRoot, workDir, indicator)
                    } catch (pce: ProcessCanceledException) {
                        throw pce
                    } catch (ex: Exception) {
                        throw DiffRequestProducerException(ex.message ?: ex.javaClass.simpleName, ex)
                    }
                }
            }
        }
        val initialIdx = if (initialSelectedPath != null) {
            filePaths.indexOfFirst { it.path == initialSelectedPath.path }.coerceAtLeast(0)
        } else 0
        val chain = SimpleDiffRequestChain.fromProducers(producers, initialIdx)
        DiffManager.getInstance().showDiff(project, chain, DiffDialogHints.DEFAULT)
    }

    fun showCompareTwoRevisions(
        project: Project,
        commitA: SvnCommit,
        commitB: SvnCommit,
        targetUrl: String,
        repoRoot: String,
        workingCopy: SvnWorkingCopy?
    ) {
        val older = if (commitA.revision <= commitB.revision) commitA else commitB
        val newer = if (commitA.revision <= commitB.revision) commitB else commitA
        if (older.revision == newer.revision) {
            Messages.showInfoMessage(message("diff.compare.same.rev"), message("plugin.title"))
            return
        }
        val workDir = workingCopy?.localPath?.let { File(it) }
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            message("diff.compare.calculating", older.revision.toString(), newer.revision.toString()),
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    var effectivePegRev: Long? = newer.revision
                    val changes = try {
                        SvnCliService.fetchDiffSummarize(
                            targetUrl = targetUrl,
                            repoRoot = repoRoot,
                            olderRev = older.revision,
                            newerRev = newer.revision,
                            pegRevision = newer.revision,
                            workDir = workDir,
                            indicator = indicator
                        )
                    } catch (ex: Exception) {
                        if (ex is ProcessCanceledException || !SvnCodec.isSvnPathNotFound(ex)) throw ex
                        // Fallback to @HEAD only when targetUrl did not exist yet at newer.revision (e.g. both revisions pre-date branch creation)
                        effectivePegRev = null
                        SvnCliService.fetchDiffSummarize(
                            targetUrl = targetUrl,
                            repoRoot = repoRoot,
                            olderRev = older.revision,
                            newerRev = newer.revision,
                            pegRevision = null,
                            workDir = workDir,
                            indicator = indicator
                        )
                    }.filter { it.kind != "dir" }

                    if (changes.isEmpty()) {
                        ApplicationManager.getApplication().invokeLater {
                            Messages.showInfoMessage(
                                message("diff.compare.no.diff", older.revision.toString(), newer.revision.toString()),
                                message("plugin.title")
                            )
                        }
                        return
                    }

                    val cleanRootDecoded = SvnCodec.decodePercent(repoRoot.trimEnd('/'))
                    val targetDecodedPrefix = SvnCodec.decodePercent(targetUrl.trimEnd('/'))
                        .removePrefix(cleanRootDecoded)
                        .trimEnd('/')
                    // Resolve the exact repository path of targetUrl at BOTH older.revision and newer.revision
                    // using the same peg revision that succeeded above (propagating ProcessCanceledException cleanly!)
                    val newerTargetPrefix: String = try {
                        val newInfo = SvnCliService.fetchInfo(
                            target = targetUrl,
                            workDir = workDir,
                            operativeRevision = newer.revision,
                            pegRevision = effectivePegRev,
                            indicator = indicator
                        )
                        SvnCodec.decodePercent(newInfo.url.trimEnd('/'))
                            .removePrefix(cleanRootDecoded)
                            .trimEnd('/')
                    } catch (pce: ProcessCanceledException) {
                        throw pce
                    } catch (_: Exception) {
                        targetDecodedPrefix
                    }

                    val olderTargetPrefix: String? = try {
                        val oldInfo = SvnCliService.fetchInfo(
                            target = targetUrl,
                            workDir = workDir,
                            operativeRevision = older.revision,
                            pegRevision = effectivePegRev,
                            indicator = indicator
                        )
                        SvnCodec.decodePercent(oldInfo.url.trimEnd('/'))
                            .removePrefix(cleanRootDecoded)
                            .trimEnd('/')
                    } catch (pce: ProcessCanceledException) {
                        throw pce
                    } catch (_: Exception) {
                        null
                    }
                    indicator.checkCanceled()

                    val producers = changes.map { cp ->
                        object : DiffRequestProducer {
                            override fun getName(): String =
                                "${cp.fileName} (${cp.action}) — r${older.revision} \u2194 r${newer.revision}"

                            override fun process(context: UserDataHolder, ind: ProgressIndicator): DiffRequest {
                                try {
                                    return buildRangeDiffRequest(
                                        project = project,
                                        older = older,
                                        newer = newer,
                                        changedPath = cp,
                                        repoRoot = repoRoot,
                                        effectivePegRevision = effectivePegRev,
                                        targetDecodedPrefix = targetDecodedPrefix,
                                        newerTargetPrefix = newerTargetPrefix,
                                        olderTargetPrefix = olderTargetPrefix,
                                        workDir = workDir,
                                        indicator = ind
                                    )
                                } catch (pce: ProcessCanceledException) {
                                    throw pce
                                } catch (ex: Exception) {
                                    throw DiffRequestProducerException(ex.message ?: ex.javaClass.simpleName, ex)
                                }
                            }
                        }
                    }
                    val chain = SimpleDiffRequestChain.fromProducers(producers)
                    ApplicationManager.getApplication().invokeLater {
                        DiffManager.getInstance().showDiff(project, chain, DiffDialogHints.DEFAULT)
                    }
                } catch (pce: ProcessCanceledException) {
                    throw pce
                } catch (ex: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(
                            message("diff.compare.error", older.revision.toString(), newer.revision.toString(), ex.message ?: ""),
                            message("plugin.title")
                        )
                    }
                }
            }
        })
    }

    fun compareWithLocalFile(
        project: Project,
        commit: SvnCommit,
        changedPath: SvnChangedPath,
        repoRoot: String,
        workingCopy: SvnWorkingCopy?,
        activeBranchUrl: String = ""
    ) {
        val localFile = resolveLocalFile(changedPath, workingCopy, activeBranchUrl)
        if (localFile == null || !localFile.isFile) {
            Messages.showWarningDialog(message("diff.local.not.found", changedPath.path), message("plugin.title"))
            return
        }
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(localFile)
        if (vf == null) {
            Messages.showWarningDialog(message("diff.local.cannot.open", localFile.absolutePath), message("plugin.title"))
            return
        }
        val workDir = workingCopy?.localPath?.let { File(it) }
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            message("diff.comparing.local", commit.revision.toString(), changedPath.fileName),
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val factory = DiffContentFactory.getInstance()
                    val fileType = FileTypeManager.getInstance().getFileTypeByFileName(changedPath.fileName)
                    val leftContent = if (changedPath.action == "D") {
                        factory.createEmpty()
                    } else {
                        val remoteBytes = SvnCliService.fetchFileContent(
                            repoRoot = repoRoot,
                            repoRelativePath = changedPath.path,
                            operativeRevision = commit.revision,
                            pegRevision = commit.revision,
                            workDir = workDir,
                            indicator = indicator
                        )
                        createContent(project, factory, remoteBytes, fileType)
                    }
                    indicator.checkCanceled()
                    val rightContent = factory.create(project, vf)
                    val request = SimpleDiffRequest(
                        message("diff.local.title", changedPath.fileName, commit.revision.toString()),
                        leftContent,
                        rightContent,
                        "r${commit.revision} (${commit.author})",
                        message("diff.local.label", localFile.name)
                    )
                    ApplicationManager.getApplication().invokeLater {
                        DiffManager.getInstance().showDiff(project, request)
                    }
                } catch (pce: ProcessCanceledException) {
                    throw pce
                } catch (ex: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(message("diff.error.local", ex.message ?: ""), message("plugin.title"))
                    }
                }
            }
        })
    }

    fun openFileAtRevision(
        project: Project,
        commit: SvnCommit,
        changedPath: SvnChangedPath,
        repoRoot: String,
        workingCopy: SvnWorkingCopy?
    ) {
        if (changedPath.action == "D" || changedPath.kind == "dir") return
        val workDir = workingCopy?.localPath?.let { File(it) }
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            message("diff.opening.rev", changedPath.fileName, commit.revision.toString()),
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val bytes = SvnCliService.fetchFileContent(
                        repoRoot = repoRoot,
                        repoRelativePath = changedPath.path,
                        operativeRevision = commit.revision,
                        pegRevision = commit.revision,
                        workDir = workDir,
                        indicator = indicator
                    )
                    indicator.checkCanceled()
                    val fileType = FileTypeManager.getInstance().getFileTypeByFileName(changedPath.fileName)
                    val text = SvnCodec.decodeBytes(bytes, stripBom = true)
                    val lightFile = LightVirtualFile("${changedPath.fileName} (r${commit.revision})", fileType, text).apply {
                        isWritable = false
                    }
                    ApplicationManager.getApplication().invokeLater {
                        OpenFileDescriptor(project, lightFile).navigate(true)
                    }
                } catch (pce: ProcessCanceledException) {
                    throw pce
                } catch (ex: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(message("diff.error.open.rev", ex.message ?: ""), message("plugin.title"))
                    }
                }
            }
        })
    }

    fun resolveLocalFile(
        changedPath: SvnChangedPath,
        workingCopy: SvnWorkingCopy?,
        activeBranchUrl: String = ""
    ): File? {
        if (workingCopy == null) return null
        val wcRoot = File(workingCopy.localPath)

        // 1. Direct match against current working copy's decoded repo prefix
        val wcPrefix = workingCopy.repoRelativePrefix.trimEnd('/')
        if (wcPrefix.isNotBlank()) {
            val rel = when {
                changedPath.path == wcPrefix -> ""
                changedPath.path.startsWith("$wcPrefix/") -> changedPath.path.removePrefix("$wcPrefix/")
                else -> null
            }
            if (rel != null) {
                val candidate = File(wcRoot, rel)
                if (candidate.exists()) return candidate
            }
        }

        // 2. Cross-branch match: strip the currently viewed branch/target URL's decoded repo prefix
        val cleanRepoRoot = SvnCodec.decodePercent(workingCopy.repoRoot.trimEnd('/'))
        val cleanActiveUrl = SvnCodec.decodePercent(activeBranchUrl.trimEnd('/'))
        if (cleanRepoRoot.isNotBlank() && cleanActiveUrl.startsWith(cleanRepoRoot)) {
            val branchPrefix = cleanActiveUrl.removePrefix(cleanRepoRoot).trimEnd('/')
            if (branchPrefix.isNotBlank() && changedPath.path.startsWith("$branchPrefix/")) {
                val rel = changedPath.path.removePrefix("$branchPrefix/")
                val candidate = File(wcRoot, rel)
                if (candidate.exists()) return candidate
            }
        }

        // 3. Universal sibling-module fallback (e.g., pre-branch commit on /trunk/<mod>/... or /Base/<mod>/...)
        val moduleName = wcPrefix.substringAfterLast('/').ifBlank { wcRoot.name }
        if (moduleName.isNotBlank()) {
            val marker = "/$moduleName/"
            val idx = changedPath.path.indexOf(marker)
            if (idx >= 0) {
                val rel = changedPath.path.substring(idx + marker.length)
                val candidate = File(wcRoot, rel)
                if (candidate.exists()) return candidate
            }
        }

        return null
    }

    private fun fetchOptionalFileContent(
        repoRoot: String,
        repoRelativePath: String,
        operativeRevision: Long,
        pegRevision: Long = operativeRevision,
        workDir: File?,
        indicator: ProgressIndicator?
    ): ByteArray? {
        return try {
            SvnCliService.fetchFileContent(
                repoRoot = repoRoot,
                repoRelativePath = repoRelativePath,
                operativeRevision = operativeRevision,
                pegRevision = pegRevision,
                workDir = workDir,
                indicator = indicator
            )
        } catch (pce: ProcessCanceledException) {
            throw pce
        } catch (ex: Exception) {
            if (SvnCodec.isSvnPathNotFound(ex)) null else throw ex
        }
    }

    internal fun extractRelativeSubPath(path: String, prefixes: List<String?>): String? {
        for (p in prefixes) {
            val clean = p?.trimEnd('/') ?: continue
            if (clean.isEmpty()) continue
            // Single-file target: path equals prefix directly -> empty relative sub-path
            if (path == clean) return ""
            if (path.startsWith("$clean/")) {
                return path.removePrefix("$clean/")
            }
        }
        return null
    }

    internal fun resolveVersionedPath(
        rawPath: String,
        relSubPath: String?,
        versionPrefix: String?
    ): String {
        if (relSubPath == null || versionPrefix.isNullOrBlank()) return rawPath
        val cleanPrefix = versionPrefix.trimEnd('/')
        return if (relSubPath.isEmpty()) cleanPrefix else "$cleanPrefix/$relSubPath"
    }

    private fun buildRangeDiffRequest(
        project: Project,
        older: SvnCommit,
        newer: SvnCommit,
        changedPath: SvnChangedPath,
        repoRoot: String,
        effectivePegRevision: Long?,
        targetDecodedPrefix: String,
        newerTargetPrefix: String,
        olderTargetPrefix: String?,
        workDir: File?,
        indicator: ProgressIndicator?
    ): SimpleDiffRequest {
        val factory = DiffContentFactory.getInstance()
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(changedPath.fileName)
        val relSubPath = extractRelativeSubPath(
            changedPath.path,
            listOf(targetDecodedPrefix, newerTargetPrefix, olderTargetPrefix)
        )
        val resolvedOlderPath = resolveVersionedPath(changedPath.path, relSubPath, olderTargetPrefix)
        val resolvedNewerPath = resolveVersionedPath(changedPath.path, relSubPath, newerTargetPrefix)

        var oldBytes: ByteArray? = null
        val leftContent: DiffContent = if (changedPath.action == "A") {
            factory.createEmpty()
        } else {
            oldBytes = fetchOptionalFileContent(repoRoot, resolvedOlderPath, older.revision, older.revision, workDir, indicator)
                ?: (if (effectivePegRevision != null) {
                    fetchOptionalFileContent(repoRoot, resolvedNewerPath, older.revision, effectivePegRevision, workDir, indicator)
                } else null)
                ?: fetchOptionalFileContent(repoRoot, changedPath.path, older.revision, older.revision, workDir, indicator)
            if (oldBytes != null) createContent(project, factory, oldBytes, fileType) else factory.createEmpty()
        }

        var newBytes: ByteArray? = null
        val rightContent: DiffContent = if (changedPath.action == "D") {
            factory.createEmpty()
        } else {
            newBytes = fetchOptionalFileContent(repoRoot, resolvedNewerPath, newer.revision, newer.revision, workDir, indicator)
                ?: fetchOptionalFileContent(repoRoot, changedPath.path, newer.revision, newer.revision, workDir, indicator)
            if (newBytes != null) createContent(project, factory, newBytes, fileType) else factory.createEmpty()
        }

        val expectedOldMissing = (changedPath.action != "A" && oldBytes == null)
        val expectedNewMissing = (changedPath.action != "D" && newBytes == null)
        if (expectedOldMissing || expectedNewMissing) {
            throw IllegalStateException(
                message(
                    "diff.compare.missing.content",
                    older.revision.toString(),
                    newer.revision.toString(),
                    changedPath.path
                )
            )
        }

        return SimpleDiffRequest(
            "${changedPath.path}  —  r${older.revision} \u2194 r${newer.revision}",
            leftContent,
            rightContent,
            "${changedPath.fileName} (r${older.revision} \u00b7 ${older.author})",
            "${changedPath.fileName} (r${newer.revision} \u00b7 ${newer.author})"
        )
    }

    private fun buildSingleDiffRequest(
        project: Project,
        commit: SvnCommit,
        changedPath: SvnChangedPath,
        repoRoot: String,
        workDir: File?,
        indicator: ProgressIndicator?
    ): SimpleDiffRequest {
        val factory = DiffContentFactory.getInstance()
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(changedPath.fileName)

        val leftTitle: String
        val rightTitle: String
        val leftContent: DiffContent
        val rightContent: DiffContent

        when (changedPath.action) {
            "A" -> {
                if (!changedPath.copyFromPath.isNullOrBlank() && changedPath.copyFromRev != null) {
                    leftTitle = "${changedPath.copyFromPath} (r${changedPath.copyFromRev})"
                    val oldBytes = fetchOptionalFileContent(
                        repoRoot, changedPath.copyFromPath, changedPath.copyFromRev, changedPath.copyFromRev, workDir, indicator
                    )
                    leftContent = if (oldBytes != null) createContent(project, factory, oldBytes, fileType) else factory.createEmpty()
                } else {
                    leftTitle = message("diff.empty.added")
                    leftContent = factory.createEmpty()
                }
                rightTitle = "${changedPath.fileName} (r${commit.revision} \u00b7 ${commit.author})"
                val newBytes = SvnCliService.fetchFileContent(
                    repoRoot, changedPath.path, commit.revision, commit.revision, workDir, indicator = indicator
                )
                rightContent = createContent(project, factory, newBytes, fileType)
            }

            "D" -> {
                val prevRev = (commit.revision - 1).coerceAtLeast(1)
                leftTitle = "${changedPath.fileName} (r$prevRev)"
                var oldBytes = fetchOptionalFileContent(repoRoot, changedPath.path, prevRev, prevRev, workDir, indicator)
                if (oldBytes == null) {
                    // Handle file deleted inside a directory that was copied in the same commit
                    val copiedParent = commit.changedPaths.firstOrNull { p ->
                        !p.copyFromPath.isNullOrBlank() && p.copyFromRev != null &&
                            changedPath.path.startsWith("${p.path.trimEnd('/')}/")
                    }
                    if (copiedParent != null) {
                        val subRel = changedPath.path.removePrefix("${copiedParent.path.trimEnd('/')}/")
                        val originPath = "${copiedParent.copyFromPath!!.trimEnd('/')}/$subRel"
                        oldBytes = fetchOptionalFileContent(
                            repoRoot, originPath, copiedParent.copyFromRev!!, copiedParent.copyFromRev, workDir, indicator
                        )
                    }
                }
                leftContent = if (oldBytes != null) createContent(project, factory, oldBytes, fileType) else factory.createEmpty()
                rightTitle = message("diff.empty.deleted", commit.revision.toString())
                rightContent = factory.createEmpty()
            }

            "R" -> {
                val prevRev = (commit.revision - 1).coerceAtLeast(1)
                leftTitle = "${changedPath.fileName} (r$prevRev)"
                var oldBytes = fetchOptionalFileContent(repoRoot, changedPath.path, prevRev, prevRev, workDir, indicator)
                if (oldBytes == null && !changedPath.copyFromPath.isNullOrBlank() && changedPath.copyFromRev != null) {
                    oldBytes = fetchOptionalFileContent(
                        repoRoot, changedPath.copyFromPath, changedPath.copyFromRev, changedPath.copyFromRev, workDir, indicator
                    )
                }
                leftContent = if (oldBytes != null) createContent(project, factory, oldBytes, fileType) else factory.createEmpty()
                rightTitle = "${changedPath.fileName} (r${commit.revision} \u00b7 ${commit.author})"
                val newBytes = SvnCliService.fetchFileContent(
                    repoRoot, changedPath.path, commit.revision, commit.revision, workDir, indicator = indicator
                )
                rightContent = createContent(project, factory, newBytes, fileType)
            }

            else -> {
                // "M": Peg at commit.revision first so SVN follows any parent directory copy back to prevRev
                val prevRev = (commit.revision - 1).coerceAtLeast(1)
                leftTitle = "${changedPath.fileName} (r$prevRev)"
                val oldBytes = fetchOptionalFileContent(repoRoot, changedPath.path, prevRev, commit.revision, workDir, indicator)
                    ?: fetchOptionalFileContent(repoRoot, changedPath.path, prevRev, prevRev, workDir, indicator)
                leftContent = if (oldBytes != null) {
                    createContent(project, factory, oldBytes, fileType)
                } else {
                    factory.createEmpty()
                }
                rightTitle = "${changedPath.fileName} (r${commit.revision} \u00b7 ${commit.author})"
                val newBytes = SvnCliService.fetchFileContent(
                    repoRoot, changedPath.path, commit.revision, commit.revision, workDir, indicator = indicator
                )
                rightContent = createContent(project, factory, newBytes, fileType)
            }
        }

        return SimpleDiffRequest(
            "${changedPath.path}  —  r${commit.revision} (${commit.firstLineMessage.take(60)})",
            leftContent,
            rightContent,
            leftTitle,
            rightTitle
        )
    }

    private fun createContent(
        project: Project,
        factory: DiffContentFactory,
        bytes: ByteArray,
        fileType: FileType
    ): DiffContent {
        return if (fileType.isBinary) {
            factory.createFromBytes(project, bytes, fileType, "svn-file")
        } else {
            factory.create(project, SvnCodec.decodeBytes(bytes, stripBom = true), fileType)
        }
    }
}
