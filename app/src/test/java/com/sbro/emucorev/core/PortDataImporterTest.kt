// SPDX-FileCopyrightText: 2026 EmuCore Team
// SPDX-License-Identifier: GPL-2.0-or-later

package com.sbro.emucorev.core

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [29])
class PortDataImporterTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun zipFile(name: String, entries: Map<String, String>): File {
        val file = File(context.cacheDir, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, content) in entries) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    @Test fun wrappedZipImportsIntoNamedDataFolder() = runBlocking {
        val zip = zipFile(
            "SKATEVITA.zip",
            mapOf("SKATEVITA/sim.pak" to "sim", "SKATEVITA/movies/intro.mp4" to "movie")
        )
        val result = PortDataImporter.importZip(context, Uri.fromFile(zip)) { _, _, _ -> }
        assertEquals("SKATEVITA", result.folderName)
        assertEquals(2, result.fileCount)
        val data = File(EmulatorStorage.ux0DataRoot(context), "SKATEVITA")
        assertEquals("sim", File(data, "sim.pak").readText())
        assertTrue(File(data, "movies/intro.mp4").isFile)
    }

    @Test fun flatZipTakesArchiveNameAndReplacesExistingData() = runBlocking {
        val first = zipFile("PORTDATA.zip", mapOf("a.pak" to "old", "stale.pak" to "stale"))
        PortDataImporter.importZip(context, Uri.fromFile(first)) { _, _, _ -> }
        val second = zipFile("PORTDATA.zip", mapOf("a.pak" to "new"))
        val result = PortDataImporter.importZip(context, Uri.fromFile(second)) { _, _, _ -> }
        assertEquals("PORTDATA", result.folderName)
        val data = File(EmulatorStorage.ux0DataRoot(context), "PORTDATA")
        assertEquals("new", File(data, "a.pak").readText())
        assertFalse(File(data, "stale.pak").exists())
    }

    @Test fun unsafeEntriesAreNeverWrittenOutsideDataFolder() = runBlocking {
        val zip = zipFile(
            "EVIL.zip",
            mapOf("../escape.pak" to "escape", "EVIL/ok.pak" to "ok")
        )
        PortDataImporter.importZip(context, Uri.fromFile(zip)) { _, _, _ -> }
        val dataRoot = EmulatorStorage.ux0DataRoot(context)
        assertFalse(File(dataRoot.parentFile, "escape.pak").exists())
        assertTrue(File(dataRoot, "EVIL/ok.pak").isFile)
    }
}
