package eu.kanade.tachiyomi.network

import io.github.oshai.kotlinlogging.KotlinLogging
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.Path
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readLines
import kotlin.io.path.writeText

/**
 * Tracks the User-Agent string that earned Cloudflare clearance per domain so
 * subsequent API requests for cleared hosts keep matching Client Hints / UA.
 */
class ClearanceAgents(
    customStorePath: Path? = null,
) {
    private val logger = KotlinLogging.logger {}
    private val agents = ConcurrentHashMap<String, String>()
    private val storeLock = Any()

    @Volatile
    private var loaded = false

    private val storePath: Path? by lazy {
        customStorePath ?: runCatching {
            Path(Injekt.get<ApplicationDirs>().dataRoot) / "clearance-agents.tsv"
        }.getOrNull()
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(storeLock) {
            if (loaded) return
            val path = storePath
            if (path != null && path.isRegularFile()) {
                runCatching {
                    path.readLines().forEach { line ->
                        val tabIdx = line.indexOf('\t')
                        if (tabIdx <= 0) return@forEach
                        val domain = normalizeDomain(line.substring(0, tabIdx))
                        val ua = line.substring(tabIdx + 1).trim()
                        if (domain.isNotEmpty() && ua.isNotEmpty()) {
                            agents[domain] = ua
                        }
                    }
                }.onFailure {
                    logger.warn(it) { "Failed to load clearance User-Agents from $path" }
                }
            }
            loaded = true
        }
    }

    private fun persistLocked() {
        val target = storePath ?: return
        val parent = target.parent
        if (parent != null && !parent.exists()) {
            Files.createDirectories(parent)
        }
        val temp = (parent ?: target.toAbsolutePath().parent).resolve("${target.fileName}.tmp")
        val content =
            agents.entries
                .sortedBy { it.key }
                .joinToString("\n") { (domain, ua) -> "$domain\t$ua" }
        temp.writeText(content)
        try {
            Files.move(
                temp,
                target,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(
                temp,
                target,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    fun record(
        domain: String,
        userAgent: String,
    ) {
        val normDomain = normalizeDomain(domain)
        val cleanUa = userAgent.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
        if (normDomain.isEmpty() || cleanUa.isEmpty()) return

        ensureLoaded()
        synchronized(storeLock) {
            val previous = agents.put(normDomain, cleanUa)
            if (previous != cleanUa) {
                runCatching { persistLocked() }
                    .onFailure { logger.warn(it) { "Failed to persist clearance User-Agent for $normDomain" } }
            }
        }
    }

    fun find(host: String): String? {
        var current = normalizeDomain(host)
        if (current.isEmpty()) return null

        ensureLoaded()
        while (current.isNotEmpty()) {
            agents[current]?.let { return it }
            val dotIdx = current.indexOf('.')
            if (dotIdx < 0) break
            val parent = current.substring(dotIdx + 1)
            if ('.' !in parent) break
            current = parent
        }
        return null
    }

    fun clear(domain: String) {
        val normDomain = normalizeDomain(domain)
        if (normDomain.isEmpty()) return

        ensureLoaded()
        synchronized(storeLock) {
            if (agents.remove(normDomain) != null) {
                runCatching { persistLocked() }
                    .onFailure { logger.warn(it) { "Failed to remove clearance User-Agent for $normDomain" } }
            }
        }
    }

    fun clearAll() {
        ensureLoaded()
        synchronized(storeLock) {
            if (agents.isNotEmpty()) {
                agents.clear()
                runCatching { persistLocked() }
                    .onFailure { logger.warn(it) { "Failed to clear clearance User-Agents" } }
            }
        }
    }

    companion object {
        fun normalizeDomain(domain: String): String {
            var clean = domain.trim().lowercase(Locale.ROOT).trimStart('.').trimEnd('.')
            val portIdx = clean.lastIndexOf(':')
            if (portIdx > 0 && clean.indexOf(':') == portIdx) {
                clean = clean.substring(0, portIdx)
            }
            return clean
        }
    }
}
