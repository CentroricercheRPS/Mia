package mia.harness

import kotlin.test.Test
import kotlin.test.assertEquals

class InstallerTest {
    private val url = "https://example.com/manifest.json"

    @Test
    fun `the version is read between the markers, ignoring docker compose's own lines`() {
        val out = """
            Container mia-_installer-installer-run-66a1b2 Creating
            Container mia-_installer-installer-run-66a1b2 Created
            @@MIA-BEGIN@@
            {
              "version": "1.5.23",
              "url": "https://storage.googleapis.com/x.tar.gz"
            }
            @@MIA-END@@
        """.trimIndent()
        assertEquals("1.5.23", Installer.versionFrom(Installer.between(out), url))
    }

    @Test
    fun `a plain text body gives its first line`() {
        val out = "Container x Creating\r\n@@MIA-BEGIN@@\r\nv2.0.1\r\n\r\n@@MIA-END@@\r\n"
        assertEquals("2.0.1", Installer.versionFrom(Installer.between(out), url))
    }
}
