package eu.kanade.tachiyomi.network

import org.junit.jupiter.api.io.TempDir
import xyz.nulldev.androidcompat.webkit.KcefWebSettings
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClearanceAgentsTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `records, falls back to parent domain, persists across instances, and clears`() {
        val file = tempDir.resolve("clearance-agents.tsv")
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/149.0.0.0 Safari/537.36"

        val writer = ClearanceAgents(file)
        writer.record(" .Example.ORG:443 ", ua)

        assertEquals("example.org", ClearanceAgents.normalizeDomain(" .Example.ORG:443 "))
        assertEquals(ua, writer.find("example.org"))
        assertEquals(ua, writer.find("sub.cdn.example.org"))
        assertNull(writer.find("other.org"))

        val reloaded = ClearanceAgents(file)
        assertEquals(ua, reloaded.find("img.example.org"))

        reloaded.clear("example.org")
        assertNull(reloaded.find("example.org"))
        assertNull(ClearanceAgents(file).find("example.org"))

        reloaded.record("a.example.net", ua)
        reloaded.record("b.example.net", ua)
        reloaded.clearAll()
        assertNull(ClearanceAgents(file).find("a.example.net"))
        assertNull(ClearanceAgents(file).find("b.example.net"))
    }

    @Test
    fun `builds matching Client Hints metadata and navigator platform for Chrome user agents`() {
        val winUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/149.0.7827.197 Safari/537.36"
        val winMeta = assertNotNull(KcefWebSettings.buildUserAgentMetadata(winUa))
        assertEquals("Windows", winMeta.platform)
        assertEquals("x86", winMeta.architecture)
        assertEquals("64", winMeta.bitness)
        assertFalse(winMeta.mobile)
        assertEquals("149.0.7827.197", winMeta.fullVersion)
        assertEquals("Win32", KcefWebSettings.navigatorPlatformFor(winUa))

        val macUa = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/148.0.0.0 Safari/537.36"
        val macMeta = assertNotNull(KcefWebSettings.buildUserAgentMetadata(macUa))
        assertEquals("macOS", macMeta.platform)
        assertFalse(macMeta.mobile)
        assertEquals("MacIntel", KcefWebSettings.navigatorPlatformFor(macUa))

        val androidUa = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/149.0.0.0 Mobile Safari/537.36"
        val androidMeta = assertNotNull(KcefWebSettings.buildUserAgentMetadata(androidUa))
        assertEquals("Android", androidMeta.platform)
        assertEquals("14.0.0", androidMeta.platformVersion)
        assertTrue(androidMeta.mobile)
        assertEquals("Linux armv81", KcefWebSettings.navigatorPlatformFor(androidUa))

        val linuxUa = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/149.0.0.0 Safari/537.36"
        val linuxMeta = assertNotNull(KcefWebSettings.buildUserAgentMetadata(linuxUa))
        assertEquals("Linux", linuxMeta.platform)
        assertFalse(linuxMeta.mobile)
        assertEquals("Linux x86_64", KcefWebSettings.navigatorPlatformFor(linuxUa))

        assertNull(KcefWebSettings.buildUserAgentMetadata("Dalvik/2.1.0 (Linux; U; Android 14)"))
        assertNull(KcefWebSettings.navigatorPlatformFor("CustomClient/1.0"))
    }

    @Test
    fun `resolves www alias and persists clearedAt timestamp alongside legacy 2-column entries`() {
        val file = tempDir.resolve("clearance-agents-ts.tsv")
        val legacyUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/145.0.0.0 Safari/537.36"
        val freshUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/147.0.0.0 Safari/537.36"
        file.toFile().writeText("legacy.example.org\t$legacyUa\n")

        val loaded = ClearanceAgents(file)
        assertEquals(legacyUa, loaded.find("legacy.example.org"))
        assertEquals(0L, loaded.findClearedAt("legacy.example.org"))

        val solvedAt = 1_798_743_219_000L
        loaded.record("www.alias-test.org", freshUa, solvedAt)
        assertEquals(freshUa, loaded.find("alias-test.org"))
        assertEquals(solvedAt, loaded.findClearedAt("alias-test.org"))

        val reloaded = ClearanceAgents(file)
        assertEquals(freshUa, reloaded.find("alias-test.org"))
        assertEquals(solvedAt, reloaded.findClearedAt("alias-test.org"))
        assertEquals(legacyUa, reloaded.find("legacy.example.org"))
        assertEquals(0L, reloaded.findClearedAt("legacy.example.org"))
    }
}
