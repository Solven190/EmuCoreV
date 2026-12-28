// SPDX-FileCopyrightText: 2026 EmuCore Team
// SPDX-License-Identifier: GPL-2.0-or-later

package com.sbro.emucorev.core

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Imports homebrew port data (the folder a port expects under `ux0:data/`, such as
 * `SKATEVITA`) from a ZIP archive or a picked folder.
 *
 * The import is staged next to its destination and only moved into place once every
 * file copied cleanly, so a failed or cancelled import never damages data that is
 * already installed. Importing a folder that already exists replaces it.
 */
object PortDataImporter {

    data class Result(val folderName: String, val fileCount: Int, val totalBytes: Long)

    /** Progress in copied bytes; [totalBytes] is 0 when the source does not declare it. */
    fun interface Progress {
        fun onProgress(copiedBytes: Long, totalBytes: Long, currentPath: String)
    }

    suspend fun importZip(context: Context, uri: Uri, progress: Progress): Result {
        val displayName = DocumentPathResolver.getDisplayName(context, uri.toString())
        val fallbackName = validFolderName(displayName.substringBeforeLast('.', displayName))
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Archive is not readable")
        return stage(context) { staging ->
            var copied = 0L
            var files = 0
            ZipInputStream(input.buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    val path = safeEntryPath(entry.name)
                    if (path != null) {
                        val target = File(staging, path)
                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            copied += copyStream(zip, target) { chunk ->
                                progress.onProgress(copied + chunk, 0L, path)
                            }
                            files++
                            progress.onProgress(copied, 0L, path)
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            if (files == 0) throw IOException("Archive contains no files")
            // An archive wrapping everything in one folder names the data folder after
            // it; a flat archive takes the archive's own name.
            val children = staging.listFiles().orEmpty()
            val singleFolder = children.singleOrNull()?.takeIf { it.isDirectory }
            val folderName = validFolderName(singleFolder?.name) ?: fallbackName
                ?: throw IOException("Archive has no usable data folder name")
            StagedImport(singleFolder ?: staging, Result(folderName, files, copied))
        }
    }

    suspend fun importFolder(context: Context, treeUri: Uri, progress: Progress): Result {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("Folder is not readable")
        val folderName = validFolderName(root.name)
            ?: throw IOException("Folder has no usable data folder name")
        var totalBytes = 0L
        var fileCount = 0
        fun measure(dir: DocumentFile) {
            for (child in dir.listFiles()) {
                if (child.isDirectory) measure(child)
                else if (child.isFile) {
                    fileCount++
                    totalBytes += child.length().coerceAtLeast(0L)
                }
            }
        }
        measure(root)
        if (fileCount == 0) throw IOException("Folder contains no files")

        return stage(context) { staging ->
            var copied = 0L
            var files = 0
            suspend fun copyTree(dir: DocumentFile, targetDir: File, prefix: String) {
                for (child in dir.listFiles()) {
                    val name = child.name?.takeIf { it.isNotBlank() && it != "." && it != ".." }
                        ?: continue
                    val relative = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (child.isDirectory) {
                        val target = File(targetDir, name).apply { mkdirs() }
                        copyTree(child, target, relative)
                    } else if (child.isFile) {
                        val target = File(targetDir, name)
                        val stream = context.contentResolver.openInputStream(child.uri)
                            ?: throw IOException("Cannot read $relative")
                        stream.use {
                            copied += copyStream(it, target) { chunk ->
                                progress.onProgress(copied + chunk, totalBytes, relative)
                            }
                        }
                        files++
                        progress.onProgress(copied, totalBytes, relative)
                    }
                }
            }
            copyTree(root, staging, "")
            if (files == 0) throw IOException("Folder contains no files")
            StagedImport(staging, Result(folderName, files, copied))
        }
    }

    private data class StagedImport(val source: File, val result: Result)

    /** Runs [fill] into a staging folder, then swaps the result into `ux0:data/`. */
    private suspend fun stage(
        context: Context,
        fill: suspend (File) -> StagedImport
    ): Result {
        val dataRoot = EmulatorStorage.ux0DataRoot(context)
        val staging = File(dataRoot, ".import-${UUID.randomUUID()}")
        val backup = File(dataRoot, ".replaced-${UUID.randomUUID()}")
        var destination: File? = null
        try {
            if (!staging.mkdirs()) throw IOException("Cannot create import staging folder")
            val staged = fill(staging)
            currentCoroutineContext().ensureActive()
            val target = File(dataRoot, staged.result.folderName)
            destination = target
            if (target.exists() && !target.renameTo(backup)) {
                throw IOException("Cannot replace existing ${staged.result.folderName} data")
            }
            if (!staged.source.renameTo(target)) {
                if (backup.exists()) backup.renameTo(target)
                throw IOException("Cannot move imported ${staged.result.folderName} data into place")
            }
            backup.deleteRecursively()
            staging.deleteRecursively()
            return staged.result
        } catch (error: Exception) {
            staging.deleteRecursively()
            val target = destination
            if (target != null && !target.exists() && backup.exists()) {
                backup.renameTo(target)
            }
            throw error
        }
    }

    private suspend fun copyStream(
        input: InputStream,
        target: File,
        onChunk: (Long) -> Unit
    ): Long {
        var copied = 0L
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        target.outputStream().buffered().use { output ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                output.write(buffer, 0, read)
                copied += read
                onChunk(copied)
            }
        }
        return copied
    }

    /** Normalized archive path, or null for entries that must never be written. */
    private fun safeEntryPath(name: String): String? {
        val normalized = name.replace('\\', '/').trim('/')
        if (normalized.isEmpty() || normalized.startsWith("__MACOSX/")) return null
        val segments = normalized.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        return normalized
    }

    private fun validFolderName(name: String?): String? =
        name?.trim()?.takeIf {
            it.isNotEmpty() && it != "." && it != ".." &&
                !it.contains('/') && !it.contains('\\') && !it.startsWith(".")
        }

    private const val COPY_BUFFER_BYTES = 256 * 1024
}
