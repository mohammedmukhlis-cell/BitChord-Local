package com.music.bitchord.data

import org.junit.Assert.assertFalse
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
}
