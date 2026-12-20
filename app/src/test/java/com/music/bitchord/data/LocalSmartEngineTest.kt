package com.music.bitchord.data

import com.music.bitchord.playback.smart.AnalysisStore
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.TrackAnalysis
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSmartEngineTest {

    private val harmonicCompatibility by lazy {
        LocalSmartEngine::class.java
            .getDeclaredMethod("harmonicallyCompatible", String::class.java, String::class.java)
            .apply { isAccessible = true }
    }

    private fun compatible(left: String, right: String): Boolean =
        harmonicCompatibility.invoke(LocalSmartEngine, left, right) as Boolean

    @Test
    fun `major keys match at unison and a fifth but not semitone or whole tone clashes`() {
        assertTrue(compatible("C major", "C major"))
        assertTrue(compatible("C major", "G major"))
        assertFalse(compatible("C major", "C# major"))
        assertFalse(compatible("C major", "D major"))
    }

    @Test
    fun `minor shorthand keys match at unison and a fifth`() {
        assertTrue(compatible("Am", "Am"))
        assertTrue(compatible("Am", "Em"))
        assertFalse(compatible("Am", "A#m"))
        assertFalse(compatible("Am", "Bm"))
    }

    @Test
    fun `relative major and minor keys match without semitone clashes`() {
        assertTrue(compatible("C major", "A minor"))
        assertTrue(compatible("C major", "Em"))
        assertTrue(compatible("C", "Am"))
        assertFalse(compatible("C major", "C# minor"))
        assertFalse(compatible("C major", "C minor"))
    }

    @Test
    fun `newly saved shared analysis becomes visible after the missing cache expires`() {
        val directory = File("build/test-analysis-store-${UUID.randomUUID()}")
        val trackId = "issue-24-${UUID.randomUUID()}"
        try {
            val analyzerStore = AnalysisStore.shared(directory)
            val engineStore = AnalysisStore.shared(directory)
            assertSame(analyzerStore, engineStore)
            assertNull(featuresFor(engineStore, trackId, 1_000L))

            analyzerStore.save(
                trackId,
                TrackAnalysis(
                    status = TrackAnalysis.STATUS_READY,
                    trackId = trackId,
                    bpm = 123.0,
                    energyCurve = listOf(EnergySample(0.0, 0.5)),
                ),
            )

            val features = featuresFor(engineStore, trackId, 61_000L)
            assertNotNull(features)
            val bpm = features!!::class.java.getDeclaredField("bpm").apply { isAccessible = true }
            assertEquals(123.0, bpm.getDouble(features), 0.0)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun featuresFor(store: AnalysisStore, trackId: String, nowMs: Long): Any? {
        val method = LocalSmartEngine::class.java.getDeclaredMethod(
            "featuresFor",
            AnalysisStore::class.java,
            String::class.java,
            java.lang.Long.TYPE,
        ).apply { isAccessible = true }
        return method.invoke(LocalSmartEngine, store, trackId, nowMs)
    }
}
