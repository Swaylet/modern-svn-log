package com.svnmodernlog.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.svnmodernlog.core.SvnCliService
import com.svnmodernlog.core.SvnDiffHelper
import com.svnmodernlog.core.SvnLogCache
import com.svnmodernlog.core.SvnWorkingCopyDetector
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.SvnBranchTarget
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.model.SvnLogFilter
import com.svnmodernlog.model.SvnWorkingCopy
import com.svnmodernlog.settings.SvnLogSettings
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.*

class SvnLogTabPanel(
    private val project: Project,
    private val initialWorkingCopy: SvnWorkingCopy?,
    private val initialPathFilter: String,
    private val preciseInitialSubPath: Boolean = false,
    private val onTitleChanged: (String) -> Unit,
    private val onRequestNewTab: (SvnWorkingCopy?, String, Boolean) -> Unit
) : JPanel(BorderLayout()), Disposable {

    private val disposed = AtomicBoolean(false)
    private val activeProcess = AtomicReference<Process?>(null)
    private val isFetching = AtomicBoolean(false)

    private var workingCopies: List<SvnWorkingCopy> = emptyList()
    private var activeWorkingCopy: SvnWorkingCopy? = initialWorkingCopy
    private var activeBranch: SvnBranchTarget? = null
    private var scopedSubPath: String = if (preciseInitialSubPath) initialPathFilter.trim().trim('/') else ""

    private var allCommits: List<SvnCommit> = emptyList()
    private var reachedBeginning: Boolean = false
    private var newestFirst: Boolean = SvnLogSettings.getInstance().state.newestFirst
    private var showDetailsPane: Boolean = SvnLogSettings.getInstance().state.showDetailsPane

    private val filterBar: SvnFilterBar
    private val commitTable: SvnCommitTable
    private val detailsPanel: SvnCommitDetailsPanel
    private val splitter: OnePixelSplitter

    private val progressBar = JProgressBar().apply {
        isIndeterminate = true
        isVisible = false
        preferredSize = Dimension(0, JBUI.scale(3))
    }

    private val statusLabel = JBLabel(message("status.scanning")).apply {
        font = JBFont.small()
        foreground = JBColor.GRAY
    }
    private val loadMoreFooterBtn = JButton(message("status.btn.load.more", SvnLogSettings.getInstance().state.loadMoreBatchSize)).apply {
        font = JBFont.small()
        isFocusable = false
        isVisible = false
        addActionListener { loadOlderCommits() }
    }
    private val errorBanner = JBLabel().apply {
        isOpaque = true
        background = JBColor(Color(0xFDECEC), Color(0x4A2528))
        foreground = JBColor(Color(0xB71C1C), Color(0xFF9E9E))
        border = JBUI.Borders.empty(6, 10)
        isVisible = false
    }

    private val statusResetTimer = Timer(3000) {
        updateStatusFooter(commitTable.rowCount)
    }.apply { isRepeats = false }

    init {
        detailsPanel = SvnCommitDetailsPanel(
            project = project,
            onFilterByPath = { pathFilter ->
                val current = filterBar.getFilter()
                filterBar.setFilter(current.copy(pathFilter = pathFilter), notify = true)
            },
            onOpenPreciseFileHistory = { relSubPath ->
                val wc = activeWorkingCopy ?: return@SvnCommitDetailsPanel
                onRequestNewTab(wc, relSubPath, true)
            },
            onCompareTwoCommits = { c1, c2 ->
                compareTwoCommits(c1, c2)
            },
            onStatusNotice = { notice ->
                showTransientNotice(notice)
            }
        )

        commitTable = SvnCommitTable(
            showRevisionColumn = SvnLogSettings.getInstance().state.showRevisionColumn,
            onCommitsSelected = { commits ->
                detailsPanel.showCommits(commits, currentRepoRoot(), activeWorkingCopy)
            },
            onShowCommitDiff = { commit ->
                SvnDiffHelper.showCommitAllFilesDiff(project, commit, currentRepoRoot(), activeWorkingCopy)
            },
            onCompareTwoCommits = { c1, c2 ->
                compareTwoCommits(c1, c2)
            },
            onCopyChangedFileList = { commits ->
                copyChangedFilesForCommits(commits)
            },
            onFilterByAuthor = { author ->
                val current = filterBar.getFilter()
                filterBar.setFilter(current.copy(selectedAuthors = setOf(author)), notify = true)
            },
            onOpenInNewTab = {
                onRequestNewTab(activeWorkingCopy, scopedSubPath.ifBlank { filterBar.getFilter().pathFilter }, scopedSubPath.isNotBlank())
            }
        )

        filterBar = SvnFilterBar(
            project = project,
            onFilterChanged = { applyFilterAndRender() },
            onWorkingCopySelected = { wc ->
                scopedSubPath = ""
                filterBar.setScopedSubPath("")
                switchWorkingCopy(wc, clearPathFilter = true)
            },
            onBranchSelected = { branch ->
                scopedSubPath = ""
                filterBar.setScopedSubPath("")
                switchBranch(branch)
            },
            onRequestBranches = { callback -> fetchBranchesAsync(callback) },
            onRefresh = { refreshIncremental() },
            onLoadMore = { loadOlderCommits() },
            onNewTab = { onRequestNewTab(activeWorkingCopy, filterBar.getFilter().pathFilter, false) },
            onToggleSort = {
                newestFirst = !newestFirst
                SvnLogSettings.getInstance().state.newestFirst = newestFirst
                applyFilterAndRender()
            },
            onToggleDetails = {
                showDetailsPane = !showDetailsPane
                SvnLogSettings.getInstance().state.showDetailsPane = showDetailsPane
                detailsPanel.isVisible = showDetailsPane
                splitter.secondComponent = if (showDetailsPane) detailsPanel else null
                splitter.revalidate()
            },
            onClearScopedSubPath = {
                scopedSubPath = ""
                val wc = activeWorkingCopy
                if (wc != null) {
                    switchWorkingCopy(wc, clearPathFilter = true)
                }
            },
            onReturnFocusToTable = {
                commitTable.requestFocusInWindow()
            }
        )

        if (scopedSubPath.isNotBlank()) {
            filterBar.setScopedSubPath(scopedSubPath)
        } else if (initialPathFilter.isNotBlank()) {
            filterBar.setFilter(SvnLogFilter(pathFilter = initialPathFilter), notify = false)
        }

        val tableScroll = JBScrollPane(commitTable).apply {
            border = JBUI.Borders.empty()
        }

        // Smooth auto-load when scrolling near bottom of commit table
        tableScroll.verticalScrollBar.addAdjustmentListener { e ->
            if (e.valueIsAdjusting) return@addAdjustmentListener
            if (!SvnLogSettings.getInstance().state.autoLoadOnScroll) return@addAdjustmentListener
            if (reachedBeginning || isFetching.get() || allCommits.isEmpty()) return@addAdjustmentListener
            val sb = e.adjustable
            val max = sb.maximum - sb.visibleAmount
            if (max > 0 && sb.value >= max - JBUI.scale(48)) {
                loadOlderCommits()
            }
        }

        splitter = OnePixelSplitter(false, 0.64f).apply {
            firstComponent = tableScroll
            secondComponent = if (showDetailsPane) detailsPanel else null
        }

        val northStack = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(filterBar)
            add(progressBar)
            add(errorBanner)
        }

        val footer = JPanel(BorderLayout()).apply {
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, JBColor.border()),
                JBUI.Borders.empty(3, 10)
            )
            add(statusLabel, BorderLayout.WEST)
            val rightBox = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
                isOpaque = false
                add(loadMoreFooterBtn)
            }
            add(rightBox, BorderLayout.EAST)
        }

        add(northStack, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)
        add(footer, BorderLayout.SOUTH)

        installKeyboardShortcuts()
        initializeAsync()
    }

    private fun installKeyboardShortcuts() {
        val im = getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        val am = actionMap

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_F, InputEvent.CTRL_DOWN_MASK), "focusSearch")
        am.put("focusSearch", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                filterBar.focusSearchField()
            }
        })

        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), "refreshSvnLog")
        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_R, InputEvent.CTRL_DOWN_MASK), "refreshSvnLog")
        am.put("refreshSvnLog", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                refreshIncremental()
            }
        })
    }

    private fun currentRepoRoot(): String {
        return activeBranch?.repoRoot?.ifBlank { activeWorkingCopy?.repoRoot.orEmpty() }
            ?: activeWorkingCopy?.repoRoot.orEmpty()
    }

    private fun compareTwoCommits(c1: SvnCommit, c2: SvnCommit) {
        val targetUrl = activeBranch?.url?.ifBlank { activeWorkingCopy?.url.orEmpty() }
            ?: activeWorkingCopy?.url.orEmpty()
        if (targetUrl.isBlank()) return
        SvnDiffHelper.showCompareTwoRevisions(
            project = project,
            commitA = c1,
            commitB = c2,
            targetUrl = targetUrl,
            repoRoot = currentRepoRoot(),
            workingCopy = activeWorkingCopy
        )
    }

    private fun copyChangedFilesForCommits(commits: List<SvnCommit>) {
        val prefix = activeWorkingCopy?.repoRelativePrefix?.trimEnd('/').orEmpty()
        val paths = commits.asSequence()
            .flatMap { it.changedPaths.asSequence() }
            .filter { it.kind != "dir" }
            .map { cp ->
                if (prefix.isNotEmpty() && cp.path.startsWith("$prefix/")) {
                    cp.path.removePrefix("$prefix/")
                } else {
                    cp.path.trimStart('/')
                }
            }
            .distinct()
            .sorted()
            .toList()
        if (paths.isEmpty()) return
        CopyPasteManager.getInstance().setContents(StringSelection(paths.joinToString("\n")))
        showTransientNotice(message("details.copied.files", paths.size))
    }

    private fun showTransientNotice(message: String) {
        statusLabel.text = message
        statusResetTimer.restart()
    }

    private fun initializeAsync() {
        setLoading(true, message("status.discovering"))
        AppExecutorUtil.getAppExecutorService().execute {
            if (disposed.get()) return@execute
            try {
                val discovered = SvnWorkingCopyDetector.discoverWorkingCopies(project)
                workingCopies = discovered

                val chosen = resolveInitialWorkingCopy(discovered)
                SwingUtilities.invokeLater {
                    if (disposed.get()) return@invokeLater
                    filterBar.setWorkingCopies(discovered, chosen)
                    if (chosen == null) {
                        setLoading(false, message("status.no.wc"))
                        showError(message("status.no.wc.error"))
                    } else {
                        switchWorkingCopy(chosen, clearPathFilter = false)
                    }
                }
            } catch (ex: Exception) {
                SwingUtilities.invokeLater {
                    if (disposed.get()) return@invokeLater
                    setLoading(false, message("status.load.failed"))
                    showError(message("status.init.error", ex.message ?: ""))
                }
            }
        }
    }

    private fun resolveInitialWorkingCopy(discovered: List<SvnWorkingCopy>): SvnWorkingCopy? {
        if (initialWorkingCopy != null) {
            return discovered.find { it.localPath == initialWorkingCopy.localPath } ?: initialWorkingCopy
        }
        if (discovered.isEmpty()) return null
        if (discovered.size == 1) return discovered.first()

        // 1. Prefer the working copy owning the currently open editor file
        val selectedFile = runCatching {
            project.getService(FileEditorManager::class.java)?.selectedFiles?.firstOrNull()
        }.getOrNull()
        if (selectedFile != null) {
            val owner = SvnWorkingCopyDetector.findWorkingCopyForFile(project, selectedFile)?.first
            if (owner != null) {
                return discovered.find { it.localPath == owner.localPath } ?: owner
            }
        }

        // 2. Restore the last opened working copy remembered for this project
        val savedPath = SvnLogSettings.getInstance().getLastWorkingCopyPath(project.basePath)
        if (!savedPath.isNullOrBlank()) {
            discovered.find { it.localPath.equals(savedPath, ignoreCase = true) }?.let { return it }
        }

        return discovered.first()
    }

    private fun switchWorkingCopy(wc: SvnWorkingCopy, clearPathFilter: Boolean) {
        cancelRunningProcess()
        activeWorkingCopy = wc
        activeBranch = null
        allCommits = emptyList()
        reachedBeginning = false
        clearError()

        // Persist last selected working copy for this project (when not in scoped single-file mode)
        if (scopedSubPath.isBlank()) {
            SvnLogSettings.getInstance().setLastWorkingCopyPath(project.basePath, wc.localPath)
        }

        if (clearPathFilter) {
            filterBar.setFilter(filterBar.getFilter().copy(pathFilter = ""), notify = false)
        }
        filterBar.setWorkingCopies(workingCopies, wc)
        updateTabTitle()
        setLoading(true, message("status.reading.info", wc.displayName))

        AppExecutorUtil.getAppExecutorService().execute {
            if (disposed.get()) return@execute
            try {
                val enriched = SvnCliService.enrichWorkingCopyInfo(wc, activeProcess)
                if (disposed.get()) return@execute

                activeWorkingCopy = enriched
                workingCopies = workingCopies.map { if (it.localPath == enriched.localPath) enriched else it }

                val effectiveUrl = if (scopedSubPath.isNotBlank()) {
                    SvnCliService.buildEncodedSvnUrl(enriched.url, scopedSubPath)
                } else {
                    enriched.url
                }
                val displayName = if (scopedSubPath.isNotBlank()) {
                    scopedSubPath.substringAfterLast('/').ifEmpty { enriched.displayName }
                } else {
                    enriched.displayName
                }

                val branchTarget = SvnBranchTarget(
                    displayName = displayName,
                    url = effectiveUrl,
                    repoRoot = enriched.repoRoot,
                    workingCopy = enriched,
                    isCurrentWorkingCopy = true
                )
                activeBranch = branchTarget

                SwingUtilities.invokeLater {
                    if (disposed.get()) return@invokeLater
                    filterBar.setWorkingCopies(workingCopies, enriched)
                    filterBar.setActiveBranch(branchTarget)
                    updateTabTitle()
                }

                loadTargetLog(branchTarget, forceRefresh = false)
            } catch (ex: Exception) {
                if (disposed.get()) return@execute
                SwingUtilities.invokeLater {
                    setLoading(false, message("status.load.failed"))
                    showError(message("status.info.error", wc.displayName, ex.message ?: ""))
                }
            }
        }
    }

    private fun switchBranch(branch: SvnBranchTarget) {
        cancelRunningProcess()
        activeBranch = branch
        allCommits = emptyList()
        reachedBeginning = false
        clearError()
        filterBar.setActiveBranch(branch)
        updateTabTitle()

        AppExecutorUtil.getAppExecutorService().execute {
            if (disposed.get()) return@execute
            loadTargetLog(branch, forceRefresh = false)
        }
    }

    private fun loadTargetLog(target: SvnBranchTarget, forceRefresh: Boolean) {
        val targetUrl = target.url
        if (targetUrl.isBlank()) {
            SwingUtilities.invokeLater {
                setLoading(false, message("status.invalid.url"))
            }
            return
        }

        isFetching.set(true)
        val workDir = target.workingCopy?.localPath?.let { File(it) }
        val initialLimit = SvnLogSettings.getInstance().state.initialFetchLimit

        try {
            val cached = SvnLogCache.load(targetUrl)
            if (cached != null && cached.commits.isNotEmpty()) {
                allCommits = cached.commits
                reachedBeginning = cached.reachedBeginning
                SwingUtilities.invokeLater {
                    if (disposed.get()) return@invokeLater
                    onCommitsUpdated(showLoadingMessage = message("status.cache.syncing", cached.commits.size))
                }
            } else {
                SwingUtilities.invokeLater {
                    if (disposed.get()) return@invokeLater
                    val scopeHint = if (scopedSubPath.isNotBlank()) message("status.fetching.precise", target.displayName) else target.displayName
                    setLoading(true, message("status.fetching", initialLimit, scopeHint))
                }
            }

            val fetched: List<SvnCommit>
            var isBeginning = reachedBeginning

            if (cached != null && cached.highestRevision > 0L && !forceRefresh) {
                val range = "HEAD:${cached.highestRevision + 1}"
                fetched = try {
                    SvnCliService.fetchLog(targetUrl, revisionRange = range, limit = null, workDir = workDir, activeProcess = activeProcess)
                } catch (ex: Exception) {
                    val msg = ex.message.orEmpty()
                    if (msg.contains("E195012") || msg.contains("E160006") || msg.contains("No such revision")) {
                        emptyList()
                    } else {
                        throw ex
                    }
                }
            } else {
                fetched = SvnCliService.fetchLog(targetUrl, revisionRange = null, limit = initialLimit, workDir = workDir, activeProcess = activeProcess)
                isBeginning = fetched.size < initialLimit
            }

            if (disposed.get()) return

            val merged = SvnLogCache.mergeCommits(allCommits, fetched)
            allCommits = merged
            reachedBeginning = isBeginning

            if (merged.isNotEmpty()) {
                SvnLogCache.save(
                    SvnLogCache.CachedRepoLog(
                        targetUrl = targetUrl,
                        repoRoot = target.repoRoot,
                        highestRevision = merged.maxOf { it.revision },
                        lowestRevision = merged.minOf { it.revision },
                        reachedBeginning = reachedBeginning,
                        commits = merged
                    )
                )
            }

            SwingUtilities.invokeLater {
                if (disposed.get()) return@invokeLater
                clearError()
                onCommitsUpdated(showLoadingMessage = null)
            }
        } catch (ex: Exception) {
            if (disposed.get()) return
            SwingUtilities.invokeLater {
                setLoading(false, if (allCommits.isNotEmpty()) message("status.sync.failed") else message("status.load.failed"))
                showError(message("status.fetch.error", ex.message ?: ""))
            }
        } finally {
            isFetching.set(false)
        }
    }

    private fun refreshIncremental() {
        val target = activeBranch ?: return
        if (isFetching.get()) return
        cancelRunningProcess()
        clearError()
        setLoading(true, message("status.refreshing"))
        AppExecutorUtil.getAppExecutorService().execute {
            if (disposed.get()) return@execute
            loadTargetLog(target, forceRefresh = false)
        }
    }

    private fun loadOlderCommits() {
        val target = activeBranch ?: return
        if (isFetching.get()) return
        if (allCommits.isEmpty()) {
            refreshIncremental()
            return
        }
        val lowestRev = allCommits.minOf { it.revision }
        if (lowestRev <= 1L) {
            reachedBeginning = true
            updateStatusFooter(commitTable.rowCount)
            return
        }

        isFetching.set(true)
        val batch = SvnLogSettings.getInstance().state.loadMoreBatchSize
        val workDir = target.workingCopy?.localPath?.let { File(it) }
        clearError()
        setLoading(true, message("status.loading.older", batch, lowestRev - 1))

        AppExecutorUtil.getAppExecutorService().execute {
            if (disposed.get()) {
                isFetching.set(false)
                return@execute
            }
            try {
                val older = try {
                    SvnCliService.fetchLog(
                        targetUrlOrPath = target.url,
                        revisionRange = "${lowestRev - 1}:1",
                        limit = batch,
                        workDir = workDir,
                        activeProcess = activeProcess
                    )
                } catch (ex: Exception) {
                    val msg = ex.message.orEmpty()
                    if (msg.contains("E195012") || msg.contains("E160006")) emptyList() else throw ex
                }
                if (disposed.get()) return@execute

                if (older.size < batch) {
                    reachedBeginning = true
                }
                val merged = SvnLogCache.mergeCommits(allCommits, older)
                allCommits = merged

                if (merged.isNotEmpty()) {
                    SvnLogCache.save(
                        SvnLogCache.CachedRepoLog(
                            targetUrl = target.url,
                            repoRoot = target.repoRoot,
                            highestRevision = merged.maxOf { it.revision },
                            lowestRevision = merged.minOf { it.revision },
                            reachedBeginning = reachedBeginning,
                            commits = merged
                        )
                    )
                }

                SwingUtilities.invokeLater {
                    if (disposed.get()) return@invokeLater
                    onCommitsUpdated(showLoadingMessage = null)
                }
            } catch (ex: Exception) {
                if (disposed.get()) return@execute
                SwingUtilities.invokeLater {
                    setLoading(false, message("status.older.failed"))
                    showError(message("status.older.error", ex.message ?: ""))
                }
            } finally {
                isFetching.set(false)
            }
        }
    }

    private fun fetchBranchesAsync(callback: (List<SvnBranchTarget>) -> Unit) {
        val wc = activeWorkingCopy
        if (wc == null) {
            callback(emptyList())
            return
        }
        AppExecutorUtil.getAppExecutorService().execute {
            val branches = try {
                val enriched = if (wc.url.isBlank()) SvnCliService.enrichWorkingCopyInfo(wc) else wc
                SvnCliService.discoverSiblingBranches(enriched, File(enriched.localPath))
            } catch (_: Exception) {
                activeBranch?.let { listOf(it) } ?: emptyList()
            }
            callback(branches)
        }
    }

    private fun onCommitsUpdated(showLoadingMessage: String?) {
        val authors = allCommits.asSequence().map { it.author }.distinct().sorted().toList()
        filterBar.setAvailableAuthors(authors)
        applyFilterAndRender()
        if (showLoadingMessage != null) {
            setLoading(true, showLoadingMessage)
        } else {
            setLoading(false, null)
        }
    }

    private fun applyFilterAndRender() {
        val filter = filterBar.getFilter()
        val result = SvnFilterEngine.apply(allCommits, filter, newestFirst)
        filterBar.setRegexError(result.regexError)
        commitTable.setHighlight(filter.query, filter.useRegex, filter.matchCase)
        commitTable.setCommits(result.commits)
        updateStatusFooter(result.commits.size)
    }

    private fun updateStatusFooter(visibleCount: Int) {
        val total = allCommits.size
        val latestRev = allCommits.maxOfOrNull { it.revision }
        val oldestRev = allCommits.minOfOrNull { it.revision }
        val revInfo = if (latestRev != null && oldestRev != null) " \u00b7 r$oldestRev ~ r$latestRev" else ""
        val endHint = if (reachedBeginning && total > 0) message("status.footer.beginning") else ""
        val targetHint = activeBranch?.url?.let { " \u00b7 $it" }.orEmpty()

        statusLabel.text = message("status.footer.summary", visibleCount, total) + revInfo + endHint + targetHint
        loadMoreFooterBtn.isVisible = total > 0 && !reachedBeginning
        loadMoreFooterBtn.text = message("status.btn.load.more", SvnLogSettings.getInstance().state.loadMoreBatchSize)
    }

    private fun updateTabTitle() {
        val path = scopedSubPath.ifBlank { filterBar.getFilter().pathFilter.trim() }
        val wc = activeWorkingCopy?.displayName.orEmpty()
        val branch = activeBranch?.takeIf { !it.isCurrentWorkingCopy }?.displayName
        val title = when {
            branch != null -> branch
            path.isNotEmpty() -> path.substringAfterLast('/')
            wc.isNotEmpty() -> wc.substringAfterLast('/')
            else -> "SVN Log"
        }
        onTitleChanged(title)
    }

    private fun setLoading(loading: Boolean, message: String?) {
        progressBar.isVisible = loading
        filterBar.setLoading(loading)
        if (message != null) {
            statusLabel.text = message
        } else {
            updateStatusFooter(commitTable.rowCount)
        }
    }

    private fun showError(message: String) {
        errorBanner.text = "  $message"
        errorBanner.isVisible = true
    }

    private fun clearError() {
        errorBanner.isVisible = false
        errorBanner.text = ""
    }

    private fun cancelRunningProcess() {
        activeProcess.getAndSet(null)?.let { proc ->
            if (proc.isAlive) proc.destroyForcibly()
        }
    }

    override fun dispose() {
        disposed.set(true)
        statusResetTimer.stop()
        cancelRunningProcess()
    }
}
