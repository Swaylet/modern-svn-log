package com.svnmodernlog.core

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile
import com.svnmodernlog.model.SvnWorkingCopy
import java.io.File
import java.nio.file.Path

object SvnWorkingCopyDetector {

    private val SKIP_DIRS = setOf(
        ".git", ".idea", ".gradle", ".mvn", ".claude",
        "target", "build", "out", "dist", "node_modules", "logs", "log", ".svn"
    )

    /**
     * Discovers SVN working copy roots inside the opened IntelliJ project.
     * Supports:
     * 1. Single-module root (project/.svn)
     * 2. Branch root containing module working copies (Branch/B3339/1501-Router/.svn)
     * 3. BaseLine root containing release folders -> module working copies (BaseLine/R41/1003-Project/.svn)
     * 4. Opened subfolder inside an ancestor working copy
     */
    fun discoverWorkingCopies(project: Project): List<SvnWorkingCopy> {
        val basePathStr = project.basePath ?: return emptyList()
        val baseDir = File(basePathStr).canonicalFile
        val foundDirs = LinkedHashSet<File>()

        // 1. Check IntelliJ project content roots (covers attached modules outside baseDir too)
        try {
            val contentRoots = ProjectRootManager.getInstance(project).contentRoots
            for (root in contentRoots) {
                val dir = File(root.path).canonicalFile
                if (File(dir, ".svn").isDirectory) {
                    foundDirs.add(dir)
                }
            }
        } catch (_: Exception) {
        }

        // 2. Check baseDir itself or walk up ancestors
        val selfOrAncestor = findNearestWorkingCopyDir(baseDir)
        if (selfOrAncestor != null) {
            foundDirs.add(selfOrAncestor)
        }

        // 3. Scan downward up to depth 3 (handles BaseLine/R41/module/.svn and Branch/Bxxx/module/.svn)
        if (baseDir.isDirectory) {
            scanDown(baseDir, 0, 3, foundDirs)
        }

        val basePath = baseDir.toPath()
        return foundDirs
            .map { dir ->
                val displayName = computeDisplayName(basePath, dir.toPath())
                SvnWorkingCopy(
                    localPath = dir.absolutePath,
                    displayName = displayName
                )
            }
            .sortedBy { it.displayName.lowercase() }
    }

    fun findWorkingCopyForFile(project: Project, virtualFile: VirtualFile): Pair<SvnWorkingCopy, String>? {
        val file = File(virtualFile.path).canonicalFile
        val startDir = if (file.isDirectory) file else file.parentFile ?: return null
        val wcDir = findNearestWorkingCopyDir(startDir) ?: return null

        val basePath = project.basePath?.let { File(it).canonicalFile.toPath() }
        val displayName = if (basePath != null) {
            computeDisplayName(basePath, wcDir.toPath())
        } else {
            wcDir.name
        }

        val relPath = try {
            wcDir.toPath().relativize(file.toPath()).toString().replace('\\', '/')
        } catch (_: Exception) {
            ""
        }

        return SvnWorkingCopy(
            localPath = wcDir.absolutePath,
            displayName = displayName
        ) to relPath
    }

    private fun findNearestWorkingCopyDir(startDir: File): File? {
        var current: File? = startDir
        var steps = 0
        while (current != null && steps < 10) {
            if (File(current, ".svn").isDirectory) {
                return current
            }
            current = current.parentFile
            steps++
        }
        return null
    }

    private fun scanDown(dir: File, depth: Int, maxDepth: Int, result: MutableSet<File>) {
        if (depth > maxDepth) return
        if (File(dir, ".svn").isDirectory) {
            result.add(dir)
            // Don't recurse inside an already found SVN working copy root
            return
        }
        if (depth == maxDepth) return

        val children = dir.listFiles { f -> f.isDirectory && f.name !in SKIP_DIRS && !f.name.startsWith(".") }
            ?: return
        for (child in children) {
            scanDown(child, depth + 1, maxDepth, result)
        }
    }

    private fun computeDisplayName(basePath: Path, wcPath: Path): String {
        if (wcPath == basePath) {
            return wcPath.fileName?.toString() ?: wcPath.toString()
        }
        return try {
            if (wcPath.startsWith(basePath)) {
                basePath.relativize(wcPath).toString().replace('\\', '/')
            } else {
                wcPath.fileName?.toString() ?: wcPath.toString()
            }
        } catch (_: Exception) {
            wcPath.fileName?.toString() ?: wcPath.toString()
        }
    }
}
