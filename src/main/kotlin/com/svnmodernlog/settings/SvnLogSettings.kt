package com.svnmodernlog.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import java.io.File

@State(
    name = "ModernSvnLogSettings",
    storages = [Storage("modern-svn-log.xml")]
)
class SvnLogSettings : PersistentStateComponent<SvnLogSettings.State> {

    data class State(
        var svnExecutablePath: String = "",
        var initialFetchLimit: Int = 500,
        var loadMoreBatchSize: Int = 500,
        var showRevisionColumn: Boolean = true,
        var showDetailsPane: Boolean = true,
        var enableDiskCache: Boolean = true,
        var newestFirst: Boolean = true,
        var showFilesAsTree: Boolean = true,
        var autoLoadOnScroll: Boolean = true,
        var colRevisionWidth: Int = 78,
        var colAuthorWidth: Int = 118,
        var colDateWidth: Int = 136,
        var lastWorkingCopyByProject: MutableMap<String, String> = mutableMapOf()
    )

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    fun getLastWorkingCopyPath(projectBasePath: String?): String? {
        if (projectBasePath.isNullOrBlank()) return null
        return myState.lastWorkingCopyByProject[projectBasePath]
    }

    fun setLastWorkingCopyPath(projectBasePath: String?, wcLocalPath: String) {
        if (projectBasePath.isNullOrBlank() || wcLocalPath.isBlank()) return
        myState.lastWorkingCopyByProject[projectBasePath] = wcLocalPath
    }

    fun resolveSvnExecutable(): String {
        val configured = myState.svnExecutablePath.trim()
        if (configured.isNotEmpty() && File(configured).exists()) {
            return configured
        }
        val candidates = listOf(
            "C:\\Program Files\\TortoiseSVN\\bin\\svn.exe",
            "C:\\Program Files (x86)\\TortoiseSVN\\bin\\svn.exe",
            "/usr/local/bin/svn",
            "/opt/homebrew/bin/svn",
            "/usr/bin/svn"
        )
        for (path in candidates) {
            if (File(path).isFile) {
                return path
            }
        }
        return "svn"
    }

    companion object {
        fun getInstance(): SvnLogSettings =
            ApplicationManager.getApplication().getService(SvnLogSettings::class.java)
    }
}
