package com.svnmodernlog.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.DatePreset
import com.svnmodernlog.model.SvnBranchTarget
import com.svnmodernlog.model.SvnLogFilter
import com.svnmodernlog.model.SvnWorkingCopy
import com.svnmodernlog.settings.SvnLogConfigurable
import com.svnmodernlog.settings.SvnLogSettings
import java.awt.*
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.LocalDate
import java.time.ZoneId
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

class SvnFilterBar(
    private val project: Project,
    private val onFilterChanged: (SvnLogFilter) -> Unit,
    private val onWorkingCopySelected: (SvnWorkingCopy) -> Unit,
    private val onBranchSelected: (SvnBranchTarget) -> Unit,
    private val onRequestBranches: ((List<SvnBranchTarget>) -> Unit) -> Unit,
    private val onRefresh: () -> Unit,
    private val onLoadMore: () -> Unit,
    private val onToggleDetails: () -> Unit,
    private val onClearScopedSubPath: () -> Unit = {},
    private val onReturnFocusToTable: () -> Unit = {}
) : JPanel(BorderLayout()) {

    private var currentFilter = SvnLogFilter()
    private var availableWorkingCopies: List<SvnWorkingCopy> = emptyList()
    private var activeWorkingCopy: SvnWorkingCopy? = null
    private var activeBranch: SvnBranchTarget? = null
    private var scopedSubPath: String = ""
    private var availableAuthors: List<String> = emptyList()
    private var availablePaths: List<String> = emptyList()

    private val searchField = JBTextField().apply {
        emptyText.text = message("filter.search.placeholder")
        border = JBUI.Borders.empty(2, 4)
        preferredSize = Dimension(JBUI.scale(150), JBUI.scale(24))
    }

    private val regexToggle = createInlineToggle(".*", message("filter.search.regex.tooltip")) { selected ->
        updateFilter(currentFilter.copy(useRegex = selected))
    }
    private val caseToggle = createInlineToggle("Cc", message("filter.search.case.tooltip")) { selected ->
        updateFilter(currentFilter.copy(matchCase = selected))
    }
    private val clearSearchBtn = JBLabel(AllIcons.Actions.Close).apply {
        toolTipText = message("filter.search.clear.tooltip")
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        isVisible = false
        border = JBUI.Borders.empty(0, 2)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                searchField.text = ""
            }
        })
    }

    private val searchBoxContainer = object : JPanel(BorderLayout()) {
        var hasError: Boolean = false
        var isSearchFocused: Boolean = false
        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8)
            g2.color = JBColor.namedColor("TextField.background", JBColor.WHITE)
            g2.fillRoundRect(1, 1, width - 3, height - 3, arc, arc)
            when {
                hasError -> {
                    g2.color = JBColor(Color(0xE05252), Color(0xF75464))
                    g2.stroke = BasicStroke(1.5f)
                    g2.drawRoundRect(1, 1, width - 3, height - 3, arc, arc)
                }
                isSearchFocused -> {
                    g2.color = JBColor(Color(0xC2D8FF), Color(0x2E4B80))
                    g2.stroke = BasicStroke(2.5f)
                    g2.drawRoundRect(1, 1, width - 3, height - 3, arc, arc)
                    g2.color = JBColor(Color(0x3574F0), Color(0x548AF7))
                    g2.stroke = BasicStroke(1.2f)
                    g2.drawRoundRect(1, 1, width - 3, height - 3, arc, arc)
                }
                else -> {
                    g2.color = JBColor.border()
                    g2.stroke = BasicStroke(1f)
                    g2.drawRoundRect(1, 1, width - 3, height - 3, arc, arc)
                }
            }
            g2.dispose()
        }
    }.apply {
        isOpaque = false
        border = JBUI.Borders.empty(2, 7, 2, 5)
        preferredSize = Dimension(JBUI.scale(244), JBUI.scale(28))

        val findIcon = JBLabel(AllIcons.Actions.Find).apply {
            border = JBUI.Borders.emptyRight(4)
        }
        val rightControls = JPanel(FlowLayout(FlowLayout.RIGHT, 2, 0)).apply {
            isOpaque = false
            add(clearSearchBtn)
            add(regexToggle)
            add(caseToggle)
        }
        add(findIcon, BorderLayout.WEST)
        add(searchField, BorderLayout.CENTER)
        add(rightControls, BorderLayout.EAST)
    }

    private val branchPill = FilterPillButton(message("filter.branch"), onClick = { showBranchPopup() }, onClear = null)
    private val userPill = FilterPillButton(message("filter.user"), onClick = { showAuthorPopup() }, onClear = {
        updateFilter(currentFilter.copy(selectedAuthors = emptySet()))
    })
    private val datePill = FilterPillButton(message("filter.date"), onClick = { showDatePopup() }, onClear = {
        updateFilter(currentFilter.copy(datePreset = DatePreset.ALL, customDateFromMillis = null, customDateToMillis = null))
    })
    private val modulePill = FilterPillButton(message("filter.module"), onClick = { showModulePopup() }, onClear = null).apply {
        isVisible = false
    }
    private val pathPill = FilterPillButton(message("filter.path"), onClick = { showPathFilterPopup() }, onClear = {
        if (currentFilter.pathFilter.isNotBlank()) {
            updateFilter(currentFilter.copy(pathFilter = ""))
        } else if (scopedSubPath.isNotBlank()) {
            scopedSubPath = ""
            onClearScopedSubPath()
        }
    })

    private val refreshBtn = createToolbarIconButton(AllIcons.Actions.Refresh, message("toolbar.refresh.tooltip")) { onRefresh() }
    private val loadMoreBtn = createToolbarIconButton(
        AllIcons.Actions.Download,
        message("toolbar.load.more.tooltip", SvnLogSettings.getInstance().state.loadMoreBatchSize.toString())
    ) { onLoadMore() }
    private val detailsBtn = createToolbarIconButton(AllIcons.Actions.PreviewDetails, message("toolbar.details.tooltip")) { onToggleDetails() }
    private val settingsBtn = createToolbarIconButton(AllIcons.General.Settings, message("toolbar.settings.tooltip")) {
        ShowSettingsUtil.getInstance().showSettingsDialog(project, SvnLogConfigurable::class.java)
    }

    private val debounceTimer = Timer(90) {
        updateFilter(currentFilter.copy(query = searchField.text))
    }.apply { isRepeats = false }

    init {
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border()),
            JBUI.Borders.empty(5, 8)
        )

        val leftPanel = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(searchBoxContainer)
            add(modulePill)
            add(branchPill)
            add(userPill)
            add(datePill)
            add(pathPill)
        }

        val rightPanel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
            isOpaque = false
            add(refreshBtn)
            add(loadMoreBtn)
            add(detailsBtn)
            add(settingsBtn)
        }

        add(leftPanel, BorderLayout.WEST)
        add(rightPanel, BorderLayout.EAST)

        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = onSearchTextChanged()
            override fun removeUpdate(e: DocumentEvent?) = onSearchTextChanged()
            override fun changedUpdate(e: DocumentEvent?) = onSearchTextChanged()
        })

        searchField.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent?) {
                searchBoxContainer.isSearchFocused = true
                searchBoxContainer.repaint()
            }
            override fun focusLost(e: FocusEvent?) {
                searchBoxContainer.isSearchFocused = false
                searchBoxContainer.repaint()
            }
        })

        searchField.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ESCAPE) {
                    if (searchField.text.isNotEmpty()) {
                        searchField.text = ""
                    } else {
                        onReturnFocusToTable()
                    }
                    e.consume()
                } else if (e.keyCode == KeyEvent.VK_DOWN) {
                    onReturnFocusToTable()
                    e.consume()
                }
            }
        })

        refreshPillStates()
    }

    fun focusSearchField() {
        searchField.requestFocusInWindow()
        searchField.selectAll()
    }

    fun setScopedSubPath(subPath: String) {
        scopedSubPath = subPath.trim().trim('/')
        refreshPillStates()
    }

    private fun onSearchTextChanged() {
        clearSearchBtn.isVisible = searchField.text.isNotEmpty()
        debounceTimer.restart()
    }

    fun setWorkingCopies(wcs: List<SvnWorkingCopy>, active: SvnWorkingCopy?) {
        availableWorkingCopies = wcs
        activeWorkingCopy = active
        refreshPillStates()
    }

    fun setActiveBranch(branch: SvnBranchTarget?) {
        activeBranch = branch
        refreshPillStates()
    }

    fun setAvailableAuthors(authors: List<String>) {
        availableAuthors = authors
    }

    fun setAvailablePaths(paths: List<String>) {
        availablePaths = paths
    }

    fun setFilter(filter: SvnLogFilter, notify: Boolean = false) {
        currentFilter = filter
        if (searchField.text != filter.query) {
            searchField.text = filter.query
        }
        regexToggle.setActive(filter.useRegex)
        caseToggle.setActive(filter.matchCase)
        refreshPillStates()
        if (notify) {
            onFilterChanged(currentFilter)
        }
    }

    fun getFilter(): SvnLogFilter = currentFilter

    fun setRegexError(error: String?) {
        searchBoxContainer.hasError = error != null
        searchField.toolTipText = error
        searchBoxContainer.repaint()
    }

    fun setLoading(loading: Boolean) {
        refreshBtn.isEnabled = !loading
        loadMoreBtn.isEnabled = !loading
    }

    private fun updateFilter(newFilter: SvnLogFilter) {
        currentFilter = newFilter
        refreshPillStates()
        onFilterChanged(currentFilter)
    }

    private fun refreshPillStates() {
        // Branch pill
        val branch = activeBranch
        if (branch != null && !branch.isCurrentWorkingCopy) {
            branchPill.setState(message("filter.branch.prefix", branch.displayName), active = true, showClear = false)
        } else {
            branchPill.setState(message("filter.branch"), active = false, showClear = false)
            branchPill.toolTipText = branch?.url ?: message("filter.branch.tooltip")
        }

        // Author pill
        if (currentFilter.selectedAuthors.isEmpty()) {
            userPill.setState(message("filter.user"), active = false, showClear = false)
        } else {
            val summary = if (currentFilter.selectedAuthors.size == 1) {
                currentFilter.selectedAuthors.first()
            } else {
                "${currentFilter.selectedAuthors.first()} +${currentFilter.selectedAuthors.size - 1}"
            }
            userPill.setState(message("filter.user.prefix", summary), active = true, showClear = true)
        }

        // Date pill
        if (!currentFilter.hasActiveDateFilter()) {
            datePill.setState(message("filter.date"), active = false, showClear = false)
        } else {
            datePill.setState(message("filter.date.prefix", currentFilter.datePreset.label), active = true, showClear = true)
        }

        // Module pill (shown only when workspace has 2+ discovered SVN working copies)
        val wcName = activeWorkingCopy?.displayName.orEmpty()
        modulePill.isVisible = availableWorkingCopies.size > 1
        if (modulePill.isVisible) {
            if (wcName.isNotEmpty()) {
                val shortWc = if (wcName.length > 26) "...${wcName.takeLast(23)}" else wcName
                modulePill.setState(message("filter.module.prefix", shortWc), active = true, showClear = false)
                modulePill.toolTipText = message("filter.module.tooltip", activeWorkingCopy?.localPath ?: "", activeWorkingCopy?.url ?: "")
            } else {
                modulePill.setState(message("filter.module"), active = false, showClear = false)
                modulePill.toolTipText = message("filter.module.popup.title")
            }
        }

        // Path pill (dedicated to sub-path filtering & scoped file history)
        val subPath = currentFilter.pathFilter.trim()
        when {
            subPath.isNotEmpty() -> {
                val shortPath = if (subPath.length > 28) "...${subPath.takeLast(25)}" else subPath
                pathPill.setState(message("filter.path.prefix", shortPath), active = true, showClear = true)
                pathPill.toolTipText = message("filter.path.tooltip.subpath", wcName, subPath)
            }
            scopedSubPath.isNotEmpty() -> {
                val shortScoped = scopedSubPath.substringAfterLast('/').ifEmpty { scopedSubPath }
                val label = if (shortScoped.length > 26) "...${shortScoped.takeLast(23)}" else shortScoped
                pathPill.setState(message("filter.path.precise.prefix", label), active = true, showClear = true)
                pathPill.toolTipText = message("filter.path.precise.tooltip", scopedSubPath)
            }
            else -> {
                pathPill.setState(message("filter.path"), active = false, showClear = false)
                pathPill.toolTipText = message("filter.path.tooltip.default")
            }
        }
    }

    private fun showBranchPopup() {
        val loadingPanel = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(10, 14)
            add(JBLabel(message("filter.branch.loading")), BorderLayout.CENTER)
        }
        val loadingPopup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(loadingPanel, null)
            .createPopup()
        loadingPopup.show(RelativePoint.getSouthWestOf(branchPill))

        onRequestBranches { branches ->
            SwingUtilities.invokeLater {
                if (loadingPopup.isVisible) loadingPopup.cancel()
                showBranchListPopup(branches)
            }
        }
    }

    private fun showBranchListPopup(branches: List<SvnBranchTarget>) {
        val popupWidth = JBUI.scale(400)
        val panel = JPanel(BorderLayout(0, 6)).apply {
            border = JBUI.Borders.empty(8)
            preferredSize = Dimension(popupWidth, JBUI.scale(380))
        }

        val searchBox = SearchTextField(false).apply {
            textEditor.emptyText.text = message("filter.branch.search.placeholder", branches.size.toString())
        }

        val customSentinel = message("filter.branch.custom")
        // Pre-index lowercase displayName & url once so typing does zero per-item string allocations
        val indexedBranches = branches.map { b ->
            Triple(b, b.displayName.lowercase(), b.url.lowercase())
        }

        // Batch AbstractListModel fires at most 1-2 ListDataEvents per filter pass (instead of O(N) events
        // from DefaultListModel.addElement, which caused O(N^2) Swing layout recalculations on large branch lists).
        val listModel = object : AbstractListModel<Any>() {
            private var items: List<Any> = emptyList()

            override fun getSize(): Int = items.size
            override fun getElementAt(index: Int): Any = items[index]

            fun replaceAll(newItems: List<Any>) {
                val oldSize = items.size
                val newSize = newItems.size
                items = newItems
                when {
                    oldSize == 0 && newSize > 0 -> fireIntervalAdded(this, 0, newSize - 1)
                    oldSize > 0 && newSize == 0 -> fireIntervalRemoved(this, 0, oldSize - 1)
                    oldSize > newSize -> {
                        fireIntervalRemoved(this, newSize, oldSize - 1)
                        if (newSize > 0) fireContentsChanged(this, 0, newSize - 1)
                    }
                    newSize > oldSize -> {
                        fireIntervalAdded(this, oldSize, newSize - 1)
                        if (oldSize > 0) fireContentsChanged(this, 0, oldSize - 1)
                    }
                    newSize > 0 -> fireContentsChanged(this, 0, newSize - 1)
                }
            }
        }

        val branchList = JBList(listModel).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            // Fixed cell dimensions make JList layout O(1): only the ~14 visible rows are ever rendered
            fixedCellHeight = JBUI.scale(26)
            fixedCellWidth = popupWidth - JBUI.scale(34)
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean
                ): Component {
                    val comp = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                    comp.putClientProperty("html.disable", java.lang.Boolean.TRUE)
                    comp.border = JBUI.Borders.empty(0, 8)
                    if (value is SvnBranchTarget) {
                        comp.icon = AllIcons.Vcs.Branch
                        comp.text = if (value.isCurrentWorkingCopy) "${value.displayName}  ${message("filter.branch.current.suffix")}" else value.displayName
                        comp.toolTipText = value.url
                    } else {
                        comp.icon = AllIcons.General.Add
                        comp.text = value.toString()
                        comp.toolTipText = null
                    }
                    return comp
                }
            }
        }

        fun refillBranches(keyword: String) {
            val tokens = keyword.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val result = ArrayList<Any>(if (tokens.isEmpty()) branches.size + 1 else 64)
            if (tokens.isEmpty()) {
                result.addAll(branches)
            } else {
                for ((b, nameLower, urlLower) in indexedBranches) {
                    var allMatch = true
                    for (t in tokens) {
                        if (!nameLower.contains(t) && !urlLower.contains(t)) {
                            allMatch = false
                            break
                        }
                    }
                    if (allMatch) result.add(b)
                }
            }
            result.add(customSentinel)
            listModel.replaceAll(result)
            if (listModel.size > 0) {
                branchList.ensureIndexIsVisible(0)
            }
        }
        refillBranches("")

        val filterTimer = Timer(60) {
            refillBranches(searchBox.text)
        }.apply {
            isRepeats = false
        }

        searchBox.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = filterTimer.restart()
            override fun removeUpdate(e: DocumentEvent?) = filterTimer.restart()
            override fun changedUpdate(e: DocumentEvent?) = filterTimer.restart()
        })

        val scrollPane = JBScrollPane(branchList).apply {
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        panel.add(searchBox, BorderLayout.NORTH)
        panel.add(scrollPane, BorderLayout.CENTER)

        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, searchBox.textEditor)
            .setTitle("${message("filter.branch.popup.title")} (${branches.size})")
            .setFocusable(true)
            .setRequestFocus(true)
            .setCancelCallback {
                filterTimer.stop()
                true
            }
            .createPopup()

        fun chooseItem(chosen: Any?) {
            if (chosen == null) return
            filterTimer.stop()
            popup.cancel()
            when (chosen) {
                is SvnBranchTarget -> onBranchSelected(chosen)
                is String -> {
                    val defaultUrl = activeBranch?.url ?: activeWorkingCopy?.url.orEmpty()
                    val input = Messages.showInputDialog(
                        project,
                        message("filter.branch.custom.prompt"),
                        message("filter.branch.custom.title"),
                        null,
                        defaultUrl,
                        null
                    )?.trim()
                    if (!input.isNullOrBlank()) {
                        onBranchSelected(
                            SvnBranchTarget(
                                displayName = input.trimEnd('/').substringAfterLast('/'),
                                url = input.trimEnd('/'),
                                repoRoot = activeWorkingCopy?.repoRoot.orEmpty(),
                                workingCopy = activeWorkingCopy,
                                isCurrentWorkingCopy = false
                            )
                        )
                    }
                }
            }
        }

        branchList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount >= 1 && SwingUtilities.isLeftMouseButton(e)) {
                    val idx = branchList.locationToIndex(e.point)
                    if (idx >= 0) chooseItem(listModel.getElementAt(idx))
                }
            }
        })

        searchBox.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_DOWN -> {
                        if (filterTimer.isRunning) {
                            filterTimer.stop()
                            refillBranches(searchBox.text)
                        }
                        if (listModel.size > 0) {
                            branchList.selectedIndex = 0
                            branchList.requestFocusInWindow()
                        }
                        e.consume()
                    }
                    KeyEvent.VK_ENTER -> {
                        if (filterTimer.isRunning) {
                            filterTimer.stop()
                            refillBranches(searchBox.text)
                        }
                        if (listModel.size > 0) {
                            chooseItem(listModel.getElementAt(0))
                        }
                        e.consume()
                    }
                }
            }
        })

        branchList.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    chooseItem(branchList.selectedValue)
                    e.consume()
                }
            }
        })

        popup.show(RelativePoint.getSouthWestOf(branchPill))
    }

    private fun showAuthorPopup() {
        if (availableAuthors.isEmpty()) {
            Messages.showInfoMessage(project, message("filter.user.empty"), message("filter.user.popup.title"))
            return
        }
        val selectedSet = currentFilter.selectedAuthors.toMutableSet()
        val container = JPanel(BorderLayout(0, 6)).apply {
            border = JBUI.Borders.empty(8)
            preferredSize = Dimension(JBUI.scale(240), JBUI.scale(280))
        }

        val searchBox = SearchTextField(false).apply {
            textEditor.emptyText.text = message("filter.user.search.placeholder")
        }

        val listPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }

        fun rebuildCheckboxes(keyword: String) {
            listPanel.removeAll()
            val kw = keyword.trim().lowercase()
            for (author in availableAuthors) {
                if (kw.isNotEmpty() && !author.lowercase().contains(kw)) continue
                val cb = JBCheckBox(author, author in selectedSet).apply {
                    border = JBUI.Borders.empty(2, 4)
                    addActionListener {
                        if (isSelected) selectedSet.add(author) else selectedSet.remove(author)
                        updateFilter(currentFilter.copy(selectedAuthors = selectedSet.toSet()))
                    }
                }
                listPanel.add(cb)
            }
            listPanel.revalidate()
            listPanel.repaint()
        }

        rebuildCheckboxes("")
        searchBox.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = rebuildCheckboxes(searchBox.text)
            override fun removeUpdate(e: DocumentEvent?) = rebuildCheckboxes(searchBox.text)
            override fun changedUpdate(e: DocumentEvent?) = rebuildCheckboxes(searchBox.text)
        })

        val clearBtn = JButton(message("filter.user.clear.all")).apply {
            addActionListener {
                selectedSet.clear()
                rebuildCheckboxes(searchBox.text)
                updateFilter(currentFilter.copy(selectedAuthors = emptySet()))
            }
        }
        val footer = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply {
            isOpaque = false
            add(clearBtn)
        }

        container.add(searchBox, BorderLayout.NORTH)
        container.add(JBScrollPane(listPanel), BorderLayout.CENTER)
        container.add(footer, BorderLayout.SOUTH)

        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(container, searchBox.textEditor)
            .setTitle(message("filter.user.popup.title"))
            .setFocusable(true)
            .setRequestFocus(true)
            .createPopup()
        popup.show(RelativePoint.getSouthWestOf(userPill))
    }

    private fun showDatePopup() {
        val presets = DatePreset.entries.toList()
        val popup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(presets)
            .setTitle(message("filter.date.popup.title"))
            .setRenderer(object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean
                ): Component {
                    val comp = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                    comp.border = JBUI.Borders.empty(4, 10)
                    if (value is DatePreset) {
                        comp.text = value.label
                        comp.icon = if (value == currentFilter.datePreset) AllIcons.Actions.Checked else null
                    }
                    return comp
                }
            })
            .setItemChosenCallback { preset ->
                if (preset == DatePreset.CUSTOM) {
                    promptCustomDateRange()
                } else {
                    updateFilter(
                        currentFilter.copy(
                            datePreset = preset,
                            customDateFromMillis = null,
                            customDateToMillis = null
                        )
                    )
                }
            }
            .createPopup()
        popup.show(RelativePoint.getSouthWestOf(datePill))
    }

    private fun promptCustomDateRange() {
        val today = LocalDate.now()
        val defaultRange = "${today.minusMonths(1)} ~ $today"
        val input = Messages.showInputDialog(
            project,
            message("filter.date.custom.prompt"),
            message("filter.date.custom.title"),
            null,
            defaultRange,
            null
        )?.trim() ?: return

        val parts = input.split("~", "至", ",").map { it.trim() }
        val zone = ZoneId.systemDefault()
        try {
            val fromMillis = parts.getOrNull(0)?.takeIf { it.isNotBlank() }?.let {
                LocalDate.parse(it).atStartOfDay(zone).toInstant().toEpochMilli()
            }
            val toMillis = parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
                LocalDate.parse(it).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
            }
            updateFilter(
                currentFilter.copy(
                    datePreset = DatePreset.CUSTOM,
                    customDateFromMillis = fromMillis,
                    customDateToMillis = toMillis
                )
            )
        } catch (ex: Exception) {
            Messages.showErrorDialog(message("filter.date.custom.error"), message("plugin.title"))
        }
    }

    private fun showModulePopup() {
        val popupWidth = JBUI.scale(400)
        val panel = JPanel(BorderLayout(0, 6)).apply {
            border = JBUI.Borders.empty(8)
            preferredSize = Dimension(popupWidth, JBUI.scale(360))
        }

        val wcSearch = SearchTextField(false).apply {
            textEditor.emptyText.text = message("filter.module.search.placeholder", availableWorkingCopies.size.toString())
        }
        val indexedWcs = availableWorkingCopies.map { wc ->
            Triple(wc, wc.displayName.lowercase(), wc.localPath.lowercase())
        }

        val listModel = object : AbstractListModel<SvnWorkingCopy>() {
            private var items: List<SvnWorkingCopy> = emptyList()

            override fun getSize(): Int = items.size
            override fun getElementAt(index: Int): SvnWorkingCopy = items[index]

            fun replaceAll(newItems: List<SvnWorkingCopy>) {
                val oldSize = items.size
                val newSize = newItems.size
                items = newItems
                when {
                    oldSize == 0 && newSize > 0 -> fireIntervalAdded(this, 0, newSize - 1)
                    oldSize > 0 && newSize == 0 -> fireIntervalRemoved(this, 0, oldSize - 1)
                    oldSize > newSize -> {
                        fireIntervalRemoved(this, newSize, oldSize - 1)
                        if (newSize > 0) fireContentsChanged(this, 0, newSize - 1)
                    }
                    newSize > oldSize -> {
                        fireIntervalAdded(this, oldSize, newSize - 1)
                        if (oldSize > 0) fireContentsChanged(this, 0, oldSize - 1)
                    }
                    newSize > 0 -> fireContentsChanged(this, 0, newSize - 1)
                }
            }
        }

        val wcList = JBList(listModel).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            fixedCellHeight = JBUI.scale(26)
            fixedCellWidth = popupWidth - JBUI.scale(34)
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean
                ): Component {
                    val comp = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                    comp.putClientProperty("html.disable", java.lang.Boolean.TRUE)
                    comp.border = JBUI.Borders.empty(0, 8)
                    if (value is SvnWorkingCopy) {
                        val isCurrent = value.localPath == activeWorkingCopy?.localPath
                        comp.icon = if (isCurrent) AllIcons.Actions.Checked else AllIcons.Nodes.Module
                        comp.text = value.displayName
                        comp.toolTipText = value.localPath
                    }
                    return comp
                }
            }
        }

        fun refillWcList(keyword: String) {
            val tokens = keyword.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val result = ArrayList<SvnWorkingCopy>(if (tokens.isEmpty()) availableWorkingCopies.size else 32)
            if (tokens.isEmpty()) {
                result.addAll(availableWorkingCopies)
            } else {
                for ((wc, nameLower, pathLower) in indexedWcs) {
                    var allMatch = true
                    for (t in tokens) {
                        if (!nameLower.contains(t) && !pathLower.contains(t)) {
                            allMatch = false
                            break
                        }
                    }
                    if (allMatch) result.add(wc)
                }
            }
            listModel.replaceAll(result)
            if (listModel.size > 0) {
                wcList.ensureIndexIsVisible(0)
            }
        }
        refillWcList("")

        val filterTimer = Timer(60) {
            refillWcList(wcSearch.text)
        }.apply {
            isRepeats = false
        }

        wcSearch.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = filterTimer.restart()
            override fun removeUpdate(e: DocumentEvent?) = filterTimer.restart()
            override fun changedUpdate(e: DocumentEvent?) = filterTimer.restart()
        })

        val scrollPane = JBScrollPane(wcList).apply {
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        panel.add(wcSearch, BorderLayout.NORTH)
        panel.add(scrollPane, BorderLayout.CENTER)

        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, wcSearch.textEditor)
            .setTitle("${message("filter.module.popup.title")} (${availableWorkingCopies.size})")
            .setFocusable(true)
            .setRequestFocus(true)
            .setCancelCallback {
                filterTimer.stop()
                true
            }
            .createPopup()

        fun chooseWc(selected: SvnWorkingCopy?) {
            if (selected == null) return
            filterTimer.stop()
            popup.cancel()
            onWorkingCopySelected(selected)
        }

        wcList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount >= 1 && SwingUtilities.isLeftMouseButton(e)) {
                    val idx = wcList.locationToIndex(e.point)
                    if (idx >= 0) chooseWc(listModel.getElementAt(idx))
                }
            }
        })

        wcSearch.textEditor.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_DOWN -> {
                        if (filterTimer.isRunning) {
                            filterTimer.stop()
                            refillWcList(wcSearch.text)
                        }
                        if (listModel.size > 0) {
                            wcList.selectedIndex = 0
                            wcList.requestFocusInWindow()
                        }
                        e.consume()
                    }
                    KeyEvent.VK_ENTER -> {
                        if (filterTimer.isRunning) {
                            filterTimer.stop()
                            refillWcList(wcSearch.text)
                        }
                        if (listModel.size > 0) {
                            chooseWc(listModel.getElementAt(0))
                        }
                        e.consume()
                    }
                }
            }
        })

        wcList.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    chooseWc(wcList.selectedValue)
                    e.consume()
                }
            }
        })

        popup.show(RelativePoint.getSouthWestOf(modulePill))
    }

    private fun showPathFilterPopup() {
        val panel = JPanel(BorderLayout(0, 8)).apply {
            border = JBUI.Borders.empty(10, 12)
            preferredSize = Dimension(JBUI.scale(420), JBUI.scale(84))
        }

        val subPathField = JBTextField(currentFilter.pathFilter).apply {
            emptyText.text = message("filter.path.subpath.placeholder")
        }

        val buttonsPanel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(4), 0)).apply {
            isOpaque = false
        }
        val applyBtn = JButton(message("filter.path.subpath.apply"))
        val clearBtn = JButton(message("filter.path.subpath.clear")).apply {
            isVisible = currentFilter.pathFilter.isNotBlank()
        }
        buttonsPanel.add(applyBtn)
        buttonsPanel.add(clearBtn)

        val inputRow = JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            add(JBLabel(message("filter.path.subpath.label")), BorderLayout.WEST)
            add(subPathField, BorderLayout.CENTER)
            add(buttonsPanel, BorderLayout.EAST)
        }

        val hintLabel = JBLabel(message("filter.path.subpath.hint")).apply {
            font = JBFont.small()
            foreground = JBColor.GRAY
        }

        panel.add(inputRow, BorderLayout.NORTH)
        panel.add(hintLabel, BorderLayout.SOUTH)

        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, subPathField)
            .setTitle(message("filter.path.popup.title"))
            .setFocusable(true)
            .setRequestFocus(true)
            .createPopup()

        fun applyAndClose() {
            updateFilter(currentFilter.copy(pathFilter = subPathField.text.trim()))
            popup.cancel()
        }

        applyBtn.addActionListener { applyAndClose() }
        clearBtn.addActionListener {
            updateFilter(currentFilter.copy(pathFilter = ""))
            popup.cancel()
        }
        subPathField.addActionListener { applyAndClose() }

        popup.show(RelativePoint.getSouthWestOf(pathPill))
        SwingUtilities.invokeLater {
            subPathField.requestFocusInWindow()
            subPathField.selectAll()
        }
    }

    private fun createInlineToggle(label: String, tooltip: String, onToggle: (Boolean) -> Unit): InlineToggleLabel {
        return InlineToggleLabel(label, tooltip, onToggle)
    }

    private fun createToolbarIconButton(icon: Icon, tooltip: String, onClick: () -> Unit): JButton {
        return object : JButton(icon) {
            private var hovered = false
            init {
                toolTipText = tooltip
                isContentAreaFilled = false
                isBorderPainted = false
                isFocusPainted = false
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                preferredSize = Dimension(JBUI.scale(26), JBUI.scale(26))
                addActionListener { onClick() }
                addMouseListener(object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
                    override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
                })
            }
            override fun paintComponent(g: Graphics) {
                if (hovered && isEnabled) {
                    val g2 = g.create() as Graphics2D
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = JBColor(Color(0xECEDF0), Color(0x383B40))
                    val arc = JBUI.scale(6)
                    g2.fillRoundRect(0, 0, width, height, arc, arc)
                    g2.dispose()
                }
                super.paintComponent(g)
            }
        }
    }

    private class InlineToggleLabel(
        text: String,
        tooltip: String,
        private val onToggle: (Boolean) -> Unit
    ) : JLabel(text, CENTER) {

        private var active = false
        private var hovered = false

        init {
            font = JBFont.small().asBold()
            toolTipText = tooltip
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            preferredSize = Dimension(JBUI.scale(22), JBUI.scale(20))
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    active = !active
                    repaint()
                    onToggle(active)
                }
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }
                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }
            })
        }

        fun setActive(value: Boolean) {
            active = value
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(6)
            if (active) {
                g2.color = JBColor(Color(0xEDF3FF), Color(0x25324D))
                g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                g2.color = JBColor(Color(0xB9D0FA), Color(0x3D5A99))
                g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                foreground = JBColor(Color(0x1D5BD6), Color(0x70AEFF))
            } else {
                if (hovered) {
                    g2.color = JBColor(Color(0xEBECEF), Color(0x3B3E44))
                    g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
                foreground = JBColor.GRAY
            }
            g2.dispose()
            super.paintComponent(g)
        }
    }

    private class FilterPillButton(
        initialText: String,
        private val onClick: () -> Unit,
        private val onClear: (() -> Unit)?
    ) : JPanel() {

        private var active = false
        private var hovered = false
        private var canClear = false

        private val textLabel = JBLabel(initialText).apply {
            font = JBFont.regular()
            alignmentY = Component.CENTER_ALIGNMENT
        }
        private val arrowLabel = JBLabel(AllIcons.General.ChevronDown).apply {
            border = JBUI.Borders.emptyLeft(4)
            alignmentY = Component.CENTER_ALIGNMENT
        }
        private val clearLabel = JBLabel(AllIcons.Actions.Close).apply {
            border = JBUI.Borders.emptyLeft(4)
            alignmentY = Component.CENTER_ALIGNMENT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isVisible = false
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    e.consume()
                    onClear?.invoke()
                }
            })
        }

        init {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            border = JBUI.Borders.empty(4, 10, 4, 8)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            add(textLabel)
            add(arrowLabel)
            add(clearLabel)

            val clickListener = object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    onClick()
                }
                override fun mouseEntered(e: MouseEvent) {
                    hovered = true
                    repaint()
                }
                override fun mouseExited(e: MouseEvent) {
                    hovered = false
                    repaint()
                }
            }
            addMouseListener(clickListener)
            textLabel.addMouseListener(clickListener)
            arrowLabel.addMouseListener(clickListener)
        }

        override fun getPreferredSize(): Dimension {
            val d = super.getPreferredSize()
            return Dimension(d.width, maxOf(d.height, JBUI.scale(28)))
        }

        fun setState(label: String, active: Boolean, showClear: Boolean) {
            this.active = active
            this.canClear = showClear && onClear != null
            textLabel.text = label
            arrowLabel.isVisible = !this.canClear
            clearLabel.isVisible = this.canClear
            textLabel.foreground = JBColor.foreground()
            revalidate()
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(8)
            when {
                active -> {
                    g2.color = if (hovered) {
                        JBColor(Color(0xE3ECFF), Color(0x2C3D5E))
                    } else {
                        JBColor(Color(0xEDF3FF), Color(0x25324D))
                    }
                    g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    g2.color = JBColor(Color(0xB9D0FA), Color(0x3D5A99))
                    g2.stroke = BasicStroke(1f)
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
                hovered -> {
                    g2.color = JBColor(Color(0xECEDF0), Color(0x383B40))
                    g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
            }
            g2.dispose()
            super.paintComponent(g)
        }
    }
}
