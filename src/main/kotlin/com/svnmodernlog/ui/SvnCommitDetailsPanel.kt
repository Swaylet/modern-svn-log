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
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.svnmodernlog.core.SvnDiffHelper
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.SvnChangedPath
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.model.SvnWorkingCopy
import com.svnmodernlog.settings.SvnLogSettings
import com.svnmodernlog.util.SvnCodec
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
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

class SvnCommitDetailsPanel(
    private val project: Project,
    private val onFilterByPath: (String) -> Unit,
    private val onOpenPreciseFileHistory: (repoRelativePath: String, pegRevision: Long) -> Unit,
    private val onCompareTwoCommits: (SvnCommit, SvnCommit) -> Unit,
    private val onStatusNotice: (String) -> Unit
) : JPanel(BorderLayout()) {

    private var selectedCommits: List<SvnCommit> = emptyList()
    private var displayedPaths: List<Pair<SvnCommit, SvnChangedPath>> = emptyList()
    private var currentRepoRoot: String = ""
    private var currentActiveBranchUrl: String = ""
    private var currentWorkingCopy: SvnWorkingCopy? = null
    private var showAsTree: Boolean = SvnLogSettings.getInstance().state.showFilesAsTree

    private val filesHeaderLabel = JBLabel(message("details.files.title")).apply {
        font = JBFont.regular().asBold()
    }

    private val treeToggleBtn = FlatHoverButton(
        icon = AllIcons.Actions.ShowAsTree,
        tooltip = message("details.btn.tree.on.tooltip")
    ) {
        showAsTree = !showAsTree
        SvnLogSettings.getInstance().state.showFilesAsTree = showAsTree
        updateTreeToggleVisual()
        rebuildFilesView()
    }

    private val copyListBtn = FlatHoverButton(
        icon = AllIcons.Actions.Copy,
        tooltip = message("details.btn.copy.list.tooltip")
    ) {
        copyChangedFileList()
    }

    private val diffAllBtn = FlatHoverButton(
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

    private val fileListModel = object : AbstractListModel<Pair<SvnCommit, SvnChangedPath>>() {
        private var items: List<Pair<SvnCommit, SvnChangedPath>> = emptyList()

        override fun getSize(): Int = items.size
        override fun getElementAt(index: Int): Pair<SvnCommit, SvnChangedPath> = items[index]

        fun replaceAll(newItems: List<Pair<SvnCommit, SvnChangedPath>>) {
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
    private val fileList = JBList(fileListModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        fixedCellHeight = JBUI.scale(24)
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

        add(filesNorth, BorderLayout.NORTH)
        add(viewCards, BorderLayout.CENTER)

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

        // Tree interactions (full-row hit detection so clicking blank area on the same row works!)
        fileTree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    val path = getTreePathForFullRow(e.y) ?: return
                    fileTree.selectionPath = path
                    val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return
                    val data = node.userObject as? FileNodeData ?: return
                    SvnDiffHelper.showSingleFileDiff(project, data.commit, data.changedPath, currentRepoRoot, currentWorkingCopy)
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

    fun showCommits(
        commits: List<SvnCommit>,
        repoRoot: String,
        workingCopy: SvnWorkingCopy?,
        activeBranchUrl: String = ""
    ) {
        selectedCommits = commits
        currentRepoRoot = repoRoot
        currentActiveBranchUrl = activeBranchUrl
        currentWorkingCopy = workingCopy

        if (commits.isEmpty()) {
            displayedPaths = emptyList()
            filesHeaderLabel.text = message("details.files.title")
            diffAllBtn.toolTipText = message("details.btn.diff.all.tooltip")
            diffAllBtn.isEnabled = false
            copyListBtn.isEnabled = false
            fileSearchField.isVisible = false
            rebuildFilesView()
            return
        }

        if (commits.size == 1) {
            val c = commits.first()
            displayedPaths = c.changedPaths.map { c to it }
            filesHeaderLabel.text = message("details.files.count", displayedPaths.size.toString())
            diffAllBtn.toolTipText = message("details.btn.diff.all.tooltip")
            diffAllBtn.isEnabled = c.changedPaths.any { it.kind != "dir" }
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
            filesHeaderLabel.text = message("details.files.multi.count", commits.size.toString(), displayedPaths.size.toString())
            if (commits.size == 2) {
                diffAllBtn.toolTipText = message("details.btn.compare.two.tooltip")
                diffAllBtn.isEnabled = true
            } else {
                diffAllBtn.toolTipText = message("details.btn.diff.all.tooltip")
                diffAllBtn.isEnabled = displayedPaths.any { it.second.kind != "dir" }
            }
        }

        copyListBtn.isEnabled = displayedPaths.isNotEmpty()
        fileSearchField.isVisible = displayedPaths.size > 6
        if (!fileSearchField.isVisible && fileSearchField.text.isNotEmpty()) {
            fileSearchField.text = ""
        }
        rebuildFilesView()
    }

    private fun updateTreeToggleVisual() {
        treeToggleBtn.setToggled(showAsTree)
        treeToggleBtn.toolTipText = if (showAsTree) message("details.btn.tree.on.tooltip") else message("details.btn.tree.off.tooltip")
        cardLayout.show(viewCards, if (showAsTree) CARD_TREE else CARD_FLAT)
    }

    private fun stripWorkingCopyPrefix(repoPath: String): String {
        val cleanRoot = SvnCodec.decodePercent(currentRepoRoot.trimEnd('/'))
        val cleanBranchUrl = SvnCodec.decodePercent(currentActiveBranchUrl.trimEnd('/'))
        if (cleanRoot.isNotBlank() && cleanBranchUrl.startsWith(cleanRoot)) {
            val branchPrefix = cleanBranchUrl.removePrefix(cleanRoot).trimEnd('/')
            if (branchPrefix.isNotEmpty()) {
                if (repoPath == branchPrefix) return ""
                if (repoPath.startsWith("$branchPrefix/")) return repoPath.removePrefix("$branchPrefix/")
            }
        }
        val prefix = currentWorkingCopy?.repoRelativePrefix?.trimEnd('/').orEmpty()
        if (prefix.isNotEmpty()) {
            if (repoPath == prefix) return ""
            if (repoPath.startsWith("$prefix/")) return repoPath.removePrefix("$prefix/")
            val moduleName = prefix.substringAfterLast('/')
            if (moduleName.isNotEmpty()) {
                val marker = "/$moduleName/"
                val idx = repoPath.indexOf(marker)
                if (idx >= 0) return repoPath.substring(idx + marker.length)
            }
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

        if (!showAsTree) {
            fileListModel.replaceAll(filtered)
            cardLayout.show(viewCards, CARD_FLAT)
            return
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
        expandTreeNodesBounded(filtered.size)
        cardLayout.show(viewCards, CARD_TREE)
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

    private fun expandTreeNodesBounded(totalItems: Int) {
        if (totalItems <= 250) {
            var row = 0
            while (row < fileTree.rowCount) {
                fileTree.expandRow(row)
                row++
            }
        } else {
            // For huge commits (e.g. initial imports), expand only top-level folders so EDT stays instant
            for (i in 0 until treeRoot.childCount) {
                val child = treeRoot.getChildAt(i)
                fileTree.expandPath(TreePath(arrayOf<Any>(treeRoot, child)))
            }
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
        onStatusNotice(message("details.copied.files", filePaths.size.toString()))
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

    private fun getTreePathForFullRow(y: Int): TreePath? {
        val row = fileTree.getClosestRowForLocation(0, y)
        if (row < 0) return null
        val bounds = fileTree.getRowBounds(row) ?: return null
        return if (y in bounds.y until (bounds.y + bounds.height)) {
            fileTree.getPathForRow(row)
        } else {
            null
        }
    }

    private fun maybeShowListPopup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val idx = fileList.locationToIndex(e.point)
        if (idx < 0) return
        val bounds = fileList.getCellBounds(idx, idx) ?: return
        if (e.y !in bounds.y until (bounds.y + bounds.height)) return
        fileList.selectedIndex = idx
        val selected = fileList.selectedValue ?: return
        showFileContextMenu(e, fileList, selected.first, selected.second)
    }

    private fun maybeShowTreePopup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val path = getTreePathForFullRow(e.y) ?: return
        fileTree.selectionPath = path
        val node = path.lastPathComponent as? DefaultMutableTreeNode ?: return
        when (val data = node.userObject) {
            is FileNodeData -> showFileContextMenu(e, fileTree, data.commit, data.changedPath)
            is FolderNodeData -> showFolderContextMenu(e, fileTree, node)
        }
    }

    private fun showFolderContextMenu(e: MouseEvent, targetComp: JComponent, folderNode: DefaultMutableTreeNode) {
        val fullFolderPath = buildFolderFullPath(folderNode)
        if (fullFolderPath.isBlank()) return
        val group = DefaultActionGroup().apply {
            add(object : DumbAwareAction(message("details.menu.filter.path"), null, AllIcons.General.Filter) {
                override fun actionPerformed(ev: AnActionEvent) {
                    onFilterByPath(fullFolderPath)
                }
            })
            add(object : DumbAwareAction(message("details.menu.copy.rel.path"), null, AllIcons.Actions.Copy) {
                override fun actionPerformed(ev: AnActionEvent) {
                    CopyPasteManager.getInstance().setContents(StringSelection(fullFolderPath))
                    onStatusNotice(message("details.copied.path", fullFolderPath))
                }
            })
        }
        val popupMenu = ActionManager.getInstance().createActionPopupMenu("ModernSvnLog.ChangedFiles", group)
        popupMenu.setTargetComponent(targetComp)
        popupMenu.component.show(e.component, e.x, e.y)
    }

    private fun buildFolderFullPath(node: DefaultMutableTreeNode): String {
        val segments = mutableListOf<String>()
        var curr: DefaultMutableTreeNode? = node
        while (curr != null && curr != treeRoot) {
            val data = curr.userObject
            if (data is FolderNodeData) segments.add(data.label)
            curr = curr.parent as? DefaultMutableTreeNode
        }
        return segments.asReversed().joinToString("/")
    }

    private fun showFileContextMenu(
        e: MouseEvent,
        targetComp: JComponent,
        commit: SvnCommit,
        cp: SvnChangedPath
    ) {
        val localFile = SvnDiffHelper.resolveLocalFile(cp, currentWorkingCopy, currentActiveBranchUrl)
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
                    ev.presentation.isEnabled = cp.kind != "dir" && localFile != null && localFile.isFile
                }
                override fun actionPerformed(ev: AnActionEvent) {
                    SvnDiffHelper.compareWithLocalFile(project, commit, cp, currentRepoRoot, currentWorkingCopy, currentActiveBranchUrl)
                }
            })
            add(object : DumbAwareAction(message("details.menu.open.revision", commit.revision.toString()), null, AllIcons.Actions.Preview) {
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
                    ev.presentation.isEnabled = cp.path.isNotBlank() && (cp.action != "D" || commit.revision > 1L)
                }
                override fun actionPerformed(ev: AnActionEvent) {
                    // For deleted files, peg at revision - 1 where the file still existed!
                    val pegRev = if (cp.action == "D") (commit.revision - 1).coerceAtLeast(1L) else commit.revision
                    onOpenPreciseFileHistory(cp.path, pegRev)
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
            putClientProperty("html.disable", java.lang.Boolean.TRUE)
        }
        private val fileLabel = JLabel().apply {
            font = JBFont.regular()
            putClientProperty("html.disable", java.lang.Boolean.TRUE)
        }
        private val dirLabel = JLabel().apply {
            font = JBFont.small()
            putClientProperty("html.disable", java.lang.Boolean.TRUE)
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
        icon: Icon,
        tooltip: String,
        private val onClick: () -> Unit
    ) : JButton(icon) {

        private var hovered = false
        private var toggled = false

        init {
            toolTipText = tooltip
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            isRolloverEnabled = true
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            preferredSize = Dimension(JBUI.scale(26), JBUI.scale(26))
            minimumSize = preferredSize
            maximumSize = preferredSize
            addActionListener {
                if (isEnabled) onClick()
            }
            addMouseListener(object : MouseAdapter() {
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

        fun setToggled(value: Boolean) {
            toggled = value
            repaint()
        }

        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            cursor = if (enabled) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(6)
            when {
                toggled && isEnabled -> {
                    g2.color = JBColor(Color(0xEDF3FF), Color(0x25324D))
                    g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
                    g2.color = JBColor(Color(0xB9D0FA), Color(0x3D5A99))
                    g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
                }
                hovered && isEnabled -> {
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
