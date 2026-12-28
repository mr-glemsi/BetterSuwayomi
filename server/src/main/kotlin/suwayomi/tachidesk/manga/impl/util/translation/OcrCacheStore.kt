package suwayomi.tachidesk.manga.impl.util.translation

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Lightweight embedded H2 cache (<dataRoot>/ocr/ocr.mv.db) storing detected bubble boxes
 * and recognized OCR text per chapter/page/language so re-opening pages is instant (0 ms).
 */
object OcrCacheStore {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    private const val CACHE_VERSION_PREFIX = "v6:"
    private const val MAX_MEMORY_CACHE_ENTRIES = 64
    private const val MAX_DB_CACHE_ROWS = 5_000
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val dbLock = Any()

    private data class MemoryCacheKey(
        val chapterId: Int,
        val pageIndex: Int,
        val ocrLang: String,
    )

    private data class MemoryCacheEntry(
        val rawHash: String,
        val result: OcrPageResult,
    )

    private val memoryCache = LinkedHashMap<MemoryCacheKey, MemoryCacheEntry>(MAX_MEMORY_CACHE_ENTRIES, 0.75f, true)

    @Volatile
    private var connection: Connection? = null

    private fun getConnection(): Connection {
        connection?.let { if (!it.isClosed) return it }
        synchronized(dbLock) {
            connection?.let { if (!it.isClosed) return it }
            val dir = File(applicationDirs.dataRoot, "ocr")
            dir.mkdirs()
            val dbPath = File(dir, "ocr").absolutePath.replace('\\', '/')
            val conn = DriverManager.getConnection("jdbc:h2:file:$dbPath;AUTO_SERVER=FALSE", "sa", "")
            initSchema(conn)
            connection = conn
            return conn
        }
    }

