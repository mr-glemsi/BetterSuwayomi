package eu.kanade.tachiyomi.network

import android.content.Context
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.withLock
import java.net.CookieStore
import java.net.HttpCookie
import java.net.URI
import java.util.concurrent.locks.ReentrantLock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// from TachiWeb-Server
class PersistentCookieStore(
    context: Context,
) : CookieStore {
    private val cookieMap = mutableMapOf<String, List<Cookie>>()
    private val prefs = context.getSharedPreferences("cookie_store", Context.MODE_PRIVATE)

    private val lock = ReentrantLock()

    init {
        lock.withLock {
            val domains =
                prefs.all.keys
                    .map { it.substringBeforeLast(".") }
                    .toSet()
            val domainsToSave = mutableSetOf<String>()
            domains.forEach { domain ->
                val cookies = prefs.getStringSet(domain, emptySet())
                if (!cookies.isNullOrEmpty()) {
                    try {
                        val url =
                            "https://$domain".toHttpUrlOrNull()
                                ?: "http://$domain".toHttpUrlOrNull()
                                ?: return@forEach
                        val nonExpiredCookies =
                            cookies
                                .mapNotNull { Cookie.parse(url, it) }
                                .filter { !it.hasExpired() }
                                .groupBy { it.domain.lowercase() }
                                .mapValues { it.value.distinctBy { c -> c.name to c.path } }
                        nonExpiredCookies.forEach { (parsedDomain, parsedCookies) ->
                            val merged =
                                (cookieMap[parsedDomain].orEmpty() + parsedCookies)
                                    .distinctBy { c -> c.name to c.path }
                            cookieMap[parsedDomain] = merged
                            domainsToSave.add(parsedDomain)
                        }
                        domainsToSave.add(domain)
                    } catch (_: Exception) {
                        // Ignore
                    }
                }
            }
            saveToDisk(domainsToSave)
        }
    }

    fun addAll(
        url: HttpUrl,
        cookies: List<Cookie>,
        synchronous: Boolean = false,
    ) {
        addAllBatch(cookies, synchronous)
    }

    fun addAllBatch(
        cookies: List<Cookie>,
        synchronous: Boolean = false,
    ) {
        if (cookies.isEmpty()) {
            return
        }
        lock.withLock {
            val domainsToSave = mutableSetOf<String>()
            // Append or replace the cookies for each domain in one disk flush.
            for (cookie in cookies) {
                upsertCookieLocked(cookie, domainsToSave)
            }

            saveToDisk(domainsToSave.toSet(), synchronous)
        }
    }

    private fun wwwAlias(domain: String): String = if (domain.startsWith("www.")) domain.removePrefix("www.") else "www.$domain"

    private fun upsertCookieLocked(
        cookie: Cookie,
        domainsToSave: MutableSet<String>,
    ) {
        val domain = cookie.domain.lowercase()
        val cookiesForDomain = cookieMap[domain].orEmpty().toMutableList()
        // Find a cookie with the same name and path. Replace it if found, otherwise add a new one.
        val pos = cookiesForDomain.indexOfFirst { it.name == cookie.name && it.path == cookie.path }
        if (pos == -1) {
            cookiesForDomain.add(cookie)
        } else {
            cookiesForDomain[pos] = cookie
        }
        cookieMap[domain] = cookiesForDomain
        domainsToSave.add(domain)

        if (cookie.name in CloudflareInterceptor.COOKIE_NAMES) {
            val aliasDomain = wwwAlias(domain)
            val aliasCookies = cookieMap[aliasDomain]
            if (aliasCookies != null) {
                val filtered = aliasCookies.filterNot { it.name == cookie.name }
                if (filtered.size != aliasCookies.size) {
                    if (filtered.isEmpty()) {
                        cookieMap.remove(aliasDomain)
                    } else {
                        cookieMap[aliasDomain] = filtered
                    }
                    domainsToSave.add(aliasDomain)
                }
            }
        }
    }

    override fun removeAll(): Boolean =
        lock.withLock {
            val wasNotEmpty = cookieMap.isNotEmpty()
            prefs.edit().clear().apply()
            cookieMap.clear()
            wasNotEmpty
        }

    fun remove(uri: URI) {
        val url = uri.toURL()
        lock.withLock {
            prefs.edit().remove(url.host).apply()
            cookieMap.remove(url.host)
        }
    }

    override fun get(uri: URI): List<HttpCookie> {
        val url = uri.toURL()
        return get(url.toHttpUrlOrNull()!!).map {
            it.toHttpCookie()
        }
    }

    fun get(url: HttpUrl): List<Cookie> =
        lock.withLock {
            val host = url.host.lowercase()
            cookieMap.entries
                .filter { entry ->
                    val key = entry.key.lowercase()
                    host == key ||
                        host.endsWith(".$key") ||
                        (key.startsWith("www.") && host == key.removePrefix("www."))
                }.flatMap { it.value }
                .filter { !it.hasExpired() && (!it.secure || url.isHttps) && it.matchesPath(url.encodedPath) }
                .groupBy { it.name }
                .values
                .map { candidates ->
                    candidates.maxWith(
                        compareBy<Cookie> { it.domain.equals(host, ignoreCase = true) }
                            .thenBy { it.path.length }
                            .thenBy { it.expiresAt },
                    )
                }
        }

    override fun add(
        uri: URI?,
        cookie: HttpCookie,
    ) {
        lock.withLock {
            val parsedCookie = cookie.toCookie(uri?.host) ?: return@withLock
            val domainsToSave = mutableSetOf<String>()
            upsertCookieLocked(parsedCookie, domainsToSave)
            saveToDisk(domainsToSave.toSet())
        }
    }

    override fun getCookies(): List<HttpCookie> =
        lock.withLock {
            cookieMap.values.flatMap {
                it.map {
                    it.toHttpCookie()
                }
            }
        }

    fun getStoredCookies(): List<Cookie> =
        lock.withLock {
            cookieMap.values.flatten().filter { !it.hasExpired() }
        }

    override fun getURIs(): List<URI> =
        lock.withLock {
            cookieMap.keys.toList().map {
                URI("http://$it")
            }
        }

    override fun remove(
        uri: URI?,
        cookie: HttpCookie,
    ): Boolean =
        lock.withLock {
            val cookie = cookie.toCookie(uri?.host) ?: return@withLock false
            val cookies = cookieMap[cookie.domain].orEmpty()
            val index =
                cookies.indexOfFirst {
                    it.name == cookie.name &&
                        it.path == cookie.path
                }
            if (index >= 0) {
                val newList = cookies.toMutableList()
                newList.removeAt(index)
                cookieMap[cookie.domain] = newList.toList()
                saveToDisk(setOf(cookie.domain))
                true
            } else {
                false
            }
        }

    private fun saveToDisk(
        domains: Set<String>,
        synchronous: Boolean = false,
    ) {
        // Get cookies to be stored in disk
        val editor =
            prefs
                .edit()
                .apply {
                    domains.forEach { domain ->
                        val newValues =
                            cookieMap[domain]
                                .orEmpty()
                                .asSequence()
                                .filter { it.persistent && !it.hasExpired() }
                                .map(Cookie::toString)
                                .toSet()
                        if (newValues.isNotEmpty()) {
                            remove(domain)
                            putStringSet(domain, newValues)
                        } else {
                            remove(domain)
                        }
                    }
                }
        if (synchronous) {
            editor.commit()
        } else {
            editor.apply()
        }
    }

    private fun Cookie.hasExpired() = System.currentTimeMillis() >= expiresAt

    private fun Cookie.matchesPath(urlPath: String): Boolean {
        val cookiePath = path
        if (urlPath == cookiePath) return true
        return urlPath.startsWith(cookiePath) &&
            (cookiePath.endsWith("/") || urlPath.getOrNull(cookiePath.length) == '/')
    }

    private fun HttpCookie.toCookie(urlDomain: String?): Cookie? {
        return Cookie
            .Builder()
            .name(name)
            .value(value)
            .domain((domain ?: urlDomain ?: return null).removePrefix("."))
            .path(path ?: "/")
            .also {
                if (maxAge != -1L) {
                    it.expiresAt(System.currentTimeMillis() + maxAge.seconds.inWholeMilliseconds)
                } else {
                    it.expiresAt(Long.MAX_VALUE)
                }
                if (secure) {
                    it.secure()
                }
                if (isHttpOnly) {
                    it.httpOnly()
                }
                if (domain != null && !domain.startsWith('.')) {
                    it.hostOnlyDomain(domain.removePrefix("."))
                }
            }.build()
    }

    private fun Cookie.toHttpCookie(): HttpCookie {
        val it = this
        return HttpCookie(it.name, it.value).apply {
            domain =
                if (hostOnly) {
                    it.domain
                } else {
                    "." + it.domain
                }
            path = it.path
            secure = it.secure
            maxAge =
                if (it.persistent) {
                    -1
                } else {
                    (it.expiresAt.milliseconds - System.currentTimeMillis().milliseconds).inWholeSeconds
                }

            isHttpOnly = it.httpOnly
        }
    }
}
