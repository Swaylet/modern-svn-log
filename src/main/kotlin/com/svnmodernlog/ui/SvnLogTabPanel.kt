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
import java.awt.Point
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.swing.*

class SvnLogTabPanel(
    private val project: Project,
    private val initialWorkingCopy: SvnWorkingCopy?,
    private val initialPathFilter: String,
    private val preciseInitialSubPath: Boolean = false,
    private val initialRepoRelativePath: String = "",
    private val initialPegRevision: Long? = null,
    private val initialBranchTarget: SvnBranchTarget? = null,
    private val onTitleChanged: (String) -> Unit,
    private val onRequestNewTab: (SvnWorkingCopy?, String, Boolean, String, Long?, SvnBranchTarget?) -> Unit
) : JPanel(BorderLayout()), Disposable {

    private val disposed = AtomicBoolean(false)
    /**
     * Monotonically increasing request generation token.
     * Mutated on the EDT whenever a new view/branch/module/fetch starts; background tasks capture
     * their `seq` and verify `requestSeq.get() == seq` before saving cache or committing UI state,
     * preventing stale in-flight tasks from cross-contaminating branches or disk caches.
     */
    private val requestSeq = AtomicLong(0L)
    private val filterSeq = AtomicLong(0L)
    private val activeProcessRef = AtomicReference<AtomicReference<Process?>?>(null)

    // UI-thread-owned state (read/mutated on EDT)
    private var isFetchingUi: Boolean = false
    private var lastRegexTimedOutCount: Int = 0
    private var pendingInitialBranch: SvnBranchTarget? = initialBranchTarget
    private var workingCopies: List<SvnWorkingCopy> = emptyList()
    private var activeWorkingCopy: SvnWorkingCopy? = initialWorkingCopy
    private var activeBranch: SvnBranchTarget? = null
    private var scopedSubPath: String = if (preciseInitialSubPath) initialPathFilter.trim().trim('/') else ""
    private var scopedRepoRelativePath: String = initialRepoRelativePath.trim()
    private var scopedPegRevision: Long? = initialPegRevision

    private var allCommits: List<SvnCommit> = emptyList()
    private var reachedBeginning: Boolean = false
    private var newestFirst: Boolean = SvnLogSettings.getInstance().state.newestFirst
    private var showDetailsPane: Boolean = SvnLogSettings.getInstance().state.showDetailsPane
    private var lastScrollBarValue: Int = 0

    private val filterBar: SvnFilterBar
    private val commitTable: SvnCommitTable
    private val tableScroll: JBScrollPane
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
    private val loadMoreFooterBtn = JButton(
        message("status.btn.load.more", SvnLogSettings.getInstance().state.loadMoreBatchSize.toString())
    ).apply {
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
        putClientProperty("html.disable", java.lang.Boolean.TRUE)
    }

    private val statusResetTimer = Timer(3000) {
        updateStatusFooter(commitTable.rowCount)
    }.apply { isRepeats = false }

    init {
        detailsPanel = SvnCommitDetailsPanel(
            project = project,
            onFilterByPath = { pathFilter ->
                if (allCommits.isNotEmpty()) clearError()
                val current = filterBar.getFilter()
                filterBar.setFilter(current.copy(pathFilter = pathFilter), notify = true)
            },
            onOpenPreciseFileHistory = { repoRelPath, pegRev ->
                val wc = activeWorkingCopy ?: return@SvnCommitDetailsPanel
                onRequestNewTab(wc, "", false, repoRelPath, pegRev, null)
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
            initialNewestFirst = newestFirst,
            onCommitsSelected = { commits ->
                val branchUrl = activeBranch?.url.orEmpty()
                detailsPanel.showCommits(commits, currentRepoRoot(), activeWorkingCopy, branchUrl)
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
                val carryBranch = activeBranch?.takeIf { !it.isCurrentWorkingCopy }
                onRequestNewTab(
                    activeWorkingCopy,
                    scopedSubPath.ifBlank { filterBar.getFilter().pathFilter },
                    scopedSubPath.isNotBlank(),
                    scopedRepoRelativePath,
                    scopedPegRevision,
                    carryBranch
                )
            },
            onToggleSort = {
                newestFirst = !newestFirst
                SvnLogSettings.getInstance().state.newestFirst = newestFirst
                commitTable.setNewestFirst(newestFirst)
                applyFilterAndRender(allowAsyncRegex = true)
            }
        )

        filterBar = SvnFilterBar(
            project = project,
            onFilterChanged = { applyFilterAndRender(allowAsyncRegex = true) },
            onWorkingCopySelected = { wc ->
                pendingInitialBranch = null
                scopedSubPath = ""
                scopedRepoRelativePath = ""
                scopedPegRevision = null
                filterBar.setScopedSubPath("")
                switchWorkingCopy(wc, clearPathFilter = true)
            },
            onBranchSelected = { branch ->
                pendingInitialBranch = null
                scopedSubPath = ""
                scopedRepoRelativePath = ""
                scopedPegRevision = null
                filterBar.setScopedSubPath("")
                switchBranch(branch)
            },
            onRequestBranches = { callback -> fetchBranchesAsync(callback) },
            onRefresh = { refreshIncremental() },
            onLoadMore = { loadOlderCommits() },
            onToggleDetails = {
                showDetailsPane = !showDetailsPane
                SvnLogSettings.getInstance().state.showDetailsPane = showDetailsPane
                detailsPanel.isVisible = showDetailsPane
                splitter.secondComponent = if (showDetailsPane) detailsPanel else null
                splitter.revalidate()
            },
            onClearScopedSubPath = {
                scopedSubPath = ""
                scopedRepoRelativePath = ""
                scopedPegRevision = null
                val wc = activeWorkingCopy
                if (wc != null) {
                    switchWorkingCopy(wc, clearPathFilter = true)
                }
            },
            onReturnFocusToTable = {
                commitTable.requestFocusInWindow()
            }
        )

        if (scopedRepoRelativePath.isNotBlank()) {
            filterBar.setScopedSubPath(scopedRepoRelativePath.trimStart('/'))
        } else if (scopedSubPath.isNotBlank()) {
            filterBar.setScopedSubPath(scopedSubPath)
        } else if (initialPathFilter.isNotBlank()) {
            filterBar.setFilter(SvnLogFilter(pathFilter = initialPathFilter), notify = false)
        }

        tableScroll = JBScrollPane(commitTable).apply {
            border = JBUI.Borders.empty()
        }

        // Direction-aware auto-load on scroll:
        // - Descending (newestFirst = true): older commits are at the bottom -> trigger near bottom.
        // - Ascending (newestFirst = false): older commits are at the top -> trigger only when actively scrolling up to top.
        tableScroll.verticalScrollBar.addAdjustmentListener { e ->
            if (e.valueIsAdjusting) return@addAdjustmentListener
            val currentVal = e.value
            val prevVal = lastScrollBarValue
            lastScrollBarValue = currentVal
            if (!SvnLogSettings.getInstance().state.autoLoadOnScroll) return@addAdjustmentListener
            if (reachedBeginning || isFetchingUi || allCommits.isEmpty()) return@addAdjustmentListener

            val sb = e.adjustable
            val max = sb.maximum - sb.visibleAmount
            if (shouldTriggerScrollAutoLoad(
                    newestFirst = newestFirst,
                    currentVal = currentVal,
                    prevVal = prevVal,
                    maxScroll = max,
                    bottomThreshold = JBUI.scale(48),
                    topPrevMin = JBUI.scale(16),
                    topThreshold = JBUI.scale(8)
                )
            ) {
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

    private fun startNewRequest(): Pair<Long, AtomicReference<Process?>> {
        val seq = requestSeq.incrementAndGet()
        cancelRunningProcess()
        val procHolder = AtomicReference<Process?>(null)
        activeProcessRef.set(procHolder)
        return seq to procHolder
    }

    private fun isCurrentRequest(seq: Long): Boolean = !disposed.get() && requestSeq.get() == seq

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
        showTransientNotice(message("details.copied.files", paths.size.toString()))
    }

    private fun showTransientNotice(message: String) {
        statusLabel.text = message
        statusResetTimer.restart()
    }

    private fun initializeAsync() {
        val (seq, _) = startNewRequest()
        setLoading(true, message("status.discovering"))
        AppExecutorUtil.getAppExecutorService().execute {
            if (!isCurrentRequest(seq)) return@execute
            try {
                val discovered = SvnWorkingCopyDetector.discoverWorkingCopies(project)
                val chosen = resolveInitialWorkingCopy(discovered)
                SwingUtilities.invokeLater {
                    if (!isCurrentRequest(seq)) return@invokeLater
                    workingCopies = discovered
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
                    if (!isCurrentRequest(seq)) return@invokeLater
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

        val selectedFile = runCatching {
            project.getService(FileEditorManager::class.java)?.selectedFiles?.firstOrNull()
        }.getOrNull()
        if (selectedFile != null) {
            val owner = SvnWorkingCopyDetector.findWorkingCopyForFile(project, selectedFile)?.first
            if (owner != null) {
                return discovered.find { it.localPath == owner.localPath } ?: owner
            }
        }

        val savedPath = SvnLogSettings.getInstance().getLastWorkingCopyPath(project.basePath)
        if (!savedPath.isNullOrBlank()) {
            discovered.find { it.localPath.equals(savedPath, ignoreCase = true) }?.let { return it }
        }

        return discovered.first()
    }

    private fun switchWorkingCopy(wc: SvnWorkingCopy, clearPathFilter: Boolean) {
        val (seq, procHolder) = startNewRequest()
        val capturedScopedRepoRel = scopedRepoRelativePath
        val capturedScopedSub = scopedSubPath
        val capturedPegRev = scopedPegRevision
        val branchOverride = pendingInitialBranch
        pendingInitialBranch = null

        activeWorkingCopy = wc
        activeBranch = null
        allCommits = emptyList()
        reachedBeginning = false
        applyFilterAndRender()
        clearError()

        if (capturedScopedSub.isBlank() && capturedScopedRepoRel.isBlank()) {
            SvnLogSettings.getInstance().setLastWorkingCopyPath(project.basePath, wc.localPath)
        }

        if (clearPathFilter) {
            filterBar.setFilter(filterBar.getFilter().copy(pathFilter = ""), notify = false)
        }
        filterBar.setWorkingCopies(workingCopies, wc)
        updateTabTitle()
        setLoading(true, message("status.reading.info", wc.displayName))

        AppExecutorUtil.getAppExecutorService().execute {
            if (!isCurrentRequest(seq)) return@execute
            try {
                val enriched = SvnCliService.enrichWorkingCopyInfo(wc, procHolder)
                if (!isCurrentRequest(seq)) return@execute

                val branchTarget = if (branchOverride != null) {
                    branchOverride.copy(
                        repoRoot = branchOverride.repoRoot.ifBlank { enriched.repoRoot },
                        workingCopy = enriched
                    )
                } else {
                    val effectiveUrl = when {
                        capturedScopedRepoRel.isNotBlank() && enriched.repoRoot.isNotBlank() ->
                            SvnCliService.buildEncodedSvnUrl(enriched.repoRoot, capturedScopedRepoRel)
                        capturedScopedSub.isNotBlank() ->
                            SvnCliService.buildEncodedSvnUrl(enriched.url, capturedScopedSub)
                        else ->
                            enriched.url
                    }
                    val displayName = when {
                        capturedScopedRepoRel.isNotBlank() ->
                            capturedScopedRepoRel.substringAfterLast('/').ifEmpty { enriched.displayName }
                        capturedScopedSub.isNotBlank() ->
                            capturedScopedSub.substringAfterLast('/').ifEmpty { enriched.displayName }
                        else ->
                            enriched.displayName
                    }
                    SvnBranchTarget(
                        displayName = displayName,
                        url = effectiveUrl,
                        repoRoot = enriched.repoRoot,
                        workingCopy = enriched,
                        isCurrentWorkingCopy = true
                    )
                }

                SwingUtilities.invokeLater {
                    if (!isCurrentRequest(seq)) return@invokeLater
                    activeWorkingCopy = enriched
                    workingCopies = workingCopies.map { if (it.localPath == enriched.localPath) enriched else it }
                    activeBranch = branchTarget
                    filterBar.setWorkingCopies(workingCopies, enriched)
                    filterBar.setActiveBranch(branchTarget)
                    updateTabTitle()
                }

                fetchAndCommitTargetLog(
                    seq = seq,
                    procHolder = procHolder,
                    target = branchTarget,
                    pegRev = capturedPegRev,
                    isPreciseScope = capturedScopedSub.isNotBlank() || capturedScopedRepoRel.isNotBlank(),
                    baseCommits = emptyList(),
                    baseReachedBeginning = false,
                    forceRefresh = false,
                    fallbackNotice = null,
                    rollbackState = null
                )
            } catch (ex: Exception) {
                SwingUtilities.invokeLater {
                    if (!isCurrentRequest(seq)) return@invokeLater
                    setLoading(false, message("status.load.failed"))
                    showError(message("status.info.error", wc.displayName, ex.message ?: ""))
                }
            }
        }
    }

    private data class RollbackSnapshot(
        val branch: SvnBranchTarget,
        val commits: List<SvnCommit>,
        val reachedBeginning: Boolean
    )

    private fun switchBranch(branch: SvnBranchTarget) {
        val (seq, procHolder) = startNewRequest()
        val rollback = activeBranch?.takeIf { allCommits.isNotEmpty() }?.let { prevBranch ->
            RollbackSnapshot(prevBranch, allCommits, reachedBeginning)
        }
        val capturedPegRev = scopedPegRevision
        val isPreciseScope = scopedSubPath.isNotBlank() || scopedRepoRelativePath.isNotBlank()
        val initialLimit = SvnLogSettings.getInstance().state.initialFetchLimit

        // Synchronously transition activeBranch and clear old-branch rows on EDT so user actions during loading
        // never mix old-branch commits with the newly selected branch URL (rollback snapshot restores on error).
        activeBranch = branch
        allCommits = emptyList()
        reachedBeginning = false
        filterBar.setActiveBranch(branch)
        updateTabTitle()
        applyFilterAndRender()
        clearError()
        setLoading(true, message("status.fetching", initialLimit.toString(), branch.displayName))

        AppExecutorUtil.getAppExecutorService().execute {
            if (!isCurrentRequest(seq)) return@execute
            val workDir = branch.workingCopy?.localPath?.let { File(it) }
            var effectiveBranch = branch
            var fallbackNotice: String? = null

            if (!branch.isCurrentWorkingCopy) {
                val fallbackRoot = SvnCliService.extractBranchRootFallbackUrl(branch.url, branch.repoRoot)
                if (fallbackRoot != null) {
                    val exists = runCatching {
                        SvnCliService.fetchInfo(branch.url, workDir, procHolder)
                        true
                    }.getOrDefault(false)
                    if (!isCurrentRequest(seq)) return@execute
                    if (!exists) {
                        val rootExists = runCatching {
                            SvnCliService.fetchInfo(fallbackRoot, workDir, procHolder)
                            true
                        }.getOrDefault(false)
                        if (!isCurrentRequest(seq)) return@execute
                        if (rootExists) {
                            effectiveBranch = branch.copy(url = fallbackRoot)
                            val modName = branch.url.trimEnd('/').substringAfterLast('/')
                            fallbackNotice = message("status.branch.fallback", branch.displayName, modName)
                        }
                    }
                }
            }

            if (!isCurrentRequest(seq)) return@execute

            SwingUtilities.invokeLater {
                if (!isCurrentRequest(seq)) return@invokeLater
                activeBranch = effectiveBranch
                allCommits = emptyList()
                reachedBeginning = false
                filterBar.setActiveBranch(effectiveBranch)
                updateTabTitle()
            }

            fetchAndCommitTargetLog(
                seq = seq,
                procHolder = procHolder,
                target = effectiveBranch,
                pegRev = capturedPegRev,
                isPreciseScope = isPreciseScope,
                baseCommits = emptyList(),
                baseReachedBeginning = false,
                forceRefresh = false,
                fallbackNotice = fallbackNotice,
                rollbackState = rollback
            )
        }
    }

    /**
     * Purely local background fetch + cache sync gated strictly by [seq].
     * Never reads or mutates UI fields directly from the background thread.
     */
    private fun fetchAndCommitTargetLog(
        seq: Long,
        procHolder: AtomicReference<Process?>,
        target: SvnBranchTarget,
        pegRev: Long?,
        isPreciseScope: Boolean,
        baseCommits: List<SvnCommit>,
        baseReachedBeginning: Boolean,
        forceRefresh: Boolean,
        fallbackNotice: String?,
        rollbackState: RollbackSnapshot?
    ) {
        val targetUrl = target.url
        if (targetUrl.isBlank()) {
            SwingUtilities.invokeLater {
                if (!isCurrentRequest(seq)) return@invokeLater
                setLoading(false, message("status.invalid.url"))
            }
            return
        }

        val workDir = target.workingCopy?.localPath?.let { File(it) }
        val initialLimit = SvnLogSettings.getInstance().state.initialFetchLimit
        val cacheKeyUrl = if (pegRev != null) "$targetUrl@$pegRev" else targetUrl

        try {
            val cached = SvnLogCache.load(cacheKeyUrl)
            val seedCommits: List<SvnCommit>
            val seedReachedBeginning: Boolean

            if (cached != null && cached.commits.isNotEmpty()) {
                seedCommits = SvnLogCache.mergeCommits(baseCommits, cached.commits)
                seedReachedBeginning = baseReachedBeginning || cached.reachedBeginning
                SwingUtilities.invokeLater {
                    if (!isCurrentRequest(seq)) return@invokeLater
                    allCommits = seedCommits
                    reachedBeginning = seedReachedBeginning
                    onCommitsUpdated(showLoadingMessage = message("status.cache.syncing", seedCommits.size.toString()))
                }
            } else {
                seedCommits = baseCommits
                seedReachedBeginning = baseReachedBeginning
                SwingUtilities.invokeLater {
                    if (!isCurrentRequest(seq)) return@invokeLater
                    val scopeHint = if (isPreciseScope) message("status.fetching.precise", target.displayName) else target.displayName
                    setLoading(true, message("status.fetching", initialLimit.toString(), scopeHint))
                }
            }

            if (!isCurrentRequest(seq)) return

            val fetched: List<SvnCommit>
            var finalCommits: List<SvnCommit>
            var finalReachedBeginning = seedReachedBeginning

            if (cached != null && cached.highestRevision > 0L && !forceRefresh && pegRev == null) {
                // Bound incremental sync so very old caches never time out or stall indefinitely
                val syncCap = maxOf(initialLimit * 2, 1000)
                val range = "HEAD:${cached.highestRevision + 1}"
                fetched = try {
                    SvnCliService.fetchLog(
                        targetUrlOrPath = targetUrl,
                        revisionRange = range,
                        limit = syncCap,
                        pegRevision = null,
                        workDir = workDir,
                        activeProcess = procHolder
                    )
                } catch (ex: Exception) {
                    val msg = ex.message.orEmpty()
                    if (msg.contains("E195012") || msg.contains("E160006") || msg.contains("No such revision")) {
                        emptyList()
                    } else {
                        throw ex
                    }
                }
                if (!isCurrentRequest(seq)) return

                val lowestNewRev = fetched.minOfOrNull { it.revision }
                if (fetched.size >= syncCap && lowestNewRev != null && lowestNewRev > cached.highestRevision + 1) {
                    // Gap exceeded syncCap: replace stale cache cleanly rather than leaving a missing revision hole
                    finalCommits = fetched.sortedByDescending { it.revision }
                    finalReachedBeginning = false
                } else {
                    finalCommits = SvnLogCache.mergeCommits(seedCommits, fetched)
                }
            } else if (cached != null && cached.commits.isNotEmpty() && !forceRefresh && pegRev != null) {
                finalCommits = seedCommits
            } else {
                val range = if (pegRev != null) "$pegRev:1" else null
                fetched = SvnCliService.fetchLog(
                    targetUrlOrPath = targetUrl,
                    revisionRange = range,
                    limit = initialLimit,
                    pegRevision = pegRev,
                    workDir = workDir,
                    activeProcess = procHolder
                )
                if (!isCurrentRequest(seq)) return
                finalReachedBeginning = fetched.size < initialLimit
                finalCommits = SvnLogCache.mergeCommits(seedCommits, fetched)
            }

            if (!isCurrentRequest(seq)) return

            if (finalCommits.isNotEmpty()) {
                SvnLogCache.save(
                    SvnLogCache.CachedRepoLog(
                        targetUrl = cacheKeyUrl,
                        repoRoot = target.repoRoot,
                        highestRevision = finalCommits.maxOf { it.revision },
                        lowestRevision = finalCommits.minOf { it.revision },
                        reachedBeginning = finalReachedBeginning,
                        commits = finalCommits
                    )
                )
            }

            SwingUtilities.invokeLater {
                if (!isCurrentRequest(seq)) return@invokeLater
                allCommits = finalCommits
                reachedBeginning = finalReachedBeginning
                clearError()
                onCommitsUpdated(
                    showLoadingMessage = null,
                    transientNotice = fallbackNotice
                )
            }
        } catch (ex: Exception) {
            SwingUtilities.invokeLater {
                if (!isCurrentRequest(seq)) return@invokeLater
                if (allCommits.isEmpty() && rollbackState != null) {
                    activeBranch = rollbackState.branch
                    allCommits = rollbackState.commits
                    reachedBeginning = rollbackState.reachedBeginning
                    filterBar.setActiveBranch(rollbackState.branch)
                    updateTabTitle()
                    onCommitsUpdated(showLoadingMessage = null)
                } else {
                    setLoading(false, if (allCommits.isNotEmpty()) message("status.sync.failed") else message("status.load.failed"))
                }
                showError(message("status.fetch.error", ex.message ?: ""))
            }
        }
    }

    private fun refreshIncremental() {
        val target = activeBranch ?: return
        if (isFetchingUi) return
        val (seq, procHolder) = startNewRequest()
        val snapshotCommits = allCommits
        val snapshotBeginning = reachedBeginning
        val capturedPegRev = scopedPegRevision
        val isPreciseScope = scopedSubPath.isNotBlank() || scopedRepoRelativePath.isNotBlank()

        clearError()
        setLoading(true, message("status.refreshing"))
        AppExecutorUtil.getAppExecutorService().execute {
            if (!isCurrentRequest(seq)) return@execute
            fetchAndCommitTargetLog(
                seq = seq,
                procHolder = procHolder,
                target = target,
                pegRev = capturedPegRev,
                isPreciseScope = isPreciseScope,
                baseCommits = snapshotCommits,
                baseReachedBeginning = snapshotBeginning,
                forceRefresh = false,
                fallbackNotice = null,
                rollbackState = null
            )
        }
    }

    private fun loadOlderCommits() {
        val target = activeBranch ?: return
        if (isFetchingUi) return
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

        val (seq, procHolder) = startNewRequest()
        val snapshotCommits = allCommits
        val snapshotBeginning = reachedBeginning
        val capturedPegRev = scopedPegRevision
        val batch = SvnLogSettings.getInstance().state.loadMoreBatchSize
        val workDir = target.workingCopy?.localPath?.let { File(it) }

        clearError()
        setLoading(true, message("status.loading.older", batch.toString(), (lowestRev - 1).toString()))

        AppExecutorUtil.getAppExecutorService().execute {
            if (!isCurrentRequest(seq)) return@execute
            try {
                val older = try {
                    SvnCliService.fetchLog(
                        targetUrlOrPath = target.url,
                        revisionRange = "${lowestRev - 1}:1",
                        limit = batch,
                        pegRevision = capturedPegRev,
                        workDir = workDir,
                        activeProcess = procHolder
                    )
                } catch (ex: Exception) {
                    val msg = ex.message.orEmpty()
                    if (msg.contains("E195012") || msg.contains("E160006")) emptyList() else throw ex
                }
                if (!isCurrentRequest(seq)) return@execute

                val finalBeginning = snapshotBeginning || older.size < batch
                val merged = SvnLogCache.mergeCommits(snapshotCommits, older)

                val cacheKeyUrl = if (capturedPegRev != null) "${target.url}@$capturedPegRev" else target.url
                if (merged.isNotEmpty() && isCurrentRequest(seq)) {
                    SvnLogCache.save(
                        SvnLogCache.CachedRepoLog(
                            targetUrl = cacheKeyUrl,
                            repoRoot = target.repoRoot,
                            highestRevision = merged.maxOf { it.revision },
                            lowestRevision = merged.minOf { it.revision },
                            reachedBeginning = finalBeginning,
                            commits = merged
                        )
                    )
                }

                SwingUtilities.invokeLater {
                    if (!isCurrentRequest(seq)) return@invokeLater
                    val wasAscending = !newestFirst

                    allCommits = merged
                    reachedBeginning = finalBeginning
                    onCommitsUpdated(
                        showLoadingMessage = null,
                        preserveAscendingViewport = wasAscending
                    )
                }
            } catch (ex: Exception) {
                SwingUtilities.invokeLater {
                    if (!isCurrentRequest(seq)) return@invokeLater
                    setLoading(false, message("status.older.failed"))
                    showError(message("status.older.error", ex.message ?: ""))
                }
            }
        }
    }

    private fun fetchBranchesAsync(callback: (List<SvnBranchTarget>) -> Unit) {
        val wc = activeWorkingCopy
        val snapshotCommits = allCommits
        val snapshotActiveBranch = activeBranch
        if (wc == null) {
            callback(emptyList())
            return
        }
        AppExecutorUtil.getAppExecutorService().execute {
            val branches = try {
                val enriched = if (wc.url.isBlank()) SvnCliService.enrichWorkingCopyInfo(wc) else wc
                SvnCliService.discoverSiblingBranches(enriched, snapshotCommits, File(enriched.localPath))
            } catch (_: Exception) {
                snapshotActiveBranch?.let { listOf(it) } ?: emptyList()
            }
            callback(branches)
        }
    }

    private fun onCommitsUpdated(
        showLoadingMessage: String?,
        preserveAscendingViewport: Boolean = false,
        transientNotice: String? = null
    ) {
        val authors = allCommits.asSequence().map { it.author }.distinct().sorted().toList()
        filterBar.setAvailableAuthors(authors)
        val reqSeq = requestSeq.get()
        if (showLoadingMessage != null) {
            setLoading(true, showLoadingMessage)
        }
        applyFilterAndRender(
            allowAsyncRegex = true,
            preserveAscendingViewport = preserveAscendingViewport
        ) {
            if (requestSeq.get() == reqSeq) {
                if (showLoadingMessage == null) {
                    setLoading(false, null)
                    if (transientNotice != null) {
                        showTransientNotice(transientNotice)
                    }
                } else if (isFetchingUi) {
                    statusLabel.text = showLoadingMessage
                }
            }
        }
    }

    private fun applyFilterAndRender(
        allowAsyncRegex: Boolean = false,
        preserveAscendingViewport: Boolean = false,
        afterCommitEdt: (() -> Unit)? = null
    ) {
        val myFilterSeq = filterSeq.incrementAndGet()
        val filter = filterBar.getFilter()
        val snapshotCommits = allCommits
        val snapshotNewestFirst = newestFirst

        if (allowAsyncRegex && filter.useRegex && filter.query.isNotBlank() && snapshotCommits.size > 200) {
            AppExecutorUtil.getAppExecutorService().execute {
                val result = SvnFilterEngine.apply(
                    allCommits = snapshotCommits,
                    filter = filter,
                    newestFirst = snapshotNewestFirst,
                    isCancelled = { disposed.get() || filterSeq.get() != myFilterSeq }
                )
                SwingUtilities.invokeLater {
                    if (disposed.get()) return@invokeLater
                    if (filterSeq.get() == myFilterSeq) {
                        commitFilterResult(filter, result, preserveAscendingViewport)
                    }
                    afterCommitEdt?.invoke()
                }
            }
            return
        }

        val result = SvnFilterEngine.apply(snapshotCommits, filter, snapshotNewestFirst)
        commitFilterResult(filter, result, preserveAscendingViewport)
        afterCommitEdt?.invoke()
    }

    private fun commitFilterResult(
        filter: SvnLogFilter,
        result: SvnFilterEngine.FilterResult,
        preserveAscendingViewport: Boolean = false
    ) {
        val oldRowCount = commitTable.rowCount
        val oldViewPos = tableScroll.viewport.viewPosition

        lastRegexTimedOutCount = result.timedOutCount
        filterBar.setRegexError(result.regexError)
        commitTable.setHighlight(filter.query, filter.useRegex, filter.matchCase)
        commitTable.setCommits(result.commits)
        updateStatusFooter(result.commits.size)

        if (preserveAscendingViewport && !newestFirst) {
            val addedRows = (commitTable.rowCount - oldRowCount).coerceAtLeast(0)
            if (addedRows > 0) {
                val shiftY = addedRows * commitTable.rowHeight
                commitTable.doLayout()
                tableScroll.validate()
                tableScroll.viewport.viewPosition = Point(oldViewPos.x, oldViewPos.y + shiftY)
            }
        }
    }

    private fun updateStatusFooter(visibleCount: Int) {
        val total = allCommits.size
        val latestRev = allCommits.maxOfOrNull { it.revision }
        val oldestRev = allCommits.minOfOrNull { it.revision }
        val revInfo = if (latestRev != null && oldestRev != null) " \u00b7 r$oldestRev ~ r$latestRev" else ""
        val f = filterBar.getFilter()
        val hasActiveFilter = f.query.isNotBlank() || f.hasActiveAuthorFilter() || f.hasActiveDateFilter() || f.hasActivePathFilter()
        val regexIncompleteHint = if (lastRegexTimedOutCount > 0) {
            message("status.footer.regex.incomplete", lastRegexTimedOutCount.toString())
        } else {
            ""
        }
        val endHint = when {
            reachedBeginning && total > 0 -> message("status.footer.beginning")
            hasActiveFilter && !reachedBeginning && total > 0 -> message("status.footer.partial.filter")
            else -> ""
        }
        val targetHint = activeBranch?.url?.let { " \u00b7 $it" }.orEmpty()

        statusLabel.text = message("status.footer.summary", visibleCount.toString(), total.toString()) +
            revInfo + regexIncompleteHint + endHint + targetHint
        loadMoreFooterBtn.isVisible = total > 0 && !reachedBeginning
        loadMoreFooterBtn.text = message("status.btn.load.more", SvnLogSettings.getInstance().state.loadMoreBatchSize.toString())
    }

    private fun updateTabTitle() {
        val path = scopedRepoRelativePath.ifBlank { scopedSubPath.ifBlank { filterBar.getFilter().pathFilter.trim() } }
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
        isFetchingUi = loading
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
        activeProcessRef.getAndSet(null)?.getAndSet(null)?.let { proc ->
            if (proc.isAlive) proc.destroyForcibly()
        }
    }

    override fun dispose() {
        disposed.set(true)
        requestSeq.incrementAndGet()
        filterSeq.incrementAndGet()
        statusResetTimer.stop()
        cancelRunningProcess()
    }

    companion object {
        internal fun shouldTriggerScrollAutoLoad(
            newestFirst: Boolean,
            currentVal: Int,
            prevVal: Int,
            maxScroll: Int,
            bottomThreshold: Int = 48,
            topPrevMin: Int = 16,
            topThreshold: Int = 8
        ): Boolean {
            if (maxScroll <= 0) return false
            return if (newestFirst) {
                // Strictly require downward movement (currentVal > prevVal) so layout/filter height changes without user scroll do not auto-load
                currentVal >= maxScroll - bottomThreshold && currentVal > prevVal
            } else {
                prevVal > topPrevMin && currentVal <= topThreshold
            }
        }
    }
}
