package com.svnmodernlog.settings

import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.FormBuilder
import com.svnmodernlog.core.SvnCliService
import com.svnmodernlog.core.SvnLogCache
import com.svnmodernlog.i18n.ModernSvnLogBundle.message
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.*

class SvnLogConfigurable : Configurable {

    private var svnPathField: TextFieldWithBrowseButton? = null
    private var initialLimitSpinner: JSpinner? = null
    private var loadMoreSpinner: JSpinner? = null
    private var enableCacheCheckBox: JBCheckBox? = null
    private var showRevisionCheckBox: JBCheckBox? = null
    private var autoLoadScrollCheckBox: JBCheckBox? = null
    private var panel: JPanel? = null

    override fun getDisplayName(): String = message("plugin.title")

    override fun createComponent(): JComponent {
        val pathField = TextFieldWithBrowseButton()
        pathField.addBrowseFolderListener(
            null,
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle(message("settings.svn.browse.title"))
                .withDescription(message("settings.svn.browse.desc"))
        )
        svnPathField = pathField

        val testBtn = JButton(message("settings.svn.test.btn")).apply {
            addActionListener {
                val exe = pathField.text.trim().ifEmpty { SvnLogSettings.getInstance().resolveSvnExecutable() }
                var detectedVersion: String? = null
                var failure: Exception? = null
                val completed = ProgressManager.getInstance().runProcessWithProgressSynchronously(
                    {
                        val indicator = ProgressManager.getInstance().progressIndicator
                        try {
                            detectedVersion = SvnCliService.getVersion(exe, indicator = indicator)
                        } catch (pce: ProcessCanceledException) {
                            throw pce
                        } catch (ex: Exception) {
                            failure = ex
                        }
                    },
                    message("settings.svn.testing"),
                    true,
                    null
                )
                if (!completed) return@addActionListener
                val err = failure
                if (err != null) {
                    Messages.showErrorDialog(message("settings.svn.test.fail", exe, err.message ?: ""), message("plugin.title"))
                } else {
                    Messages.showInfoMessage(message("settings.svn.test.ok", exe, detectedVersion.orEmpty()), message("plugin.title"))
                }
            }
        }
        val pathRow = JPanel(BorderLayout(6, 0)).apply {
            add(pathField, BorderLayout.CENTER)
            add(testBtn, BorderLayout.EAST)
        }

        val initialSpinner = JSpinner(SpinnerNumberModel(500, 50, 5000, 50))
        val moreSpinner = JSpinner(SpinnerNumberModel(500, 50, 5000, 50))
        val cacheBox = JBCheckBox(message("settings.enable.cache"))
        val revBox = JBCheckBox(message("settings.show.revision"))
        val autoLoadBox = JBCheckBox(message("settings.auto.load.scroll"))

        initialLimitSpinner = initialSpinner
        loadMoreSpinner = moreSpinner
        enableCacheCheckBox = cacheBox
        showRevisionCheckBox = revBox
        autoLoadScrollCheckBox = autoLoadBox

        val clearCacheBtn = JButton(message("settings.clear.cache.btn")).apply {
            addActionListener {
                val count = SvnLogCache.clearAll()
                Messages.showInfoMessage(message("settings.clear.cache.done", count.toString()), message("plugin.title"))
            }
        }
        val cacheRow = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            add(clearCacheBtn)
        }

        val form = FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel(message("settings.svn.path.label")), pathRow, 1, false)
            .addLabeledComponent(JBLabel(message("settings.initial.limit")), initialSpinner, 1, false)
            .addLabeledComponent(JBLabel(message("settings.load.more.size")), moreSpinner, 1, false)
            .addComponent(cacheBox, 1)
            .addComponent(revBox, 1)
            .addComponent(autoLoadBox, 1)
            .addComponent(cacheRow, 8)
            .addComponentFillVertically(JPanel(), 0)
            .panel

        panel = form
        reset()
        return form
    }

    override fun isModified(): Boolean {
        val state = SvnLogSettings.getInstance().state
        return svnPathField?.text?.trim() != state.svnExecutablePath ||
            (initialLimitSpinner?.value as? Int) != state.initialFetchLimit ||
            (loadMoreSpinner?.value as? Int) != state.loadMoreBatchSize ||
            enableCacheCheckBox?.isSelected != state.enableDiskCache ||
            showRevisionCheckBox?.isSelected != state.showRevisionColumn ||
            autoLoadScrollCheckBox?.isSelected != state.autoLoadOnScroll
    }

    override fun apply() {
        val state = SvnLogSettings.getInstance().state
        state.svnExecutablePath = svnPathField?.text?.trim().orEmpty()
        state.initialFetchLimit = (initialLimitSpinner?.value as? Int) ?: 500
        state.loadMoreBatchSize = (loadMoreSpinner?.value as? Int) ?: 500
        state.enableDiskCache = enableCacheCheckBox?.isSelected ?: true
        state.showRevisionColumn = showRevisionCheckBox?.isSelected ?: true
        state.autoLoadOnScroll = autoLoadScrollCheckBox?.isSelected ?: true
    }

    override fun reset() {
        val state = SvnLogSettings.getInstance().state
        svnPathField?.text = state.svnExecutablePath
        initialLimitSpinner?.value = state.initialFetchLimit
        loadMoreSpinner?.value = state.loadMoreBatchSize
        enableCacheCheckBox?.isSelected = state.enableDiskCache
        showRevisionCheckBox?.isSelected = state.showRevisionColumn
        autoLoadScrollCheckBox?.isSelected = state.autoLoadOnScroll
    }

    override fun disposeUIResources() {
        svnPathField = null
        initialLimitSpinner = null
        loadMoreSpinner = null
        enableCacheCheckBox = null
        showRevisionCheckBox = null
        autoLoadScrollCheckBox = null
        panel = null
    }
}
