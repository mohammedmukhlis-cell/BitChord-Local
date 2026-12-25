package com.music.bitchord

import com.music.bitchord.data.AppUpdateChecker
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionComparisonTest {

    @Test
    fun `fork hotfix suffixes of the same base compare numerically`() {
        assertTrue(AppUpdateChecker.isNewer("1.11.1-local.2", "1.11.1-local.1"))
        assertFalse(AppUpdateChecker.isNewer("1.11.1-local.1", "1.11.1-local.2"))
        assertFalse(AppUpdateChecker.isNewer("1.11.1-local.2", "1.11.1-local.2"))
    }

    @Test
    fun `beta suffixes of the same base compare by trailing number`() {
        assertTrue(AppUpdateChecker.isNewer("1.11.1-beta3", "1.11.1-beta2"))
        assertTrue(AppUpdateChecker.isNewer("1.11.1-beta10", "1.11.1-beta2"))
        assertFalse(AppUpdateChecker.isNewer("1.11.1-beta2", "1.11.1-beta3"))
    }

    @Test
    fun `a plain release still beats a suffix of the same core`() {
        assertTrue(AppUpdateChecker.isNewer("1.11.1", "1.11.1-local.9"))
        assertTrue(AppUpdateChecker.isNewer("1.11.1", "1.11.1-beta3"))
        assertFalse(AppUpdateChecker.isNewer("1.11.1-beta3", "1.11.1"))
    }

    @Test
    fun `numeric fourth segments still outrank the base release`() {
        assertTrue(AppUpdateChecker.isNewer("1.11.1.2", "1.11.1"))
        assertTrue(AppUpdateChecker.isNewer("1.11.1.2", "1.11.1.1"))
        assertEquals(false, AppUpdateChecker.isNewer("1.11.1", "1.11.1.1"))
    }

    @Test
    fun `phone picks the newest eligible release, including a hotfix tag`() {
        val releases = Json.parseToJsonElement(
            """
            [
              {"tag_name":"v1.11.1-local.1","draft":false,"prerelease":false,"html_url":"https://x/1","assets":[]},
              {"tag_name":"v1.11.1-local.2","draft":false,"prerelease":false,"html_url":"https://x/2","assets":[]},
              {"tag_name":"v1.11.1-beta9","draft":false,"prerelease":true,"html_url":"https://x/b","assets":[]},
              {"tag_name":"v9.0.0","draft":true,"prerelease":false,"html_url":"https://x/d","assets":[]}
            ]
            """.trimIndent(),
        ).jsonArray
        val stable = AppUpdateChecker.findPhoneUpdate(releases, emptyList(), "BitChord-Local-", "1.11.1")
        assertEquals("1.11.1-local.2", stable?.version)

        val tester = AppUpdateChecker.findPhoneUpdate(releases, emptyList(), "BitChord-Local-", "1.11.1-beta2")
        assertEquals("1.11.1-local.2", tester?.version)

        val betasOnly = Json.parseToJsonElement(
            """
            [
              {"tag_name":"v1.11.1-beta2","draft":false,"prerelease":true,"html_url":"https://x/b2","assets":[]},
              {"tag_name":"v1.11.1-beta9","draft":false,"prerelease":true,"html_url":"https://x/b9","assets":[]}
            ]
            """.trimIndent(),
        ).jsonArray
        assertEquals(
            "1.11.1-beta9",
            AppUpdateChecker.findPhoneUpdate(betasOnly, emptyList(), "BitChord-Local-", "1.11.1-beta2")?.version,
        )
        assertNull(AppUpdateChecker.findPhoneUpdate(betasOnly, emptyList(), "BitChord-Local-", "1.11.1"))
    }

    @Test
    fun `phone ignores drafts and offers nothing when every release is older`() {
        val releases = Json.parseToJsonElement(
            """[{"tag_name":"v1.11.1","draft":true,"prerelease":false,"assets":[]}]""",
        ).jsonArray
        assertNull(AppUpdateChecker.findPhoneUpdate(releases, emptyList(), "BitChord-Local-", "1.11.1"))
    }

    @Test
    fun `phone prefers the newest release that actually has the APK`() {
        val releases = Json.parseToJsonElement(
            """
            [
              {"tag_name":"v1.12.0","draft":false,"prerelease":false,"html_url":"https://x/new","assets":[]},
              {"tag_name":"v1.11.2","draft":false,"prerelease":false,"html_url":"https://x/old","assets":[
                {"name":"BitChord-Local-v1.11.2.apk","browser_download_url":"https://x/apk","state":"uploaded"}
              ]}
            ]
            """.trimIndent(),
        ).jsonArray
        val update = AppUpdateChecker.findPhoneUpdate(releases, emptyList(), "BitChord-Local-", "1.11.1")
        assertEquals("1.11.2", update?.version)
        assertEquals("BitChord-Local-v1.11.2.apk", update?.asset?.name)
    }

    @Test
    fun `a local hotfix install is not treated as a GitHub beta`() {
        assertEquals(false, AppUpdateChecker.isPrereleaseInstall("1.11.1-local.2"))
        assertEquals(true, AppUpdateChecker.isPrereleaseInstall("1.11.1-beta2"))
        assertEquals(false, AppUpdateChecker.isPrereleaseInstall("1.11.1"))
    }
}
