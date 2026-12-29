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
    private val onNewTab: () -> Unit,
    private val onToggleSort: () -> Unit,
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
    private val pathPill = FilterPillButton(message("filter.path"), onClick = { showPathAndWcPopup() }, onClear = {
        if (scopedSubPath.isNotBlank()) {
            scopedSubPath = ""
            onClearScopedSubPath()
        } else {
            updateFilter(currentFilter.copy(pathFilter = ""))
        }
    })

    private val refreshBtn = createToolbarIconButton(AllIcons.Actions.Refresh, message("toolbar.refresh.tooltip")) { onRefresh() }
    private val loadMoreBtn = createToolbarIconButton(AllIcons.Actions.Download, message("toolbar.load.more.tooltip", SvnLogSettings.getInstance().state.loadMoreBatchSize)) { onLoadMore() }
    private val newTabBtn = createToolbarIconButton(AllIcons.General.Add, message("toolbar.new.tab.tooltip")) { onNewTab() }
    private val sortBtn = createToolbarIconButton(AllIcons.ObjectBrowser.SortByType, message("toolbar.sort.tooltip")) { onToggleSort() }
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
            add(branchPill)
            add(userPill)
            add(datePill)
            add(pathPill)
        }

        val rightPanel = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
            isOpaque = false
            add(newTabBtn)
            add(refreshBtn)
            add(loadMoreBtn)
            add(sortBtn)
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

        // Path pill
        val subPath = currentFilter.pathFilter.trim()
        val wcName = activeWorkingCopy?.displayName.orEmpty()
        when {
            scopedSubPath.isNotEmpty() -> {
                val shortScoped = scopedSubPath.substringAfterLast('/').ifEmpty { scopedSubPath }
                val label = if (shortScoped.length > 26) "...${shortScoped.takeLast(23)}" else shortScoped
                pathPill.setState(message("filter.path.precise.prefix", label), active = true, showClear = true)
                pathPill.toolTipText = message("filter.path.precise.tooltip", scopedSubPath)
            }
            subPath.isNotEmpty() -> {
                val shortPath = if (subPath.length > 28) "...${subPath.takeLast(25)}" else subPath
                pathPill.setState(message("filter.path.prefix", shortPath), active = true, showClear = true)
                pathPill.toolTipText = message("filter.path.tooltip.subpath", wcName, subPath)
            }
            wcName.isNotEmpty() -> {
                val shortWc = if (wcName.length > 28) "...${wcName.takeLast(25)}" else wcName
                pathPill.setState(message("filter.path.prefix", shortWc), active = true, showClear = false)
                pathPill.toolTipText = message("filter.path.tooltip.wc", activeWorkingCopy?.localPath ?: "", activeWorkingCopy?.url ?: "")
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
        val items = mutableListOf<Any>()
        items.addAll(branches)
        items.add(message("filter.branch.custom"))

        val popup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(items)
            .setTitle(message("filter.branch.popup.title"))
            .setNamerForFiltering { item ->
                when (item) {
                    is SvnBranchTarget -> "${item.displayName} ${item.url}"
                    else -> item.toString()
                }
            }
            .setRenderer(object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean
                ): Component {
                    val comp = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                    comp.border = JBUI.Borders.empty(4, 8)
                    if (value is SvnBranchTarget) {
                        comp.icon = AllIcons.Vcs.Branch
                        comp.text = if (value.isCurrentWorkingCopy) "${value.displayName}  ${message("filter.branch.current.suffix")}" else value.displayName
                        comp.toolTipText = value.url
                    } else {
                        comp.icon = AllIcons.General.Add
                        comp.text = value.toString()
                    }
                    return comp
                }
            })
            .setItemChosenCallback { chosen ->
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
            .createPopup()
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

    private fun showPathAndWcPopup() {
        val panel = JPanel(BorderLayout(0, 8)).apply {
            border = JBUI.Borders.empty(8)
            preferredSize = Dimension(JBUI.scale(380), JBUI.scale(360))
        }

        val subPathField = JBTextField(currentFilter.pathFilter).apply {
            emptyText.text = message("filter.path.subpath.placeholder")
        }
        val applyPathBtn = JButton(message("filter.path.subpath.apply")).apply {
            addActionListener {
                updateFilter(currentFilter.copy(pathFilter = subPathField.text.trim()))
            }
        }
        val topRow = JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            add(JBLabel(message("filter.path.subpath.label")), BorderLayout.WEST)
            add(subPathField, BorderLayout.CENTER)
            add(applyPathBtn, BorderLayout.EAST)
        }

        val wcSearch = SearchTextField(false).apply {
            textEditor.emptyText.text = message("filter.path.wc.search.placeholder", availableWorkingCopies.size)
        }
        val listModel = DefaultListModel<SvnWorkingCopy>()
        fun refillWcList(keyword: String) {
            listModel.clear()
            val kw = keyword.trim().lowercase()
            for (wc in availableWorkingCopies) {
                if (kw.isEmpty() || wc.displayName.lowercase().contains(kw) || wc.localPath.lowercase().contains(kw)) {
                    listModel.addElement(wc)
                }
            }
        }
        refillWcList("")

        val wcList = JBList(listModel).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean
                ): Component {
                    val comp = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                    comp.border = JBUI.Borders.empty(4, 8)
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

        wcSearch.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = refillWcList(wcSearch.text)
            override fun removeUpdate(e: DocumentEvent?) = refillWcList(wcSearch.text)
            override fun changedUpdate(e: DocumentEvent?) = refillWcList(wcSearch.text)
        })

        val centerPanel = JPanel(BorderLayout(0, 4)).apply {
            isOpaque = false
            add(wcSearch, BorderLayout.NORTH)
            add(JBScrollPane(wcList), BorderLayout.CENTER)
        }

        panel.add(topRow, BorderLayout.NORTH)
        panel.add(centerPanel, BorderLayout.CENTER)

        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, wcSearch.textEditor)
            .setTitle(message("filter.path.popup.title"))
            .setFocusable(true)
            .setRequestFocus(true)
            .createPopup()

        subPathField.addActionListener {
            updateFilter(currentFilter.copy(pathFilter = subPathField.text.trim()))
            popup.cancel()
        }

        wcList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val selected = wcList.selectedValue ?: return
                if (e.clickCount >= 1) {
                    popup.cancel()
                    onWorkingCopySelected(selected)
                }
            }
        })

        popup.show(RelativePoint.getSouthWestOf(pathPill))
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
