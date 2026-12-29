package com.svnmodernlog.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.ui.content.ContentFactory
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.model.SvnBranchTarget
import com.svnmodernlog.model.SvnWorkingCopy

class SvnLogToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        if (toolWindow is ToolWindowEx) {
            val newTabAction = object : DumbAwareAction(
                message("toolwindow.new.tab"),
                message("toolwindow.new.tab.desc"),
                AllIcons.General.Add
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    SvnLogToolWindowController.addTab(project, toolWindow, initialWorkingCopy = null, initialPathFilter = "")
                }
            }
            toolWindow.setTabActions(newTabAction)
        }
        val suppressDefault = project.getUserData(SvnLogToolWindowController.SUPPRESS_DEFAULT_TAB_KEY) == true
        if (suppressDefault) {
            project.putUserData(SvnLogToolWindowController.SUPPRESS_DEFAULT_TAB_KEY, null)
            return
        }
        SvnLogToolWindowController.addTab(project, toolWindow, initialWorkingCopy = null, initialPathFilter = "")
    }
}

object SvnLogToolWindowController {

    const val TOOL_WINDOW_ID = "SVN Log"
    internal val SUPPRESS_DEFAULT_TAB_KEY: Key<Boolean> = Key.create("ModernSvnLog.SuppressDefaultTab")

    fun openForPath(
        project: Project,
        wc: SvnWorkingCopy,
        pathFilter: String,
        preciseSubPath: Boolean = pathFilter.isNotBlank()
    ) {
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        // Use contentManagerIfCreated so checking count does NOT prematurely trigger createToolWindowContent()!
        val existingCm = toolWindow.contentManagerIfCreated
        if (existingCm == null || existingCm.contentCount == 0) {
            project.putUserData(SUPPRESS_DEFAULT_TAB_KEY, true)
        }
        toolWindow.activate {
            project.putUserData(SUPPRESS_DEFAULT_TAB_KEY, null)
            addTab(project, toolWindow, initialWorkingCopy = wc, initialPathFilter = pathFilter, preciseSubPath = preciseSubPath)
        }
    }

    fun addTab(
        project: Project,
        toolWindow: ToolWindow,
        initialWorkingCopy: SvnWorkingCopy?,
        initialPathFilter: String,
        preciseSubPath: Boolean = false,
        initialRepoRelativePath: String = "",
        initialPegRevision: Long? = null,
        initialBranchTarget: SvnBranchTarget? = null
    ) {
        val contentManager = toolWindow.contentManager
        var contentRef: com.intellij.ui.content.Content? = null

        val panel = SvnLogTabPanel(
            project = project,
            initialWorkingCopy = initialWorkingCopy,
            initialPathFilter = initialPathFilter,
            preciseInitialSubPath = preciseSubPath,
            initialRepoRelativePath = initialRepoRelativePath,
            initialPegRevision = initialPegRevision,
            initialBranchTarget = initialBranchTarget,
            onTitleChanged = { newTitle ->
                contentRef?.displayName = newTitle
            },
            onRequestNewTab = { wc, pathFilter, precise, repoRelPath, pegRev, branchTarget ->
                addTab(project, toolWindow, wc, pathFilter, precise, repoRelPath, pegRev, branchTarget)
            }
        )

        val defaultTitle = when {
            initialBranchTarget != null && !initialBranchTarget.isCurrentWorkingCopy -> initialBranchTarget.displayName
            initialRepoRelativePath.isNotBlank() -> initialRepoRelativePath.substringAfterLast('/')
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
