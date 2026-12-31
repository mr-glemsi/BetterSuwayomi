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
 * Tracks the User-Agent string and solve timestamp that earned Cloudflare clearance per domain so
 * subsequent API requests keep matching Client Hints / UA and proactive refresh survives restarts.
 */
class ClearanceAgents(
    customStorePath: Path? = null,
) {
    private data class ClearanceEntry(
        val userAgent: String,
        val clearedAt: Long = 0L,
    )

    private val logger = KotlinLogging.logger {}
    private val agents = ConcurrentHashMap<String, ClearanceEntry>()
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
                        val parts = line.split('\t')
                        if (parts.size < 2) return@forEach
                        val domain = normalizeDomain(parts[0])
                        val ua = parts[1].trim()
                        val clearedAt = parts.getOrNull(2)?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        if (domain.isNotEmpty() && ua.isNotEmpty()) {
                            agents[domain] = ClearanceEntry(userAgent = ua, clearedAt = clearedAt)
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
                .joinToString("\n") { (domain, entry) ->
                    if (entry.clearedAt > 0L) {
                        "$domain\t${entry.userAgent}\t${entry.clearedAt}"
                    } else {
                        "$domain\t${entry.userAgent}"
                    }
                }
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
        clearedAt: Long = System.currentTimeMillis(),
    ) {
        val normDomain = normalizeDomain(domain)
        val cleanUa = userAgent.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
        if (normDomain.isEmpty() || cleanUa.isEmpty()) return

        ensureLoaded()
        synchronized(storeLock) {
            val next = ClearanceEntry(userAgent = cleanUa, clearedAt = clearedAt.coerceAtLeast(0L))
            val previous = agents.put(normDomain, next)
            if (previous != next) {
                runCatching { persistLocked() }
                    .onFailure { logger.warn(it) { "Failed to persist clearance User-Agent for $normDomain" } }
            }
        }
    }

    private fun findEntry(host: String): ClearanceEntry? {
        val normalized = normalizeDomain(host)
        if (normalized.isEmpty()) return null

        ensureLoaded()
        var current = normalized
        while (current.isNotEmpty()) {
            agents[current]?.let { return it }
            val dotIdx = current.indexOf('.')
            if (dotIdx < 0) break
            val parent = current.substring(dotIdx + 1)
            if ('.' !in parent) break
            current = parent
        }
        if (!normalized.startsWith("www.")) {
            agents["www.$normalized"]?.let { return it }
        }
        return null
    }

    fun find(host: String): String? = findEntry(host)?.userAgent

    fun findClearedAt(host: String): Long? = findEntry(host)?.clearedAt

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
