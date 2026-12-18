package com.music.bitchord.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class LocalNameGroupingTest {

    @Test
    fun groupsTrimmedCaseVariantsAndChoosesMostCommonDisplayName() {
        val groups = groupByNormalizedLocalName(
            listOf("Hip-Hop", " HIP-HOP ", "Hip-hop", " Hip-hop ", "Other", " "),
        ) { it }

        assertEquals(listOf("Hip-hop", "Other"), groups.map { it.first })
        assertEquals(
            listOf(listOf("Hip-Hop", " HIP-HOP ", "Hip-hop", " Hip-hop "), listOf("Other")),
            groups.map { it.second },
        )
    }

    @Test
    fun usesRootLocaleWhenNormalizingKeys() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val groups = groupByNormalizedLocalName(listOf("INDIE", "indie")) { it }

            assertEquals(1, groups.size)
            assertEquals(listOf("INDIE", "indie"), groups.single().second)
        } finally {
            Locale.setDefault(originalLocale)
        }
    }
}
