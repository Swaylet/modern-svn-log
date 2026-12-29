package com.svnmodernlog.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.JBColor
import com.intellij.ui.scale.JBUIScale
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.settings.SvnLogSettings
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.regex.Pattern
import javax.swing.*
import javax.swing.event.ChangeEvent
import javax.swing.event.ListSelectionEvent
import javax.swing.event.TableColumnModelEvent
import javax.swing.event.TableColumnModelListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.TableCellRenderer

class SvnCommitTable(
    private val showRevisionColumn: Boolean,
    private val onCommitsSelected: (List<SvnCommit>) -> Unit,
    private val onShowCommitDiff: (SvnCommit) -> Unit,
    private val onCompareTwoCommits: (SvnCommit, SvnCommit) -> Unit,
    private val onCopyChangedFileList: (List<SvnCommit>) -> Unit,
    private val onFilterByAuthor: (String) -> Unit,
    private val onOpenInNewTab: () -> Unit
) : JBTable() {

    private val commitModel = SvnCommitTableModel(showRevisionColumn)
    private var hoveredRow = -1

    private var highlightQuery: String = ""
    private var highlightRegex: Pattern? = null
    private var highlightMatchCase: Boolean = false

    init {
        model = commitModel
        setShowGrid(false)
        intercellSpacing = Dimension(0, 0)
        rowHeight = JBUI.scale(27)
        selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        tableHeader.isVisible = true
        tableHeader.reorderingAllowed = false
        tableHeader.resizingAllowed = true
        tableHeader.preferredSize = Dimension(0, JBUI.scale(24))
        tableHeader.defaultRenderer = SleekHeaderRenderer()
        fillsViewportHeight = true
        autoResizeMode = AUTO_RESIZE_SUBSEQUENT_COLUMNS

        configureColumns()
        installColumnWidthPersistence()

        selectionModel.addListSelectionListener { e ->
            if (!e.valueIsAdjusting) {
                onCommitsSelected(getSelectedCommits())
            }
        }

        addMouseMotionListener(object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val r = rowAtPoint(e.point)
                if (r != hoveredRow) {
                    hoveredRow = r
                    repaint()
                }
            }
        })

        addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) {
                if (hoveredRow != -1) {
                    hoveredRow = -1
                    repaint()
                }
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    val row = rowAtPoint(e.point)
                    if (row in 0 until commitModel.rowCount) {
                        onShowCommitDiff(commitModel.getCommit(row))
                    }
                }
            }

            override fun mousePressed(e: MouseEvent) = maybeShowPopup(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowPopup(e)
        })

        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val selected = getSelectedCommits()
                if (selected.isEmpty()) return
                if (e.keyCode == KeyEvent.VK_ENTER || (e.keyCode == KeyEvent.VK_D && e.isControlDown)) {
                    e.consume()
                    if (selected.size == 2) {
                        onCompareTwoCommits(selected[0], selected[1])
                    } else {
                        onShowCommitDiff(selected.first())
                    }
                }
            }
        })
    }

    fun setHighlight(query: String, useRegex: Boolean, matchCase: Boolean) {
        highlightQuery = query.trim()
        highlightMatchCase = matchCase
        highlightRegex = if (highlightQuery.isNotEmpty() && useRegex) {
            runCatching {
                val flags = if (matchCase) 0 else (Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE)
                Pattern.compile(highlightQuery, flags)
            }.getOrNull()
        } else {
            null
        }
    }

    fun setCommits(commits: List<SvnCommit>) {
        val previousSelectedRev = selectedRow.takeIf { it in 0 until commitModel.rowCount }
            ?.let { commitModel.getCommit(it).revision }
        commitModel.setCommits(commits)
        if (commits.isEmpty()) {
            onCommitsSelected(emptyList())
            return
        }
        val restoreIdx = if (previousSelectedRev != null) {
            commits.indexOfFirst { it.revision == previousSelectedRev }
        } else -1
        val targetRow = if (restoreIdx >= 0) restoreIdx else 0
        setRowSelectionInterval(targetRow, targetRow)
        onCommitsSelected(listOf(commitModel.getCommit(targetRow)))
    }

    fun getSelectedCommit(): SvnCommit? {
        val row = selectedRow
        return if (row in 0 until commitModel.rowCount) commitModel.getCommit(row) else null
    }

    fun getSelectedCommits(): List<SvnCommit> {
        return selectedRows
            .filter { it in 0 until commitModel.rowCount }
            .map { commitModel.getCommit(it) }
    }

    private fun configureColumns() {
        val cm = columnModel
        val settings = SvnLogSettings.getInstance().state
        if (showRevisionColumn) {
            cm.getColumn(0).apply {
                cellRenderer = GraphMessageCellRenderer()
                preferredWidth = JBUI.scale(520)
                minWidth = JBUI.scale(160)
            }
            cm.getColumn(1).apply {
                cellRenderer = SubtleTextRenderer(SwingConstants.RIGHT, monospace = true)
                preferredWidth = JBUI.scale(settings.colRevisionWidth.coerceIn(50, 240))
                minWidth = JBUI.scale(50)
            }
            cm.getColumn(2).apply {
                cellRenderer = SubtleTextRenderer(SwingConstants.LEFT, monospace = false, secondary = false)
                preferredWidth = JBUI.scale(settings.colAuthorWidth.coerceIn(60, 360))
                minWidth = JBUI.scale(60)
            }
            cm.getColumn(3).apply {
                cellRenderer = SubtleTextRenderer(SwingConstants.RIGHT, monospace = false, secondary = false)
                preferredWidth = JBUI.scale(settings.colDateWidth.coerceIn(90, 260))
                minWidth = JBUI.scale(90)
            }
        } else {
            cm.getColumn(0).apply {
                cellRenderer = GraphMessageCellRenderer()
                preferredWidth = JBUI.scale(560)
                minWidth = JBUI.scale(160)
            }
            cm.getColumn(1).apply {
                cellRenderer = SubtleTextRenderer(SwingConstants.LEFT, monospace = false, secondary = false)
                preferredWidth = JBUI.scale(settings.colAuthorWidth.coerceIn(60, 360))
                minWidth = JBUI.scale(60)
            }
            cm.getColumn(2).apply {
                cellRenderer = SubtleTextRenderer(SwingConstants.RIGHT, monospace = false, secondary = false)
                preferredWidth = JBUI.scale(settings.colDateWidth.coerceIn(90, 260))
                minWidth = JBUI.scale(90)
            }
        }
    }

    private fun installColumnWidthPersistence() {
        columnModel.addColumnModelListener(object : TableColumnModelListener {
            override fun columnAdded(e: TableColumnModelEvent?) = Unit
            override fun columnRemoved(e: TableColumnModelEvent?) = Unit
            override fun columnMoved(e: TableColumnModelEvent?) = Unit
            override fun columnSelectionChanged(e: ListSelectionEvent?) = Unit
            override fun columnMarginChanged(e: ChangeEvent?) {
                val resizing = tableHeader.resizingColumn ?: return
                val idx = resizing.modelIndex
                val unscaled = (resizing.width / JBUIScale.scale(1f)).toInt()
                val settings = SvnLogSettings.getInstance().state
                if (showRevisionColumn) {
                    when (idx) {
                        1 -> settings.colRevisionWidth = unscaled
                        2 -> settings.colAuthorWidth = unscaled
                        3 -> settings.colDateWidth = unscaled
                    }
                } else {
                    when (idx) {
                        1 -> settings.colAuthorWidth = unscaled
                        2 -> settings.colDateWidth = unscaled
                    }
                }
            }
        })
    }

    private fun maybeShowPopup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val row = rowAtPoint(e.point)
        if (row in 0 until commitModel.rowCount && !isRowSelected(row)) {
            setRowSelectionInterval(row, row)
        }
        val selected = getSelectedCommits()
        if (selected.isEmpty()) return
        val primary = selected.first()

        val group = DefaultActionGroup().apply {
            if (selected.size == 2) {
                val older = minOf(selected[0].revision, selected[1].revision)
                val newer = maxOf(selected[0].revision, selected[1].revision)
                add(object : DumbAwareAction(
                    message("table.menu.compare.two", older, newer),
                    message("table.menu.compare.two.desc"),
                    AllIcons.Actions.Diff
                ) {
                    override fun actionPerformed(ev: AnActionEvent) = onCompareTwoCommits(selected[0], selected[1])
                })
                addSeparator()
            } else {
                add(object : DumbAwareAction(
                    message("table.menu.show.all.diff"),
                    message("table.menu.show.all.diff.desc"),
                    AllIcons.Actions.Diff
                ) {
                    override fun actionPerformed(ev: AnActionEvent) = onShowCommitDiff(primary)
                })
                addSeparator()
            }

            val totalUniqueFiles = selected.asSequence()
                .flatMap { it.changedPaths.asSequence() }
                .filter { it.kind != "dir" }
                .map { it.path }
                .distinct()
                .count()
            add(object : DumbAwareAction(
                if (selected.size > 1) message("table.menu.copy.files.multi", selected.size, totalUniqueFiles)
                else message("table.menu.copy.files.single", totalUniqueFiles),
                message("table.menu.copy.files.desc"),
                AllIcons.Actions.Copy
            ) {
                override fun actionPerformed(ev: AnActionEvent) = onCopyChangedFileList(selected)
            })

            if (selected.size == 1) {
                add(object : DumbAwareAction(message("table.menu.copy.rev", primary.revision), null, AllIcons.Actions.Copy) {
                    override fun actionPerformed(ev: AnActionEvent) {
                        CopyPasteManager.getInstance().setContents(StringSelection(primary.revision.toString()))
                    }
                })
                add(object : DumbAwareAction(message("table.menu.copy.msg"), null, AllIcons.Actions.Copy) {
                    override fun actionPerformed(ev: AnActionEvent) {
                        CopyPasteManager.getInstance().setContents(StringSelection(primary.message))
                    }
                })
            } else {
                val revsText = selected.map { "r${it.revision}" }.joinToString(", ")
                add(object : DumbAwareAction(message("table.menu.copy.revs", revsText), null, AllIcons.Actions.Copy) {
                    override fun actionPerformed(ev: AnActionEvent) {
                        CopyPasteManager.getInstance().setContents(
                            StringSelection(selected.joinToString("\n") { "r${it.revision} ${it.author} ${it.firstLineMessage}" })
                        )
                    }
                })
            }

            addSeparator()
            add(object : DumbAwareAction(message("table.menu.filter.author", primary.author), null, AllIcons.General.Filter) {
                override fun actionPerformed(ev: AnActionEvent) = onFilterByAuthor(primary.author)
            })
            add(object : DumbAwareAction(message("table.menu.open.new.tab"), null, AllIcons.General.Add) {
                override fun actionPerformed(ev: AnActionEvent) = onOpenInNewTab()
            })
        }
        val popupMenu = ActionManager.getInstance().createActionPopupMenu("ModernSvnLog.CommitTable", group)
        popupMenu.setTargetComponent(this)
        popupMenu.component.show(e.component, e.x, e.y)
    }

    private fun rowBackground(isSelected: Boolean, row: Int): Color {
        return when {
            isSelected -> selectionBackground
            row == hoveredRow -> JBColor(Color(0xEFF3FA), Color(0x2D3139))
            else -> background
        }
    }

    private fun buildHighlightedHtml(rawText: String, isSelected: Boolean): String {
        val q = highlightQuery
        if (q.isEmpty()) return rawText

        val ranges = mutableListOf<IntRange>()
        val pattern = highlightRegex
        if (pattern != null) {
            val m = pattern.matcher(rawText)
            var guard = 0
            while (m.find() && guard < 30) {
                if (m.end() > m.start()) {
                    ranges.add(m.start() until m.end())
                }
                guard++
            }
        } else {
            var idx = 0
            var guard = 0
            while (guard < 30) {
                val found = rawText.indexOf(q, startIndex = idx, ignoreCase = !highlightMatchCase)
                if (found < 0) break
                ranges.add(found until (found + q.length))
                idx = found + q.length
                guard++
            }
        }

        if (ranges.isEmpty()) return rawText

        val isDark = !JBColor.isBright()
        val bgHex = when {
            isSelected && isDark -> "#7A6522"
            isSelected -> "#FFE27A"
            isDark -> "#5C4D1E"
            else -> "#FFF0A8"
        }
        val sb = StringBuilder("<html><nobr>")
        var pos = 0
        for (r in ranges) {
            if (r.first > pos) {
                sb.append(escapeHtml(rawText.substring(pos, r.first)))
            }
            sb.append("<span style='background-color:").append(bgHex).append(";'>")
            sb.append(escapeHtml(rawText.substring(r.first, r.last + 1)))
            sb.append("</span>")
            pos = r.last + 1
        }
        if (pos < rawText.length) {
            sb.append(escapeHtml(rawText.substring(pos)))
        }
        sb.append("</nobr></html>")
        return sb.toString()
    }

    private fun escapeHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private inner class SleekHeaderRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): Component {
            super.getTableCellRendererComponent(table, value, false, false, row, column)
            font = JBFont.small()
            foreground = JBColor.GRAY
            background = table.background
            val modelIdx = table.convertColumnIndexToModel(column)
            horizontalAlignment = if (showRevisionColumn) {
                when (modelIdx) {
                    1, 3 -> SwingConstants.RIGHT
                    else -> SwingConstants.LEFT
                }
            } else {
                when (modelIdx) {
                    2 -> SwingConstants.RIGHT
                    else -> SwingConstants.LEFT
                }
            }
            val leftPad = if (modelIdx == 0) JBUI.scale(30) else JBUI.scale(6)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border()),
                JBUI.Borders.empty(0, leftPad, 0, 10)
            )
            return this
        }
    }

    private class CommitBadgeChip : JLabel() {
        private var kind: SvnCommit.BadgeKind = SvnCommit.BadgeKind.MERGE
        private var rowSelected: Boolean = false

        init {
            font = JBFont.small().deriveFont(Font.BOLD, (JBFont.small().size2D - 0.5f).coerceAtLeast(10f))
            border = JBUI.Borders.empty(1, 6, 1, 6)
            isOpaque = false
            horizontalAlignment = CENTER
            verticalAlignment = CENTER
        }

        fun configure(text: String, badgeKind: SvnCommit.BadgeKind, selected: Boolean) {
            this.text = text
            this.kind = badgeKind
            this.rowSelected = selected
            foreground = when (badgeKind) {
                SvnCommit.BadgeKind.MERGE -> JBColor(Color(0x1E56C5), Color(0x9BC1FF))
                SvnCommit.BadgeKind.TAG -> JBColor(Color(0x7B32B3), Color(0xDFB0FF))
            }
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = JBUI.scale(6)
            val y = JBUI.scale(4)
            val h = (height - JBUI.scale(8)).coerceAtLeast(JBUI.scale(15))
            val fill = when (kind) {
                SvnCommit.BadgeKind.MERGE -> JBColor(Color(0xE8F0FF), Color(0x253A5E))
                SvnCommit.BadgeKind.TAG -> JBColor(Color(0xF4E8FF), Color(0x3D2952))
            }
            val stroke = when (kind) {
                SvnCommit.BadgeKind.MERGE -> JBColor(Color(0xBDD3FA), Color(0x3E5F99))
                SvnCommit.BadgeKind.TAG -> JBColor(Color(0xDCBFF5), Color(0x6E4894))
            }
            g2.color = fill
            g2.fillRoundRect(0, y, width - 1, h, arc, arc)
            g2.color = stroke
            g2.stroke = BasicStroke(1f)
            g2.drawRoundRect(0, y, width - 1, h, arc, arc)
            g2.dispose()
            super.paintComponent(g)
        }
    }

    private inner class GraphMessageCellRenderer : JPanel(BorderLayout()), TableCellRenderer {

        private var isFirst = false
        private var isLast = false
        private var dotColor: Color = NORMAL_DOT
        private val badgeChip = CommitBadgeChip()
        private val badgeWrapper = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(0, 2, 0, 5)
            add(badgeChip, BorderLayout.CENTER)
            isVisible = false
        }
        private val msgLabel = JLabel().apply {
            font = JBFont.regular()
            border = JBUI.Borders.empty(0, 2, 0, 8)
        }

        private val graphRail = object : JComponent() {
            init {
                preferredSize = Dimension(JBUI.scale(26), JBUI.scale(27))
                isOpaque = false
            }

            override fun paintComponent(g: Graphics) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)

                val cx = width / 2
                val cy = height / 2
                val lineW = JBUI.scale(2).toFloat()

                g2.color = LINE_COLOR
                g2.stroke = BasicStroke(lineW, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER)
                val topY = if (isFirst) cy else 0
                val bottomY = if (isLast) cy else height
                if (bottomY > topY) {
                    g2.drawLine(cx, topY, cx, bottomY)
                }

                val r = JBUI.scale(3) + 1
                g2.color = dotColor
                g2.fillOval(cx - r, cy - r, r * 2, r * 2)

                g2.dispose()
            }
        }

        init {
            isOpaque = true
            val contentRow = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(badgeWrapper, BorderLayout.WEST)
                add(msgLabel, BorderLayout.CENTER)
            }
            add(graphRail, BorderLayout.WEST)
            add(contentRow, BorderLayout.CENTER)
        }

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): Component {
            val commit = value as? SvnCommit
            background = rowBackground(isSelected, row)
            isFirst = (row == 0)
            isLast = (row == table.rowCount - 1)

            if (commit != null) {
                dotColor = when {
                    commit.isTagLike -> TAG_DOT
                    commit.isMergeLike -> MERGE_DOT
                    else -> NORMAL_DOT
                }
                val badge = commit.extractBadge()
                if (badge != null) {
                    badgeChip.configure(badge.first, badge.second, isSelected)
                    badgeWrapper.isVisible = true
                } else {
                    badgeWrapper.isVisible = false
                }
                msgLabel.text = buildHighlightedHtml(commit.firstLineMessage, isSelected)
                msgLabel.foreground = if (isSelected) table.selectionForeground else table.foreground
                toolTipText = "<html><b>r${commit.revision}</b> · ${escapeHtml(commit.author)} · ${commit.formattedFullDate()}<br/>" +
                    escapeHtml(commit.message.trim()).replace("\n", "<br/>") +
                    "</html>"
            }
            return this
        }
    }

    private inner class SubtleTextRenderer(
        private val align: Int,
        private val monospace: Boolean,
        private val secondary: Boolean = true
    ) : DefaultTableCellRenderer() {

        init {
            horizontalAlignment = align
        }

        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): Component {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            background = rowBackground(isSelected, row)
            border = JBUI.Borders.empty(0, 6, 0, 10)
            font = if (monospace) {
                Font(Font.MONOSPACED, Font.PLAIN, JBFont.small().size)
            } else {
                JBFont.regular()
            }
            foreground = when {
                isSelected -> table.selectionForeground
                secondary -> JBColor.GRAY
                else -> table.foreground
            }
            return this
        }
    }

    private class SvnCommitTableModel(
        private val showRev: Boolean
    ) : AbstractTableModel() {

        private var commits: List<SvnCommit> = emptyList()

        fun setCommits(newCommits: List<SvnCommit>) {
            commits = newCommits
            fireTableDataChanged()
        }

        fun getCommit(row: Int): SvnCommit = commits[row]

        override fun getRowCount(): Int = commits.size

        override fun getColumnCount(): Int = if (showRev) 4 else 3

        override fun getColumnName(column: Int): String {
            return if (showRev) {
                when (column) {
                    0 -> message("table.col.message")
                    1 -> message("table.col.revision")
                    2 -> message("table.col.author")
                    3 -> message("table.col.date")
                    else -> ""
                }
            } else {
                when (column) {
                    0 -> message("table.col.message")
                    1 -> message("table.col.author")
                    2 -> message("table.col.date")
                    else -> ""
                }
            }
        }

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val c = commits[rowIndex]
            return if (showRev) {
                when (columnIndex) {
                    0 -> c
                    1 -> "r${c.revision}"
                    2 -> c.author
                    3 -> c.formattedDate()
                    else -> ""
                }
            } else {
                when (columnIndex) {
                    0 -> c
                    1 -> c.author
                    2 -> c.formattedDate()
                    else -> ""
                }
            }
        }
    }

    companion object {
        private val LINE_COLOR = JBColor(Color(0x6FA86F), Color(0x528056))
        private val NORMAL_DOT = JBColor(Color(0x5D9C48), Color(0x6AAB73))
        private val MERGE_DOT = JBColor(Color(0x3574F0), Color(0x548AF7))
        private val TAG_DOT = JBColor(Color(0xA158D6), Color(0xC77DBB))
    }
}
