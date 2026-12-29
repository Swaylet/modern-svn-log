package com.svnmodernlog.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.svnmodernlog.core.SvnDiffHelper
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.SvnChangedPath
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.model.SvnWorkingCopy
import com.svnmodernlog.settings.SvnLogSettings
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeSelectionModel

class SvnCommitDetailsPanel(
    private val project: Project,
    private val onFilterByPath: (String) -> Unit,
    private val onOpenPreciseFileHistory: (String) -> Unit,
    private val onCompareTwoCommits: (SvnCommit, SvnCommit) -> Unit,
    private val onStatusNotice: (String) -> Unit
) : JPanel(BorderLayout()) {

    private var selectedCommits: List<SvnCommit> = emptyList()
    private var displayedPaths: List<Pair<SvnCommit, SvnChangedPath>> = emptyList()
    private var currentRepoRoot: String = ""
    private var currentWorkingCopy: SvnWorkingCopy? = null
    private var showAsTree: Boolean = SvnLogSettings.getInstance().state.showFilesAsTree

    private val filesHeaderLabel = JBLabel(message("details.files.title")).apply {
        font = JBFont.regular().asBold()
    }

    private val treeToggleBtn = FlatHoverButton(
        text = null,
        icon = AllIcons.Actions.ShowAsTree,
        tooltip = message("details.btn.tree.on.tooltip")
    ) {
        showAsTree = !showAsTree
        SvnLogSettings.getInstance().state.showFilesAsTree = showAsTree
        updateTreeToggleVisual()
        rebuildFilesView()
    }

    private val copyListBtn = FlatHoverButton(
        text = null,
        icon = AllIcons.Actions.Copy,
        tooltip = message("details.btn.copy.list.tooltip")
    ) {
        copyChangedFileList()
    }

    private val diffAllBtn = FlatHoverButton(
        text = message("details.btn.diff.all"),
        icon = AllIcons.Actions.Diff,
        tooltip = message("details.btn.diff.all.tooltip")
    ) {
        when (selectedCommits.size) {
            1 -> SvnDiffHelper.showCommitAllFilesDiff(project, selectedCommits[0], currentRepoRoot, currentWorkingCopy)
            2 -> onCompareTwoCommits(selectedCommits[0], selectedCommits[1])
            else -> selectedCommits.firstOrNull()?.let {
                SvnDiffHelper.showCommitAllFilesDiff(project, it, currentRepoRoot, currentWorkingCopy)
            }
        }
    }

    private val fileSearchField = SearchTextField(false).apply {
        textEditor.emptyText.text = message("details.files.filter.placeholder")
        isVisible = false
    }

    private val fileListModel = DefaultListModel<Pair<SvnCommit, SvnChangedPath>>()
    private val fileList = JBList(fileListModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.text = message("details.files.empty")
        cellRenderer = ChangedPathListRenderer()
    }

    private val treeRoot = DefaultMutableTreeNode("root")
    private val treeModel = DefaultTreeModel(treeRoot)
    private val fileTree = Tree(treeModel).apply {
        isRootVisible = false
        showsRootHandles = true
        selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        emptyText.text = message("details.files.empty")
        cellRenderer = ChangedPathTreeRenderer()
    }

    private val cardLayout = CardLayout()
    private val viewCards = JPanel(cardLayout).apply {
        add(JBScrollPane(fileList).apply { border = JBUI.Borders.empty() }, CARD_FLAT)
        add(JBScrollPane(fileTree).apply { border = JBUI.Borders.empty() }, CARD_TREE)
    }

    private val metaHeaderLabel = JBLabel(" ").apply {
        font = JBFont.small()
        foreground = JBColor.GRAY
        border = JBUI.Borders.empty(6, 10, 4, 10)
    }

    private val messageArea = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = JBFont.regular()
        border = JBUI.Borders.empty(4, 10, 10, 10)
        background = JBColor.namedColor("EditorPane.background", UIManager.getColor("Panel.background"))
    }

    init {
        val actionsBox = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(2), 0)).apply {
            isOpaque = false
            add(treeToggleBtn)
            add(copyListBtn)
            add(diffAllBtn)
        }

        val topHeader = JPanel(BorderLayout()).apply {
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border()),
                JBUI.Borders.empty(3, 10, 3, 6)
            )
            add(filesHeaderLabel, BorderLayout.WEST)
            add(actionsBox, BorderLayout.EAST)
        }

        val filesNorth = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(topHeader)
            add(JPanel(BorderLayout()).apply {
                border = JBUI.Borders.empty(4, 8, 2, 8)
                add(fileSearchField, BorderLayout.CENTER)
                isOpaque = false
            })
        }

        val filesPanel = JPanel(BorderLayout()).apply {
            add(filesNorth, BorderLayout.NORTH)
            add(viewCards, BorderLayout.CENTER)
        }

        val detailsPanel = JPanel(BorderLayout()).apply {
            add(metaHeaderLabel, BorderLayout.NORTH)
            add(JBScrollPane(messageArea).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }

        val splitter = OnePixelSplitter(true, 0.64f).apply {
            firstComponent = filesPanel
            secondComponent = detailsPanel
        }
        add(splitter, BorderLayout.CENTER)

        fileSearchField.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = rebuildFilesView()
            override fun removeUpdate(e: DocumentEvent?) = rebuildFilesView()
            override fun changedUpdate(e: DocumentEvent?) = rebuildFilesView()
        })

        // List interactions
        fileList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    openSelectedFileDiff()
                }
            }
            override fun mousePressed(e: MouseEvent) = maybeShowListPopup(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowListPopup(e)
        })
        fileList.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER || (e.keyCode == KeyEvent.VK_D && e.isControlDown)) {
                    e.consume()
                    openSelectedFileDiff()
                }
            }
        })

        // Tree interactions
        fileTree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    val item = getSelectedTreeFile()
                    if (item != null) {
                        SvnDiffHelper.showSingleFileDiff(project, item.first, item.second, currentRepoRoot, currentWorkingCopy)
                    }
                }
            }
            override fun mousePressed(e: MouseEvent) = maybeShowTreePopup(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowTreePopup(e)
        })
        fileTree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER || (e.keyCode == KeyEvent.VK_D && e.isControlDown)) {
                    val item = getSelectedTreeFile() ?: return
                    e.consume()
                    SvnDiffHelper.showSingleFileDiff(project, item.first, item.second, currentRepoRoot, currentWorkingCopy)
                }
            }
        })

        updateTreeToggleVisual()
        diffAllBtn.isEnabled = false
        copyListBtn.isEnabled = false
    }

    fun showCommits(commits: List<SvnCommit>, repoRoot: String, workingCopy: SvnWorkingCopy?) {
        selectedCommits = commits
        currentRepoRoot = repoRoot
        currentWorkingCopy = workingCopy

        if (commits.isEmpty()) {
            displayedPaths = emptyList()
            filesHeaderLabel.text = message("details.files.title")
            diffAllBtn.setLabelText(message("details.btn.diff.all"))
            diffAllBtn.isEnabled = false
            copyListBtn.isEnabled = false
            fileSearchField.isVisible = false
            metaHeaderLabel.text = message("details.meta.none")
            messageArea.text = ""
            rebuildFilesView()
            return
        }

        if (commits.size == 1) {
            val c = commits.first()
            displayedPaths = c.changedPaths.map { c to it }
            filesHeaderLabel.text = message("details.files.count", displayedPaths.size)
            diffAllBtn.setLabelText(message("details.btn.diff.all"))
            diffAllBtn.isEnabled = c.changedPaths.any { it.kind != "dir" }
            metaHeaderLabel.text = "r${c.revision}  \u00b7  ${c.author}  \u00b7  ${c.formattedFullDate()}"
            messageArea.text = c.message.trim().ifEmpty { message("table.no.message") }
        } else {
            val sortedNewest = commits.sortedByDescending { it.revision }
            val uniqueMap = LinkedHashMap<String, Pair<SvnCommit, SvnChangedPath>>()
            for (c in sortedNewest) {
                for (cp in c.changedPaths) {
                    if (cp.path !in uniqueMap) {
                        uniqueMap[cp.path] = c to cp
                    }
                }
            }
            displayedPaths = uniqueMap.values.toList()
            filesHeaderLabel.text = message("details.files.multi.count", commits.size, displayedPaths.size)
            if (commits.size == 2) {
                diffAllBtn.setLabelText(message("details.btn.compare.two"))
                diffAllBtn.isEnabled = true
            } else {
                diffAllBtn.setLabelText(message("details.btn.diff.all"))
                diffAllBtn.isEnabled = displayedPaths.any { it.second.kind != "dir" }
            }
            val revRange = "r${sortedNewest.last().revision} ~ r${sortedNewest.first().revision}"
            metaHeaderLabel.text = message("details.meta.multi", commits.size, revRange)
            messageArea.text = sortedNewest.joinToString("\n\n") { c ->
                "r${c.revision} \u00b7 ${c.author} \u00b7 ${c.formattedDate()}\n${c.firstLineMessage}"
            }
        }

        copyListBtn.isEnabled = displayedPaths.isNotEmpty()
        fileSearchField.isVisible = displayedPaths.size > 6
        if (!fileSearchField.isVisible && fileSearchField.text.isNotEmpty()) {
            fileSearchField.text = ""
        }
        messageArea.caretPosition = 0
        rebuildFilesView()
    }

    private fun updateTreeToggleVisual() {
        treeToggleBtn.setToggled(showAsTree)
        treeToggleBtn.toolTipText = if (showAsTree) message("details.btn.tree.on.tooltip") else message("details.btn.tree.off.tooltip")
        cardLayout.show(viewCards, if (showAsTree) CARD_TREE else CARD_FLAT)
    }

    private fun stripWorkingCopyPrefix(repoPath: String): String {
        val prefix = currentWorkingCopy?.repoRelativePrefix?.trimEnd('/').orEmpty()
        if (prefix.isNotEmpty()) {
            if (repoPath == prefix) return ""
            if (repoPath.startsWith("$prefix/")) return repoPath.removePrefix("$prefix/")
        }
        return repoPath.trimStart('/')
    }

    private fun rebuildFilesView() {
        val kw = fileSearchField.text.trim().lowercase()
        val filtered = if (kw.isEmpty()) {
            displayedPaths
        } else {
            displayedPaths.filter { (_, cp) -> cp.path.lowercase().contains(kw) }
        }

        // Rebuild flat list
        fileListModel.clear()
        for (item in filtered) {
            fileListModel.addElement(item)
        }

        // Rebuild compact directory tree
        treeRoot.removeAllChildren()
        if (filtered.isNotEmpty()) {
            val dirNodes = LinkedHashMap<String, DefaultMutableTreeNode>()
            for (item in filtered) {
                val rel = stripWorkingCopyPrefix(item.second.path).ifEmpty { item.second.fileName.ifEmpty { item.second.path } }
                val parts = rel.split('/').filter { it.isNotEmpty() }
                if (parts.isEmpty()) continue

                var parentNode = treeRoot
                var currentPath = ""
                for (i in 0 until parts.size - 1) {
                    val seg = parts[i]
                    currentPath = if (currentPath.isEmpty()) seg else "$currentPath/$seg"
                    var dirNode = dirNodes[currentPath]
                    if (dirNode == null) {
                        dirNode = DefaultMutableTreeNode(FolderNodeData(seg))
                        dirNodes[currentPath] = dirNode
                        parentNode.add(dirNode)
                    }
                    parentNode = dirNode
                }
                parentNode.add(DefaultMutableTreeNode(FileNodeData(item.first, item.second, parts.last())))
            }
            compactSingleChildFolders(treeRoot)
        }
        treeModel.reload()
        expandAllTreeNodes()
        cardLayout.show(viewCards, if (showAsTree) CARD_TREE else CARD_FLAT)
    }

    /**
     * Collapses chains of single-child folder nodes (e.g. `src` -> `main` -> `java` -> `payment/router/bo`)
     * into a single compact node `src/main/java/payment/router/bo`, just like IntelliJ Git Log.
     */
    private fun compactSingleChildFolders(node: DefaultMutableTreeNode) {
        var i = 0
        while (i < node.childCount) {
            val child = node.getChildAt(i) as DefaultMutableTreeNode
            val childData = child.userObject
            if (childData is FolderNodeData) {
                while (child.childCount == 1) {
                    val onlyGrandChild = child.getChildAt(0) as DefaultMutableTreeNode
                    val grandData = onlyGrandChild.userObject as? FolderNodeData ?: break
                    childData.label = "${childData.label}/${grandData.label}"
                    child.remove(0)
                    val grandchildren = (0 until onlyGrandChild.childCount).map { onlyGrandChild.getChildAt(it) as DefaultMutableTreeNode }
                    for (gc in grandchildren) {
                        child.add(gc)
                    }
                }
                compactSingleChildFolders(child)
            }
            i++
        }
    }

    private fun expandAllTreeNodes() {
        var row = 0
        while (row < fileTree.rowCount) {
            fileTree.expandRow(row)
            row++
        }
    }

    private fun copyChangedFileList() {
        val filePaths = displayedPaths
            .filter { it.second.kind != "dir" }
            .map { stripWorkingCopyPrefix(it.second.path).ifEmpty { it.second.path } }
            .distinct()
            .sorted()
        if (filePaths.isEmpty()) return
        CopyPasteManager.getInstance().setContents(StringSelection(filePaths.joinToString("\n")))
        onStatusNotice(message("details.copied.files", filePaths.size))
    }

    private fun getSelectedTreeFile(): Pair<SvnCommit, SvnChangedPath>? {
        val node = fileTree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return null
        val data = node.userObject as? FileNodeData ?: return null
        return data.commit to data.changedPath
    }

    private fun openSelectedFileDiff() {
        val selected = fileList.selectedValue ?: return
        SvnDiffHelper.showSingleFileDiff(project, selected.first, selected.second, currentRepoRoot, currentWorkingCopy)
    }

    private fun maybeShowListPopup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val idx = fileList.locationToIndex(e.point)
        if (idx >= 0) fileList.selectedIndex = idx
        val selected = fileList.selectedValue ?: return
        showFileContextMenu(e, fileList, selected.first, selected.second)
    }

    private fun maybeShowTreePopup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val path = fileTree.getPathForLocation(e.x, e.y) ?: return
        fileTree.selectionPath = path
        val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return
        val data = node.userObject as? FileNodeData ?: return
        showFileContextMenu(e, fileTree, data.commit, data.changedPath)
    }

    private fun showFileContextMenu(
        e: MouseEvent,
        targetComp: JComponent,
        commit: SvnCommit,
        cp: SvnChangedPath
    ) {
        val localFile = SvnDiffHelper.resolveLocalFile(cp, currentWorkingCopy)
        val relPath = stripWorkingCopyPrefix(cp.path)

        val group = DefaultActionGroup().apply {
            add(object : DumbAwareAction(message("details.menu.show.diff"), message("details.menu.show.diff.desc"), AllIcons.Actions.Diff) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(ev: AnActionEvent) {
                    ev.presentation.isEnabled = cp.kind != "dir"
                }
                override fun actionPerformed(ev: AnActionEvent) {
                    SvnDiffHelper.showSingleFileDiff(project, commit, cp, currentRepoRoot, currentWorkingCopy)
                }
            })
            add(object : DumbAwareAction(message("details.menu.compare.local"), null, AllIcons.Actions.DiffWithClipboard) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(ev: AnActionEvent) {
                    ev.presentation.isEnabled = cp.kind != "dir" && currentWorkingCopy != null
                }
                override fun actionPerformed(ev: AnActionEvent) {
                    SvnDiffHelper.compareWithLocalFile(project, commit, cp, currentRepoRoot, currentWorkingCopy)
                }
            })
            add(object : DumbAwareAction(message("details.menu.open.revision", commit.revision), null, AllIcons.Actions.Preview) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(ev: AnActionEvent) {
                    ev.presentation.isEnabled = cp.kind != "dir" && cp.action != "D"
                }
                override fun actionPerformed(ev: AnActionEvent) {
                    SvnDiffHelper.openFileAtRevision(project, commit, cp, currentRepoRoot, currentWorkingCopy)
                }
            })
            add(object : DumbAwareAction(message("details.menu.jump.local"), null, AllIcons.General.Locate) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(ev: AnActionEvent) {
                    ev.presentation.isEnabled = localFile != null && localFile.isFile
                }
                override fun actionPerformed(ev: AnActionEvent) {
                    val vf = localFile?.let { LocalFileSystem.getInstance().refreshAndFindFileByIoFile(it) }
                    if (vf != null) {
                        OpenFileDescriptor(project, vf).navigate(true)
                    }
                }
            })
            addSeparator()
            add(object : DumbAwareAction(message("details.menu.precise.history"), message("details.menu.precise.history.desc"), AllIcons.Vcs.History) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(ev: AnActionEvent) {
                    ev.presentation.isEnabled = relPath.isNotBlank()
                }
                override fun actionPerformed(ev: AnActionEvent) {
                    onOpenPreciseFileHistory(relPath)
                }
            })
            add(object : DumbAwareAction(message("details.menu.filter.path"), null, AllIcons.General.Filter) {
                override fun actionPerformed(ev: AnActionEvent) {
                    onFilterByPath(relPath.ifBlank { cp.path })
                }
            })
            addSeparator()
            add(object : DumbAwareAction(message("details.menu.copy.rel.path"), null, AllIcons.Actions.Copy) {
                override fun actionPerformed(ev: AnActionEvent) {
                    CopyPasteManager.getInstance().setContents(StringSelection(relPath.ifBlank { cp.path }))
                    onStatusNotice(message("details.copied.path", relPath.ifBlank { cp.path }))
                }
            })
            add(object : DumbAwareAction(message("details.menu.copy.full.path"), null, AllIcons.Actions.Copy) {
                override fun actionPerformed(ev: AnActionEvent) {
                    CopyPasteManager.getInstance().setContents(StringSelection(cp.path))
                    onStatusNotice(message("details.copied.path", cp.path))
                }
            })
        }
        val popupMenu = ActionManager.getInstance().createActionPopupMenu("ModernSvnLog.ChangedFiles", group)
        popupMenu.setTargetComponent(targetComp)
        popupMenu.component.show(e.component, e.x, e.y)
    }

    private data class FolderNodeData(var label: String)
    private data class FileNodeData(val commit: SvnCommit, val changedPath: SvnChangedPath, val displayName: String)

    private fun actionColor(action: String): Color = when (action) {
        "A" -> JBColor(Color(0x2E7D32), Color(0x6AAB73))
        "D" -> JBColor(Color(0xC62828), Color(0xF75464))
        "R" -> JBColor(Color(0x7B1FA2), Color(0xC77DBB))
        else -> JBColor(Color(0x1565C0), Color(0x548AF7))
    }

    private inner class ChangedPathTreeRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree,
            value: Any?,
            selected: Boolean,
            expanded: Boolean,
            leaf: Boolean,
            row: Int,
            hasFocus: Boolean
        ) {
            val node = value as? DefaultMutableTreeNode ?: return
            when (val data = node.userObject) {
                is FolderNodeData -> {
                    icon = AllIcons.Nodes.Folder
                    append(data.label, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                }
                is FileNodeData -> {
                    val cp = data.changedPath
                    icon = if (cp.kind == "dir") {
                        AllIcons.Nodes.Folder
                    } else {
                        FileTypeManager.getInstance().getFileTypeByFileName(cp.fileName).icon
                    }
                    val color = actionColor(cp.action)
                    append(data.displayName, SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, color))
                    append("  ${cp.action}", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, color))
                    if (!cp.copyFromPath.isNullOrBlank() && cp.copyFromRev != null) {
                        append("  ← ${cp.copyFromPath} @ r${cp.copyFromRev}", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
                    }
                    toolTipText = "${cp.action}  ${cp.path}"
                }
            }
        }
    }

    private inner class ChangedPathListRenderer : JPanel(BorderLayout(JBUI.scale(6), 0)), ListCellRenderer<Pair<SvnCommit, SvnChangedPath>> {

        private val actionBadge = JLabel().apply {
            font = Font(Font.MONOSPACED, Font.BOLD, JBFont.small().size)
            preferredSize = Dimension(JBUI.scale(16), JBUI.scale(18))
            horizontalAlignment = SwingConstants.CENTER
        }
        private val fileLabel = JLabel().apply {
            font = JBFont.regular()
        }
        private val dirLabel = JLabel().apply {
            font = JBFont.small()
        }

        init {
            isOpaque = true
            border = JBUI.Borders.empty(3, 8)
            val textRow = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(fileLabel)
                add(dirLabel)
            }
            add(actionBadge, BorderLayout.WEST)
            add(textRow, BorderLayout.CENTER)
        }

        override fun getListCellRendererComponent(
            list: JList<out Pair<SvnCommit, SvnChangedPath>>,
            value: Pair<SvnCommit, SvnChangedPath>,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean
        ): Component {
            val cp = value.second
            background = if (isSelected) list.selectionBackground else list.background
            val fg = if (isSelected) list.selectionForeground else list.foreground
            val statusColor = actionColor(cp.action)

            actionBadge.text = cp.action
            actionBadge.foreground = if (isSelected) fg else statusColor

            fileLabel.icon = if (cp.kind == "dir") {
                AllIcons.Nodes.Folder
            } else {
                FileTypeManager.getInstance().getFileTypeByFileName(cp.fileName).icon
            }
            fileLabel.text = cp.fileName.ifEmpty { cp.path }
            fileLabel.foreground = if (isSelected) fg else statusColor

            val stripped = stripWorkingCopyPrefix(cp.path)
            val parentRel = stripped.substringBeforeLast('/', "")
            val copyHint = if (!cp.copyFromPath.isNullOrBlank() && cp.copyFromRev != null) {
                "  ← ${cp.copyFromPath} @ r${cp.copyFromRev}"
            } else ""
            dirLabel.text = parentRel + copyHint
            dirLabel.foreground = if (isSelected) fg else JBColor.GRAY
            toolTipText = "${cp.action}  ${cp.path}$copyHint"

            return this
        }
    }

    private class FlatHoverButton(
        text: String?,
        icon: Icon,
        tooltip: String,
        private val onClick: () -> Unit
    ) : JPanel() {

        private var hovered = false
        private var toggled = false
        private var enabledState = true
        private val iconLabel = JBLabel(icon).apply { alignmentY = Component.CENTER_ALIGNMENT }
        private val textLabel = if (text != null) JBLabel(text).apply {
            font = JBFont.small()
            border = JBUI.Borders.emptyLeft(4)
            alignmentY = Component.CENTER_ALIGNMENT
        } else null

        init {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            toolTipText = tooltip
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            border = if (text != null) JBUI.Borders.empty(3, 8) else JBUI.Borders.empty(4, 5)
            add(iconLabel)
            textLabel?.let { add(it) }

            val listener = object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (enabledState) onClick()
                }
                override fun mouseEntered(e: MouseEvent) {
                    if (enabledState) { hovered = true; repaint() }
                }
                override fun mouseExited(e: MouseEvent) {
                    hovered = false; repaint()
                }
            }
            addMouseListener(listener)
            iconLabel.addMouseListener(listener)
            textLabel?.addMouseListener(listener)
        }

        fun setLabelText(newText: String) {
            textLabel?.text = newText
            revalidate()
            repaint()
        }

        fun setToggled(value: Boolean) {
            toggled = value
            repaint()
        }

        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            enabledState = enabled
            iconLabel.isEnabled = enabled
            textLabel?.isEnabled = enabled
            cursor = if (enabled) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(6)
            when {
                toggled && enabledState -> {
                    g2.color = JBColor(Color(0xEDF3FF), Color(0x25324D))
                    g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    g2.color = JBColor(Color(0xB9D0FA), Color(0x3D5A99))
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
                hovered && enabledState -> {
                    g2.color = JBColor(Color(0xECEDF0), Color(0x383B40))
                    g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
            }
            g2.dispose()
            super.paintComponent(g)
        }
    }

    companion object {
        private const val CARD_FLAT = "flat"
        private const val CARD_TREE = "tree"
    }
}
