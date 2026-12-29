package com.svnmodernlog.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.ui.content.ContentFactory
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.SvnWorkingCopy

class SvnLogToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        if (toolWindow is ToolWindowEx) {
            val newTabAction = object : DumbAwareAction(message("toolwindow.new.tab"), message("toolwindow.new.tab.desc"), AllIcons.General.Add) {
                override fun actionPerformed(e: AnActionEvent) {
                    SvnLogToolWindowController.addTab(project, toolWindow, initialWorkingCopy = null, initialPathFilter = "", preciseSubPath = false)
                }
            }
            toolWindow.setTabActions(newTabAction)
        }
        SvnLogToolWindowController.addTab(project, toolWindow, initialWorkingCopy = null, initialPathFilter = "", preciseSubPath = false)
    }
}

object SvnLogToolWindowController {

    const val TOOL_WINDOW_ID = "SVN Log"

    fun openForPath(project: Project, wc: SvnWorkingCopy, pathFilter: String, preciseSubPath: Boolean = pathFilter.isNotBlank()) {
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        toolWindow.activate {
            addTab(project, toolWindow, initialWorkingCopy = wc, initialPathFilter = pathFilter, preciseSubPath = preciseSubPath)
        }
    }

    fun addTab(
        project: Project,
        toolWindow: ToolWindow,
        initialWorkingCopy: SvnWorkingCopy?,
        initialPathFilter: String,
        preciseSubPath: Boolean = false
    ) {
        val contentManager = toolWindow.contentManager
        var contentRef: com.intellij.ui.content.Content? = null

        val panel = SvnLogTabPanel(
            project = project,
            initialWorkingCopy = initialWorkingCopy,
            initialPathFilter = initialPathFilter,
            preciseInitialSubPath = preciseSubPath,
            onTitleChanged = { newTitle ->
                contentRef?.displayName = newTitle
            },
            onRequestNewTab = { wc, pathFilter, precise ->
                addTab(project, toolWindow, wc, pathFilter, precise)
            }
        )

        val defaultTitle = when {
            initialPathFilter.isNotBlank() -> initialPathFilter.substringAfterLast('/')
            initialWorkingCopy != null -> initialWorkingCopy.displayName.substringAfterLast('/')
            else -> "SVN Log"
        }

        val content = ContentFactory.getInstance().createContent(panel, defaultTitle, false)
        content.isCloseable = true
        Disposer.register(content, panel)
        contentRef = content

        contentManager.addContent(content)
        contentManager.setSelectedContent(content, true)
    }
}
