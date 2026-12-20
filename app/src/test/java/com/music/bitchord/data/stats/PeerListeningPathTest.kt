package com.music.bitchord.data.stats

import android.content.ContextWrapper
import java.io.File
import java.nio.file.Files
import java.time.format.DateTimeParseException
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class PeerListeningPathTest {

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = Files.createTempDirectory("peer-listening-path-test").toFile()
        PeerListening.init(object : ContextWrapper(null) {
            override fun getFilesDir(): File = this@PeerListeningPathTest.filesDir
        })
    }

    @After
    fun tearDown() {
        filesDir.deleteRecursively()
    }

    @Test
    fun removeDeviceRejectsTraversalIdentifiers() {
        assertThrows(IllegalArgumentException::class.java) {
            PeerListening.removeDevice("../outside")
        }
        assertFalse(File(filesDir.parentFile, "outside").exists())
    }

    @Test
    fun monthPathsRequireCanonicalYearMonth() {
        assertThrows(DateTimeParseException::class.java) {
            PeerListening.removeMonth("valid-device", "../outside")
        }
        assertThrows(RuntimeException::class.java) {
            PeerListening.putMonth("valid-device", "name", 1L, "2026-1", byteArrayOf(), "hash")
        }
        assertFalse(File(filesDir.parentFile, "outside.json").exists())
    }
}
