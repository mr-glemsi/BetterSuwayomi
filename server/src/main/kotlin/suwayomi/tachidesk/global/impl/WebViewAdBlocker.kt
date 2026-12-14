package suwayomi.tachidesk.global.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

internal class WebViewAdBlockEngine(
    private val storageFileProvider: () -> File,
) {
    private val logger = KotlinLogging.logger {}
    private val storeLock = Any()

    @Volatile
    private var loaded = false
    private val permanentDisabledHosts = ConcurrentHashMap.newKeySet<String>()

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(storeLock) {
            if (loaded) return
            val file =
                runCatching { storageFileProvider() }
                    .onFailure { logger.warn(it) { "Failed to resolve WebView adblock storage file" } }
                    .getOrNull()
            if (file != null && file.isFile) {
                runCatching {
                    file.readLines().forEach { line ->
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
                        val normalized = WebViewAdBlocker.normalizeHost(trimmed)
                        if (normalized.isNotEmpty()) {
                            permanentDisabledHosts.add(normalized)
                        }
                    }
                }.onFailure { logger.warn(it) { "Failed to load WebView adblock disabled hosts from $file" } }
            }
            loaded = true
        }
    }

    private fun persistLocked() {
        val target = storageFileProvider()
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val temp = File(parent ?: File("."), "${target.name}.tmp")
        val content = permanentDisabledHosts.sorted().joinToString("\n")
        temp.writeText(content)
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    fun isPermanentlyDisabled(host: String): Boolean {
        val norm = WebViewAdBlocker.normalizeHost(host)
        if (norm.isEmpty()) return false
        ensureLoaded()
        return norm in permanentDisabledHosts
    }

    fun setPermanentlyDisabled(
        host: String,
        disabled: Boolean,
    ) {
        val norm = WebViewAdBlocker.normalizeHost(host)
        if (norm.isEmpty()) return
        ensureLoaded()
        synchronized(storeLock) {
            val changed =
                if (disabled) {
                    permanentDisabledHosts.add(norm)
                } else {
                    permanentDisabledHosts.remove(norm)
                }
            if (changed) {
                runCatching { persistLocked() }
                    .onFailure { logger.warn(it) { "Failed to save WebView adblock disabled hosts" } }
            }
        }
    }

    fun shouldBlockResource(
        requestUrl: String,
        pageUrl: String?,
        isMainFrame: Boolean,
        sessionDisabledHosts: Set<String> = emptySet(),
    ): Boolean {
        if (isMainFrame) return false
        if (!WebViewAdBlocker.isHttpOrHttps(requestUrl)) return false

        val requestHost = WebViewAdBlocker.normalizeHost(requestUrl)
        if (requestHost.isEmpty()) return false
        if (WebViewAdBlocker.hostMatchesSet(requestHost, WebViewAdBlocker.NEVER_BLOCK_DOMAINS)) {
            return false
        }

        val siteHost = WebViewAdBlocker.normalizeHost(pageUrl)
        if (siteHost.isNotEmpty()) {
            if (siteHost in sessionDisabledHosts || isPermanentlyDisabled(siteHost)) {
                return false
            }
            if (WebViewAdBlocker.isSameSite(requestHost, siteHost)) {
                return false
            }
        }

        return WebViewAdBlocker.matchesAdRule(requestUrl, requestHost)
    }
}

object WebViewAdBlocker {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by injectLazy()
    private val engine = WebViewAdBlockEngine { File(applicationDirs.dataRoot, "webview-adblock-disabled.txt") }

    private val MULTI_PART_TLDS =
        setOf(
            "co.uk",
            "org.uk",
            "me.uk",
            "ac.uk",
            "com.tr",
            "net.tr",
            "org.tr",
            "gen.tr",
            "web.tr",
            "biz.tr",
            "com.br",
            "net.br",
            "org.br",
            "co.jp",
            "ne.jp",
            "or.jp",
            "com.au",
            "net.au",
            "org.au",
            "co.kr",
            "or.kr",
            "co.id",
            "web.id",
            "com.cn",
            "net.cn",
            "org.cn",
            "com.tw",
            "com.hk",
            "com.sg",
            "com.mx",
            "com.ar",
            "co.in",
            "net.in",
            "org.in",
            "co.za",
            "co.nz",
            "org.nz",
        )

    internal val NEVER_BLOCK_DOMAINS =
        setOf(
            "cloudflare.com",
            "challenges.cloudflare.com",
            "cloudflareinsights.com",
            "hcaptcha.com",
            "recaptcha.net",
            "google.com",
            "gstatic.com",
            "googleapis.com",
            "jsdelivr.net",
            "cdnjs.cloudflare.com",
            "unpkg.com",
            "jquery.com",
            "fontawesome.com",
            "discord.com",
            "discordapp.com",
            "anilist.co",
            "myanimelist.net",
            "mangadex.org",
            "b-cdn.net",
            "bunny.net",
            "cloudfront.net",
            "fastly.net",
            "imgur.com",
            "r2.dev",
            "amazonaws.com",
            "wp.com",
            "gravatar.com",
            "github.com",
            "githubusercontent.com",
            "paypal.com",
            "stripe.com",
            "patreon.com",
            "ko-fi.com",
        )