    private fun initSchema(conn: Connection) {
        conn.createStatement().use { st ->
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS page_ocr_cache (
                    manga_id INT NOT NULL,
                    chapter_id INT NOT NULL,
                    page_index INT NOT NULL,
                    ocr_lang VARCHAR(16) NOT NULL,
                    image_hash VARCHAR(80) NOT NULL,
                    image_width INT NOT NULL,
                    image_height INT NOT NULL,
                    model_used VARCHAR(64),
                    bubbles_json CLOB NOT NULL,
                    created_at BIGINT NOT NULL,
                    PRIMARY KEY (chapter_id, page_index, ocr_lang)
                )
                """.trimIndent(),
            )
            st.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_poc_manga_chapter
                ON page_ocr_cache (manga_id, chapter_id)
                """.trimIndent(),
            )
            // Purge obsolete cache schema versions and keep DB bounded so ocr.mv.db stays lean on disk
            runCatching {
                st.executeUpdate("DELETE FROM page_ocr_cache WHERE image_hash NOT LIKE '$CACHE_VERSION_PREFIX%'")
                st.executeUpdate(
                    """
                    DELETE FROM page_ocr_cache
                    WHERE (chapter_id, page_index, ocr_lang) NOT IN (
                        SELECT chapter_id, page_index, ocr_lang
                        FROM page_ocr_cache
                        ORDER BY created_at DESC
                        LIMIT $MAX_DB_CACHE_ROWS
                    )
                    """.trimIndent(),
                )
            }
        }
    }

    private fun putMemoryCacheLocked(
        key: MemoryCacheKey,
        rawHash: String,
        result: OcrPageResult,
    ) {
        memoryCache.remove(key)
        while (memoryCache.size >= MAX_MEMORY_CACHE_ENTRIES) {
            val eldest = memoryCache.entries.iterator().next().key
            memoryCache.remove(eldest)
        }
        memoryCache[key] = MemoryCacheEntry(rawHash, result.copy(cached = true))
    }

    fun getPageCache(
        chapterId: Int,
        pageIndex: Int,
        ocrLang: String,
        expectedImageHash: String? = null,
    ): OcrPageResult? =
        synchronized(dbLock) {
            val memKey = MemoryCacheKey(chapterId, pageIndex, ocrLang)
            memoryCache[memKey]?.let { memEntry ->
                if (expectedImageHash == null || memEntry.rawHash == expectedImageHash) {
                    return@synchronized memEntry.result
                }
            }
            runCatching {
                val conn = getConnection()
                conn.prepareStatement(
                    """
                    SELECT image_hash, image_width, image_height, model_used, bubbles_json
                    FROM page_ocr_cache
                    WHERE chapter_id = ? AND page_index = ? AND ocr_lang = ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setInt(1, chapterId)
                    ps.setInt(2, pageIndex)
                    ps.setString(3, ocrLang)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) return@runCatching null
                        val storedHash = rs.getString("image_hash")
                        if (!storedHash.startsWith(CACHE_VERSION_PREFIX)) return@runCatching null
                        val rawHash = storedHash.removePrefix(CACHE_VERSION_PREFIX)
                        if (expectedImageHash != null && rawHash != expectedImageHash) return@runCatching null
                        val bubbles = json.decodeFromString<List<OcrBubble>>(rs.getString("bubbles_json"))
                        val loaded =
                            OcrPageResult(
                                pageIndex = pageIndex,
                                imageWidth = rs.getInt("image_width"),
                                imageHeight = rs.getInt("image_height"),
                                bubbles = bubbles,
                                modelUsed = rs.getString("model_used"),
                                cached = true,
                            )
                        putMemoryCacheLocked(memKey, rawHash, loaded)
                        loaded
                    }
                }
            }.onFailure { e ->
                logger.warn(e) { "Failed to read OCR cache for ch=$chapterId p=$pageIndex lang=$ocrLang" }
            }.getOrNull()
        }

    fun putPageCache(
        mangaId: Int,
        chapterId: Int,
        pageIndex: Int,
        ocrLang: String,
        imageHash: String,
        result: OcrPageResult,
    ) = synchronized(dbLock) {
        putMemoryCacheLocked(MemoryCacheKey(chapterId, pageIndex, ocrLang), imageHash, result)
        runCatching {
            val conn = getConnection()
            val bubblesJson = json.encodeToString(result.bubbles)
            conn.prepareStatement(
                """
                MERGE INTO page_ocr_cache
                    (manga_id, chapter_id, page_index, ocr_lang, image_hash, image_width, image_height, model_used, bubbles_json, created_at)
                KEY (chapter_id, page_index, ocr_lang)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { ps ->
                ps.setInt(1, mangaId)
                ps.setInt(2, chapterId)
                ps.setInt(3, pageIndex)
                ps.setString(4, ocrLang)
                ps.setString(5, "$CACHE_VERSION_PREFIX$imageHash")
                ps.setInt(6, result.imageWidth)
                ps.setInt(7, result.imageHeight)
                ps.setString(8, result.modelUsed)
                ps.setString(9, bubblesJson)
                ps.setLong(10, System.currentTimeMillis())
                ps.executeUpdate()
            }
        }.onFailure { e ->
            logger.warn(e) { "Failed to write OCR cache for ch=$chapterId p=$pageIndex lang=$ocrLang" }
        }
    }

    private fun dbFileExists(): Boolean = File(File(applicationDirs.dataRoot, "ocr"), "ocr.mv.db").isFile

    fun deleteChapterCache(chapterId: Int): Int =
        synchronized(dbLock) {
            memoryCache.keys.removeIf { it.chapterId == chapterId }
            if (connection == null && !dbFileExists()) return 0
            runCatching {
                val conn = getConnection()
                conn.prepareStatement("DELETE FROM page_ocr_cache WHERE chapter_id = ?").use { ps ->
                    ps.setInt(1, chapterId)
                    ps.executeUpdate()
                }
            }.getOrDefault(0)
        }

    fun deleteMangaCache(
        mangaId: Int,
        chapterIds: Collection<Int> = emptyList(),
    ): Int =
        synchronized(dbLock) {
            if (chapterIds.isNotEmpty()) {
                val idSet = chapterIds.toHashSet()
                memoryCache.keys.removeIf { it.chapterId in idSet }
            }
            if (connection == null && !dbFileExists()) return 0
            runCatching {
                val conn = getConnection()
                conn.prepareStatement("DELETE FROM page_ocr_cache WHERE manga_id = ?").use { ps ->
                    ps.setInt(1, mangaId)
                    ps.executeUpdate()
                }
            }.getOrDefault(0)
        }

    fun getMangaCacheSizesBytes(): Map<Int, Long> =
        synchronized(dbLock) {
            if (connection == null && !dbFileExists()) return emptyMap()
            runCatching {
                val conn = getConnection()
                val sizes = HashMap<Int, Long>()
                conn.createStatement().use { st ->
                    st.executeQuery(
                        "SELECT manga_id, COALESCE(SUM(LENGTH(bubbles_json)), 0) AS sz FROM page_ocr_cache GROUP BY manga_id",
                    ).use { rs ->
                        while (rs.next()) {
                            val size = rs.getLong("sz")
                            if (size > 0L) {
                                sizes[rs.getInt("manga_id")] = size
                            }
                        }
                    }
                }
                sizes
            }.getOrDefault(emptyMap())
        }

    fun clearAllCache(): Int =
        synchronized(dbLock) {
            memoryCache.clear()
            if (connection == null && !dbFileExists()) return 0
            runCatching {
                val conn = getConnection()
                conn.createStatement().use { st ->
                    st.executeUpdate("DELETE FROM page_ocr_cache")
                }
            }.getOrDefault(0)
        }
}
