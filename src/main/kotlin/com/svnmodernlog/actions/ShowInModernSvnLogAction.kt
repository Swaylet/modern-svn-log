package com.svnmodernlog.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.ui.Messages
import com.svnmodernlog.core.SvnWorkingCopyDetector
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import com.svnmodernlog.ui.SvnLogToolWindowController

class ShowInModernSvnLogAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val inSvnWc = project != null &&
            file != null &&
            file.isInLocalFileSystem &&
            SvnWorkingCopyDetector.findWorkingCopyForFile(project, file) != null
        e.presentation.isEnabledAndVisible = inSvnWc
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return

        val found = SvnWorkingCopyDetector.findWorkingCopyForFile(project, file)
        if (found == null) {
            Messages.showWarningDialog(
                project,
                message("action.not.in.wc", file.path),
                message("plugin.title")
            )
            return
        }
        val (wc, relPath) = found
        SvnLogToolWindowController.openForPath(project, wc, relPath)
    }
}