    internal val AD_DOMAINS =
        setOf(
            "popads.net",
            "popcash.net",
            "popunder.net",
            "propellerads.com",
            "propellerclick.com",
            "propu.sh",
            "monetag.com",
            "onclickalgo.com",
            "onclickmax.com",
            "onclickperformance.com",
            "onclkds.com",
            "adcash.com",
            "hilltopads.net",
            "hilltopads.com",
            "clickadu.com",
            "clickadilla.com",
            "clksite.com",
            "admaven.com",
            "ad-maven.com",
            "galaksion.com",
            "adspyglass.com",
            "adsterra.com",
            "highperformanceformat.com",
            "highcpmgate.com",
            "highcpmrevenuegate.com",
            "profitablegatecpm.com",
            "profitabledisplaynetwork.com",
            "topcreativeformat.com",
            "effectivegatecpm.com",
            "effectivedisplayformat.com",
            "highrevenuegate.com",
            "realsrv.com",
            "magsrv.com",
            "exoclick.com",
            "exosrv.com",
            "exdynsrv.com",
            "juicyads.com",
            "trafficjunky.com",
            "trafficjunky.net",
            "trafficstars.com",
            "tsyndicate.com",
            "trafficfactory.biz",
            "ero-advertising.com",
            "adskeeper.com",
            "adskeeper.co.uk",
            "mgid.com",
            "taboola.com",
            "outbrain.com",
            "revcontent.com",
            "zedo.com",
            "bidvertiser.com",
            "infolinks.com",
            "pubfuture.com",
            "pubfuture-ad.com",
            "vdo.ai",
            "playwire.com",
            "freestar.com",
            "ezoic.net",
            "ezojs.com",
            "mediavine.com",
            "adthrive.com",
            "raptive.com",
            "snigelweb.com",
            "intergient.com",
            "nitropay.com",
            "venatusmedia.com",
            "adnxs.com",
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "google-analytics.com",
            "googletagmanager.com",
            "amazon-adsystem.com",
            "criteo.com",
            "criteo.net",
            "rubiconproject.com",
            "pubmatic.com",
            "openx.net",
            "casalemedia.com",
            "adsrvr.org",
            "smartadserver.com",
            "tapad.com",
            "moatads.com",
            "scorecardresearch.com",
            "quantserve.com",
            "histats.com",
            "statcounter.com",
            "mc.yandex.ru",
            "an.yandex.ru",
            "pushame.com",
            "pushnest.com",
            "notifpush.com",
            "a-ads.com",
            "coinzilla.com",
            "bitmedia.io",
            "adroll.com",
            "sharethrough.com",
            "33across.com",
            "lijit.com",
            "sovrn.com",
            "indexww.com",
            "spotxchange.com",
            "teads.tv",
            "undertone.com",
            "yieldmo.com",
            "gumgum.com",
            "triplelift.com",
            "kargo.com",
            "media.net",
            "adform.net",
            "serving-sys.com",
            "flashtalking.com",
            "2mdn.net",
            "reklamstore.com",
            "admatic.com.tr",
            "wordego.com",
            "pubadx.com",
            "adtarget.com.tr",
            "gelirortaklari.com",
            "disqusads.com",
            "bidgear.com",
            "acscdn.com",
            "acint.net",
            "adtng.com",
            "adsco.re",
            "adspyglass.net",
            "pemsrv.com",
            "wpadmngr.com",
            "richpush.co",
            "richads.com",
            "mybid.io",
            "kadam.net",
            "evadav.com",
            "rollerads.com",
            "push.house",
            "dolohen.com",
            "alwingulla.com",
            "glizauvo.net",
            "tzegilo.com",
            "thaudray.com",
            "izooto.com",
            "gravitec.net",
            "webpushs.com",
            "s-onetag.com",
            "onetag-sys.com",
            "360yield.com",
            "bluekai.com",
            "demdex.net",
            "krxd.net",
            "rlcdn.com",
            "crwdcntrl.net",
            "liadm.com",
            "id5-sync.com",
            "bidswitch.net",
            "contextweb.com",
            "yieldlab.net",
            "seedtag.com",
            "outbrainimg.com",
            "taboolasyndication.com",
            "doubleverify.com",
            "adsafeprotected.com",
            "hotjar.com",
            "clarity.ms",
            "stripchat.com",
            "strpst.com",
            "doppiocdn.com",
            "doppiocdn.org",
            "doppiocdn.net",
            "rmhfrtnd.com",
            "xlirdr.com",
            "mnaspm.com",
            "bngpt.com",
            "bongacams.com",
            "chaturbate.com",
            "crakrevenue.com",
            "livejasmin.com",
            "dditscdn.com",
            "camsoda.com",
            "cam4.com",
            "stripst.com",
            "adnium.com",
            "plugrush.com",
            "jerkmate.com",
        )

