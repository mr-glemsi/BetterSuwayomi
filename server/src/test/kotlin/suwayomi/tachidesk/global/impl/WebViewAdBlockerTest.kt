package suwayomi.tachidesk.global.impl

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebViewAdBlockerTest {
    @Test
    fun `loads bundled blocklist and blocks known third-party ad and popunder subresources`() {
        val engine = WebViewAdBlockEngine { File("unused-nonexistent-hosts.txt") }
        val pageUrl = "https://www.mangasite.example/series/1"

        assertTrue(WebViewAdBlocker.bundledDomainCount() > 10_000)
        assertTrue(engine.shouldBlockResource("https://cdn.popads.net/pop.js", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://syndication.exoclick.com/ads.js", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://www.highperformanceformat.com/abc/invoke.js", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://ads.randomnet.xyz/banner.js", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://reklam.other.com/widget.js", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://unknown-cdn.net/pagead/ads.js?slot=1", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://creative.strpst.com/widget.js", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://img.doppiocdn.com/live/cam.jpg", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://go.rmhfrtnd.com/promo", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://cdn.bngpt.com/embed.js", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://stripchat.com/check", pageUrl, isMainFrame = false))
        assertTrue(engine.shouldBlockResource("https://go.mnaspm.com/api", pageUrl, isMainFrame = false))
    }

    @Test
    fun `never blocks main frame, cloudflare, captcha, cdn, or first-party resources`() {
        val engine = WebViewAdBlockEngine { File("unused-nonexistent-hosts.txt") }
        val pageUrl = "https://www.mangasite.co.uk/chapter/5"

        assertFalse(engine.shouldBlockResource("https://popads.net/", pageUrl, isMainFrame = true))
        assertFalse(engine.shouldBlockResource("https://challenges.cloudflare.com/turnstile/v0/api.js", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://cloudflare.com/cdn-cgi/challenge-platform/h/g", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://js.hcaptcha.com/1/api.js", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://www.recaptcha.net/recaptcha/api.js", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://www.gstatic.com/recaptcha/releases/abc.js", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://cdn.discordapp.com/attachments/1/2/img.png", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://discord.com/assets/app.js", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://cdn.b-cdn.net/covers/1.webp", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://i.imgur.com/cover.png", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://img.mangasite.co.uk/pages/001.webp", pageUrl, isMainFrame = false))
        assertFalse(engine.shouldBlockResource("https://ads.mangasite.co.uk/local-promo.js", pageUrl, isMainFrame = false))
        assertTrue(WebViewAdBlocker.isChallengeUrl("https://www.mangasite.co.uk/cdn-cgi/challenge-platform/h/g"))
        assertTrue(WebViewAdBlocker.isChallengeUrl("https://challenges.cloudflare.com/turnstile/v0/api.js"))
        assertFalse(WebViewAdBlocker.isChallengeUrl(pageUrl))
    }

    @Test
    fun `respects session and permanent host exceptions with persistence`(
        @TempDir tempDir: Path,
    ) {
        val storeFile = tempDir.resolve("webview-adblock-disabled.txt").toFile()
        val engine = WebViewAdBlockEngine { storeFile }
        val pageUrl = "https://www.testmanga.org/read"
        val adUrl = "https://popads.net/pop.js"

        assertTrue(engine.shouldBlockResource(adUrl, pageUrl, isMainFrame = false))

        assertFalse(
            engine.shouldBlockResource(
                adUrl,
                pageUrl,
                isMainFrame = false,
                sessionDisabledHosts = setOf("testmanga.org"),
            ),
        )
        assertFalse(engine.isPermanentlyDisabled("testmanga.org"))

        engine.setPermanentlyDisabled("https://WWW.TestManga.org/path", true)
        assertTrue(engine.isPermanentlyDisabled("testmanga.org"))
        assertFalse(engine.shouldBlockResource(adUrl, pageUrl, isMainFrame = false))
        assertTrue(storeFile.isFile)
        assertEquals("testmanga.org", storeFile.readText().trim())

        val reloadedEngine = WebViewAdBlockEngine { storeFile }
        assertTrue(reloadedEngine.isPermanentlyDisabled("testmanga.org"))
        assertFalse(reloadedEngine.shouldBlockResource(adUrl, pageUrl, isMainFrame = false))

        reloadedEngine.setPermanentlyDisabled("testmanga.org", false)
        assertFalse(reloadedEngine.isPermanentlyDisabled("testmanga.org"))
        assertTrue(reloadedEngine.shouldBlockResource(adUrl, pageUrl, isMainFrame = false))
    }

    @Test
    fun `detects English and Turkish anti-adblock messages without false positives`() {
        assertTrue(WebViewAdBlocker.detectAntiAdblockNotice("Please disable your adblocker to continue reading."))
        assertTrue(WebViewAdBlocker.detectAntiAdblockNotice("AdBlock detected! Turn off ad block and refresh."))
        assertTrue(WebViewAdBlocker.detectAntiAdblockNotice("Lütfen reklam engelleyicinizi kapatın ve sayfayı yenileyin."))
        assertTrue(WebViewAdBlocker.detectAntiAdblockNotice("Reklam engelleyici algılandı."))

        assertFalse(WebViewAdBlocker.detectAntiAdblockNotice("Verify you are human by completing the action below. Cloudflare"))
        assertFalse(WebViewAdBlocker.detectAntiAdblockNotice("Chapter 42 - The hero tried to block the attack cleanly."))
        assertFalse(WebViewAdBlocker.detectAntiAdblockNotice(""))
    }
}
