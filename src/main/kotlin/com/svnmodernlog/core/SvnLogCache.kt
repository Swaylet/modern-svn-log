package com.svnmodernlog.core

import com.google.gson.Gson
import com.intellij.openapi.application.PathManager
import com.svnmodernlog.model.SvnCommit
import com.svnmodernlog.settings.SvnLogSettings
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

object SvnLogCache {

    private const val CURRENT_SCHEMA_VERSION = 4

    data class CachedRepoLog(
        val targetUrl: String = "",
        val repoRoot: String = "",
        val highestRevision: Long = 0L,
        val lowestRevision: Long = Long.MAX_VALUE,
        val reachedBeginning: Boolean = false,
        val commits: List<SvnCommit> = emptyList(),
        // Default MUST be 0 (not CURRENT_SCHEMA_VERSION) so Gson's no-arg constructor
        // does not accidentally stamp legacy cache files as already migrated.
        val schemaVersion: Int = 0
    )

    private val gson = Gson()

    private fun cacheDir(): File {
        val dir = File(PathManager.getSystemPath(), "modern-svn-log-cache")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun cacheFile(targetUrl: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(targetUrl.trimEnd('/').toByteArray(StandardCharsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }.take(32)
        return File(cacheDir(), "$hex.json.gz")
    }

    fun load(targetUrl: String): CachedRepoLog? {
        if (!SvnLogSettings.getInstance().state.enableDiskCache) return null
        val file = cacheFile(targetUrl)
        if (!file.isFile) return null
        return try {
            GZIPInputStream(file.inputStream().buffered()).use { gzis ->
                InputStreamReader(gzis, StandardCharsets.UTF_8).use { reader ->
                    val loaded = gson.fromJson(reader, CachedRepoLog::class.java)
                    if (loaded == null || loaded.schemaVersion != CURRENT_SCHEMA_VERSION) null else loaded
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun save(data: CachedRepoLog) {
        if (!SvnLogSettings.getInstance().state.enableDiskCache) return
        if (data.targetUrl.isBlank()) return
        try {
            val stamped = if (data.schemaVersion == CURRENT_SCHEMA_VERSION) {
                data
            } else {
                data.copy(schemaVersion = CURRENT_SCHEMA_VERSION)
            }
            val target = cacheFile(stamped.targetUrl)
            val tmp = File(target.parentFile, "${target.name}.tmp")
            GZIPOutputStream(tmp.outputStream().buffered()).use { gzos ->
                OutputStreamWriter(gzos, StandardCharsets.UTF_8).use { writer ->
                    gson.toJson(stamped, writer)
                }
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
        }
    }

    fun mergeCommits(existing: List<SvnCommit>, incoming: List<SvnCommit>): List<SvnCommit> {
        if (incoming.isEmpty()) return existing
        if (existing.isEmpty()) return incoming.sortedByDescending { it.revision }
        val map = LinkedHashMap<Long, SvnCommit>(existing.size + incoming.size)
        for (c in existing) map[c.revision] = c
        for (c in incoming) map[c.revision] = c
        return map.values.sortedByDescending { it.revision }
    }

    fun clearAll(): Int {
        val dir = cacheDir()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json.gz") } ?: return 0
        var deleted = 0
        for (f in files) {
            if (f.delete()) deleted++
        }
        return deleted
    }
}