    private val BUNDLED_AD_DOMAINS: Set<String> by lazy {
        val loaded = HashSet<String>(85_000)
        loaded.addAll(AD_DOMAINS)
        val stream = WebViewAdBlocker::class.java.getResourceAsStream("/webview-adblock-domains.txt.gz")
        if (stream == null) {
            logger.warn { "Bundled WebView adblock list not found, using fallback rules only" }
        } else {
            runCatching {
                GZIPInputStream(stream).bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { raw ->
                        val domain = raw.trim()
                        if (domain.isNotEmpty() && !hostMatchesSet(domain, NEVER_BLOCK_DOMAINS)) {
                            loaded.add(domain)
                        }
                    }
                }
                logger.info { "Loaded ${loaded.size} WebView adblock domains" }
            }.onFailure {
                logger.warn(it) { "Failed to load bundled WebView adblock domain list" }
            }
        }
        loaded
    }

    internal fun bundledDomainCount(): Int = BUNDLED_AD_DOMAINS.size

    private val AD_SUBDOMAIN_PREFIXES =
        listOf(
            "ads.",
            "ad.",
            "adserver.",
            "adservice.",
            "adsystem.",
            "adtrack.",
            "adclick.",
            "pop.",
            "pops.",
            "popunder.",
            "banners.",
            "banner.",
            "trk.",
            "tracker.",
            "track.",
            "pixel.",
            "analytics.",
            "metrics.",
            "telemetry.",
            "syndication.",
            "reklam.",
        )

    private val AD_URL_PATH_REGEX =
        Regex(
            """/(?:pagead/|adserver/|popunder|pop\.js\b|ads\.js\b|adsbygoogle|prebid|vast\.xml|ad_banner|adbanner|banner_ad|show_ads|adview|adclick|clicktrack)""",
            RegexOption.IGNORE_CASE,
        )

    internal const val COSMETIC_HIDE_CSS =
        ".adsbygoogle,ins.adsbygoogle,[id^=\"google_ads_iframe\"],[id^=\"div-gpt-ad\"],a[rel~=\"sponsored\"],.c-ads,.kln,.ad-container,.ad-wrapper,.ad-slot,.ad-banner,.ads-banner,.sticky-ad,.floating-ad,.floating-banner,.popup-ad,.overlay-ad,iframe[src*=\"doubleclick.net\"],iframe[src*=\"googlesyndication.com\"],iframe[src*=\"exoclick.com\"],iframe[src*=\"adsterra\"],iframe[src*=\"popads\"],iframe[src*=\"a-ads.com\"],iframe[src*=\"stripchat\"],iframe[src*=\"chaturbate\"],iframe[src*=\"bongacams\"],iframe[src*=\"strpst\"],iframe[src*=\"rmhfrtnd\"],iframe[src*=\"tsyndicate\"],iframe[src*=\"magsrv\"],iframe[src*=\"realsrv\"],iframe[src*=\"bngpt\"],iframe[src*=\"juicyads\"],iframe[src*=\"trafficjunky\"],iframe[src*=\"trafficstars\"],iframe[src*=\"exosrv\"],iframe[src*=\"adspyglass\"],iframe[src*=\"hilltopads\"],iframe[src*=\"monetag\"],iframe[src*=\"propeller\"],iframe[src*=\"clickadu\"],iframe[src*=\"pubfuture\"]{display:none!important;visibility:hidden!important;height:0!important;min-height:0!important;max-height:0!important;overflow:hidden!important;pointer-events:none!important;}"

    private val ANTI_ADBLOCK_PATTERNS =
        listOf(
            Regex("""\b(?:disable|turn\s+off|pause|deactivate)\s+(?:your\s+)?ad[\s-]*block(?:er|ing)?\b""", RegexOption.IGNORE_CASE),
            Regex("""\bad[\s-]*block(?:er|ing)?\s+(?:is\s+)?detected\b""", RegexOption.IGNORE_CASE),
            Regex("""\byou(?:'re|\s+are)\s+using\s+an?\s+ad[\s-]*block(?:er)?\b""", RegexOption.IGNORE_CASE),
            Regex("""\bplease\s+whitelist\s+(?:this|our)\s+(?:site|website|domain)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bdetected\s+(?:an?\s+)?ad[\s-]*block(?:er)?\b""", RegexOption.IGNORE_CASE),
            Regex(
                """reklam\s+engelleyici(?:nizi|yi)?\s*(?:l[üu]tfen\s+)?(?:kapat(?:[ıi]n(?:[ıi]z)?)?|devre\s*d[ıi][şs][ıi]\s*b[ıi]rak)""",
                RegexOption.IGNORE_CASE,
            ),
            Regex("""reklam\s+engelleyici(?:niz)?\s+alg[ıi]land[ıi]""", RegexOption.IGNORE_CASE),
            Regex("""reklam\s+engelleyici(?:nizi|yi)?\s+kullan(?:d[ıi][ğg]|yorsunuz)""", RegexOption.IGNORE_CASE),
            Regex("""\badblock(?:'?[ıiuü]n[ıiuü]?|'?[ıiuü])?\s+(?:kapat|devre\s*d[ıi][şs][ıi])""", RegexOption.IGNORE_CASE),
        )

    internal fun isHttpOrHttps(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    fun normalizeHost(urlOrHost: String?): String {
        val raw = urlOrHost?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val schemeIdx = raw.indexOf("://")
        val authorityAndRest =
            if (schemeIdx >= 0) {
                val scheme = raw.substring(0, schemeIdx).lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") return ""
                raw.substring(schemeIdx + 3)
            } else {
                raw
            }
        val endIdx = authorityAndRest.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (endIdx >= 0) authorityAndRest.substring(0, endIdx) else authorityAndRest
        val withoutUserInfo = authority.substringAfterLast('@')
        val hostPart =
            if (withoutUserInfo.startsWith("[")) {
                withoutUserInfo.substringAfter('[').substringBefore(']')
            } else {
                withoutUserInfo.substringBefore(':')
            }
        return hostPart
            .lowercase(Locale.ROOT)
            .trimEnd('.')
            .removePrefix("www.")
    }

    internal fun registrableSite(host: String): String {
        if (host.isEmpty()) return ""
        val labels = host.split('.').filter { it.isNotEmpty() }
        if (labels.size <= 2) return host
        val tail2 = "${labels[labels.size - 2]}.${labels[labels.size - 1]}"
        return if (tail2 in MULTI_PART_TLDS && labels.size >= 3) {
            "${labels[labels.size - 3]}.$tail2"
        } else {
            tail2
        }
    }

    internal fun isSameSite(
        hostA: String,
        hostB: String,
    ): Boolean {
        if (hostA.isEmpty() || hostB.isEmpty()) return false
        if (hostA == hostB) return true
        return registrableSite(hostA) == registrableSite(hostB)
    }

    internal fun hostMatchesSet(
        host: String,
        set: Set<String>,
    ): Boolean {
        if (host.isEmpty()) return false
        if (host in set) return true
        var idx = host.indexOf('.')
        while (idx >= 0) {
            val parent = host.substring(idx + 1)
            if (parent in set) return true
            idx = host.indexOf('.', idx + 1)
        }
        return false
    }

    internal fun matchesAdRule(
        requestUrl: String,
        requestHost: String,
    ): Boolean {
        if (hostMatchesSet(requestHost, BUNDLED_AD_DOMAINS)) return true
        if (AD_SUBDOMAIN_PREFIXES.any { requestHost.startsWith(it) }) return true
        val schemeIdx = requestUrl.indexOf("://")
        val afterScheme = if (schemeIdx >= 0) requestUrl.substring(schemeIdx + 3) else requestUrl
        val pathIdx = afterScheme.indexOf('/')
        if (pathIdx >= 0) {
            val pathAndQuery = afterScheme.substring(pathIdx)
            if (AD_URL_PATH_REGEX.containsMatchIn(pathAndQuery)) return true
        }
        return false
    }

    fun isChallengeUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        if (raw.contains("/cdn-cgi/", ignoreCase = true)) return true
        val host = normalizeHost(raw)
        return host.isNotEmpty() && hostMatchesSet(host, NEVER_BLOCK_DOMAINS)
    }

    fun isPermanentlyDisabled(host: String): Boolean = engine.isPermanentlyDisabled(host)

    fun setPermanentlyDisabled(
        host: String,
        disabled: Boolean,
    ) = engine.setPermanentlyDisabled(host, disabled)

    fun shouldBlockResource(
        requestUrl: String,
        pageUrl: String?,
        isMainFrame: Boolean,
        sessionDisabledHosts: Set<String> = emptySet(),
    ): Boolean = engine.shouldBlockResource(requestUrl, pageUrl, isMainFrame, sessionDisabledHosts)

    fun detectAntiAdblockNotice(visibleText: String?): Boolean {
        if (visibleText.isNullOrBlank()) return false
        return ANTI_ADBLOCK_PATTERNS.any { it.containsMatchIn(visibleText) }
    }
}
