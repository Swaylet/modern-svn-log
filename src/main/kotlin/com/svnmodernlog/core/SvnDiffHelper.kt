package com.svnmodernlog.core

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffDialogHints
import com.intellij.diff.DiffManager
import com.intellij.diff.chains.DiffRequestProducer
import com.intellij.diff.chains.SimpleDiffRequestChain
import com.intellij.diff.contents.DiffContent
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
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
import java.io.File
import java.nio.charset.StandardCharsets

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
            message("diff.loading.single", changedPath.fileName, commit.revision),
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val request = buildSingleDiffRequest(project, commit, changedPath, repoRoot, workDir)
                    ApplicationManager.getApplication().invokeLater {
                        DiffManager.getInstance().showDiff(project, request)
                    }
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
            Messages.showInfoMessage(message("diff.no.files", commit.revision), message("plugin.title"))
            return
        }
        val workDir = workingCopy?.localPath?.let { File(it) }
        val producers = filePaths.map { cp ->
            object : DiffRequestProducer {
                override fun getName(): String = "${cp.fileName} (${cp.action}) — r${commit.revision}"

                override fun process(context: UserDataHolder, indicator: ProgressIndicator): DiffRequest {
                    return buildSingleDiffRequest(project, commit, cp, repoRoot, workDir)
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
            message("diff.compare.calculating", older.revision, newer.revision),
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val changes = SvnCliService.fetchDiffSummarize(
                        targetUrl = targetUrl,
                        repoRoot = repoRoot,
                        olderRev = older.revision,
                        newerRev = newer.revision,
                        workDir = workDir
                    ).filter { it.kind != "dir" }

                    if (changes.isEmpty()) {
                        ApplicationManager.getApplication().invokeLater {
                            Messages.showInfoMessage(
                                message("diff.compare.no.diff", older.revision, newer.revision),
                                message("plugin.title")
                            )
                        }
                        return
                    }

                    val producers = changes.map { cp ->
                        object : DiffRequestProducer {
                            override fun getName(): String =
                                "${cp.fileName} (${cp.action}) — r${older.revision} \u2194 r${newer.revision}"

                            override fun process(context: UserDataHolder, ind: ProgressIndicator): DiffRequest {
                                return buildRangeDiffRequest(project, older, newer, cp, repoRoot, workDir)
                            }
                        }
                    }
                    val chain = SimpleDiffRequestChain.fromProducers(producers)
                    ApplicationManager.getApplication().invokeLater {
                        DiffManager.getInstance().showDiff(project, chain, DiffDialogHints.DEFAULT)
                    }
                } catch (ex: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(
                            message("diff.compare.error", older.revision, newer.revision, ex.message ?: ""),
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
        workingCopy: SvnWorkingCopy?
    ) {
        val localFile = resolveLocalFile(changedPath, workingCopy)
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
            message("diff.comparing.local", commit.revision, changedPath.fileName),
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val factory = DiffContentFactory.getInstance()
                    val fileType = FileTypeManager.getInstance().getFileTypeByFileName(changedPath.fileName)
                    val remoteBytes = if (changedPath.action == "D") {
                        ByteArray(0)
                    } else {
                        SvnCliService.fetchFileContent(repoRoot, changedPath.path, commit.revision, workDir)
                    }
                    val leftContent = if (changedPath.action == "D") {
                        factory.createEmpty()
                    } else {
                        createContent(project, factory, remoteBytes, fileType)
                    }
                    val rightContent = factory.create(project, vf)
                    val request = SimpleDiffRequest(
                        message("diff.local.title", changedPath.fileName, commit.revision),
                        leftContent,
                        rightContent,
                        "r${commit.revision} (${commit.author})",
                        message("diff.local.label", localFile.name)
                    )
                    ApplicationManager.getApplication().invokeLater {
                        DiffManager.getInstance().showDiff(project, request)
                    }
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
            message("diff.opening.rev", changedPath.fileName, commit.revision),
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val bytes = SvnCliService.fetchFileContent(repoRoot, changedPath.path, commit.revision, workDir)
                    val fileType = FileTypeManager.getInstance().getFileTypeByFileName(changedPath.fileName)
                    val text = decodeText(bytes)
                    val lightFile = LightVirtualFile("${changedPath.fileName} (r${commit.revision})", fileType, text).apply {
                        isWritable = false
                    }
                    ApplicationManager.getApplication().invokeLater {
                        OpenFileDescriptor(project, lightFile).navigate(true)
                    }
                } catch (ex: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(message("diff.error.open.rev", ex.message ?: ""), message("plugin.title"))
                    }
                }
            }
        })
    }

    fun resolveLocalFile(changedPath: SvnChangedPath, workingCopy: SvnWorkingCopy?): File? {
        if (workingCopy == null) return null
        val prefix = workingCopy.repoRelativePrefix.trimEnd('/')
        if (prefix.isBlank()) return null
        val rel = when {
            changedPath.path == prefix -> ""
            changedPath.path.startsWith("$prefix/") -> changedPath.path.removePrefix("$prefix/")
            else -> return null
        }
        return File(workingCopy.localPath, rel)
    }

    private fun buildRangeDiffRequest(
        project: Project,
        older: SvnCommit,
        newer: SvnCommit,
        changedPath: SvnChangedPath,
        repoRoot: String,
        workDir: File?
    ): SimpleDiffRequest {
        val factory = DiffContentFactory.getInstance()
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(changedPath.fileName)

        val leftContent: DiffContent = if (changedPath.action == "A") {
            factory.createEmpty()
        } else {
            val oldBytes = runCatching {
                SvnCliService.fetchFileContent(repoRoot, changedPath.path, older.revision, workDir)
            }.getOrNull()
            if (oldBytes != null) createContent(project, factory, oldBytes, fileType) else factory.createEmpty()
        }

        val rightContent: DiffContent = if (changedPath.action == "D") {
            factory.createEmpty()
        } else {
            val newBytes = runCatching {
                SvnCliService.fetchFileContent(repoRoot, changedPath.path, newer.revision, workDir)
            }.getOrNull()
            if (newBytes != null) createContent(project, factory, newBytes, fileType) else factory.createEmpty()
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
        workDir: File?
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
                    val oldBytes = runCatching {
                        SvnCliService.fetchFileContent(repoRoot, changedPath.copyFromPath, changedPath.copyFromRev, workDir)
                    }.getOrDefault(ByteArray(0))
                    leftContent = createContent(project, factory, oldBytes, fileType)
                } else {
                    leftTitle = message("diff.empty.added")
                    leftContent = factory.createEmpty()
                }
                rightTitle = "${changedPath.fileName} (r${commit.revision} \u00b7 ${commit.author})"
                val newBytes = SvnCliService.fetchFileContent(repoRoot, changedPath.path, commit.revision, workDir)
                rightContent = createContent(project, factory, newBytes, fileType)
            }

            "D" -> {
                val prevRev = (commit.revision - 1).coerceAtLeast(1)
                leftTitle = "${changedPath.fileName} (r$prevRev)"
                val oldBytes = SvnCliService.fetchFileContent(repoRoot, changedPath.path, prevRev, workDir)
                leftContent = createContent(project, factory, oldBytes, fileType)
                rightTitle = message("diff.empty.deleted", commit.revision)
                rightContent = factory.createEmpty()
            }

            else -> {
                val prevRev = (commit.revision - 1).coerceAtLeast(1)
                leftTitle = "${changedPath.fileName} (r$prevRev)"
                val oldBytes = runCatching {
                    SvnCliService.fetchFileContent(repoRoot, changedPath.path, prevRev, workDir)
                }.getOrNull()
                leftContent = if (oldBytes != null) {
                    createContent(project, factory, oldBytes, fileType)
                } else {
                    factory.createEmpty()
                }
                rightTitle = "${changedPath.fileName} (r${commit.revision} \u00b7 ${commit.author})"
                val newBytes = SvnCliService.fetchFileContent(repoRoot, changedPath.path, commit.revision, workDir)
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
        fileType: com.intellij.openapi.fileTypes.FileType
    ): DiffContent {
        return if (fileType.isBinary) {
            factory.createFromBytes(project, bytes, fileType, "svn-file")
        } else {
            factory.create(project, decodeText(bytes), fileType)
        }
    }

    private fun decodeText(bytes: ByteArray): String {
        val utf8 = String(bytes, StandardCharsets.UTF_8)
        return if (utf8.contains('\uFFFD')) {
            try {
                String(bytes, java.nio.charset.Charset.forName("GBK"))
            } catch (_: Exception) {
                utf8
            }
        } else {
            utf8
        }
    }
}
