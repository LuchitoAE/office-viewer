package dev.aquino.officeviewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseTest {
    @Test
    fun comparesVersionsNumerically() {
        assertTrue(isNewer("0.10.0", "0.9.9"))
        assertTrue(isNewer("1.0.0", "0.99.0"))
        assertFalse(isNewer("0.1.0", "0.1.0"))
        assertFalse(isNewer("0.1.0", "0.1.1"))
        assertFalse(isNewer("beta", "0.1.0"))
    }

    @Test
    fun readsGitHubRelease() {
        val json = """{"tag_name":"v0.2.0","body":"Novedades\n","assets":[
            {"name":"notas.txt","browser_download_url":"https://x/notas.txt"},
            {"name":"office-viewer-0.2.0.apk","digest":"sha256:abc","browser_download_url":"https://x/a.apk"}]}"""
        assertEquals(Release("0.2.0", "Novedades", "https://x/a.apk", "abc"), releaseFromJson(json))
    }

    @Test
    fun ignoresReleaseWithoutVerifiableApk() {
        assertNull(releaseFromJson("""{"tag_name":"v0.2.0","assets":[]}"""))
        assertNull(
            releaseFromJson(
                """{"tag_name":"v0.2.0","assets":[{"name":"a.apk","browser_download_url":"https://x/a.apk"}]}""",
            ),
        )
    }
}
