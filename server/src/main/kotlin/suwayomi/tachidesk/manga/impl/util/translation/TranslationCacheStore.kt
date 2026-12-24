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
 * Isolated embedded H2 SQL database (<dataRoot>/translation/translation.mv.db) for page translation cache
 * (and Phase 3 series memory). Kept strictly separate from Suwayomi's main DB to avoid any migration conflicts.
 */
object TranslationCacheStore {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }
    /** Bump whenever bubble-detection / color-sampling / mask schema changes so old buggy cache rows auto-refresh. */
    private const val CACHE_VERSION_PREFIX = "v4:"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val dbLock = Any()

    @Volatile
    private var connection: Connection? = null

    private fun getConnection(): Connection {
        connection?.let { if (!it.isClosed) return it }
        synchronized(dbLock) {
            connection?.let { if (!it.isClosed) return it }
            val dir = File(applicationDirs.dataRoot, "translation")
            dir.mkdirs()
            val dbPath = File(dir, "translation").absolutePath.replace('\\', '/')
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
                CREATE TABLE IF NOT EXISTS page_translation_cache (
                    manga_id INT NOT NULL,
                    chapter_id INT NOT NULL,
                    page_index INT NOT NULL,
                    target_lang VARCHAR(16) NOT NULL,
                    image_hash VARCHAR(80) NOT NULL,
                    image_width INT NOT NULL,
                    image_height INT NOT NULL,
                    provider_used VARCHAR(128),
                    bubbles_json CLOB NOT NULL,
                    created_at BIGINT NOT NULL,
                    PRIMARY KEY (chapter_id, page_index, target_lang)
                )
                """.trimIndent(),
            )
            runCatching {
                st.execute("ALTER TABLE page_translation_cache ALTER COLUMN image_hash VARCHAR(80) NOT NULL")
            }
            st.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_ptc_manga_chapter
                ON page_translation_cache (manga_id, chapter_id)
                """.trimIndent(),
            )
        }
    }

    fun getPageCache(
        chapterId: Int,
        pageIndex: Int,
        targetLang: String,
        expectedImageHash: String? = null,
    ): PageTranslationResult? =
        synchronized(dbLock) {
            runCatching {
                val conn = getConnection()
                conn.prepareStatement(
                    """
                    SELECT image_hash, image_width, image_height, provider_used, bubbles_json
                    FROM page_translation_cache
                    WHERE chapter_id = ? AND page_index = ? AND target_lang = ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setInt(1, chapterId)
                    ps.setInt(2, pageIndex)
                    ps.setString(3, targetLang)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) return@runCatching null
                        val storedHash = rs.getString("image_hash")
                        if (!storedHash.startsWith(CACHE_VERSION_PREFIX)) {
                            return@runCatching null
                        }
                        val rawStoredHash = storedHash.removePrefix(CACHE_VERSION_PREFIX)
                        if (expectedImageHash != null && rawStoredHash != expectedImageHash) {
                            return@runCatching null
                        }
                        val width = rs.getInt("image_width")
                        val height = rs.getInt("image_height")
                        val providerUsed = rs.getString("provider_used")
                        val bubblesJson = rs.getString("bubbles_json")
                        val bubbles = json.decodeFromString<List<TranslatedBubble>>(bubblesJson)
                        PageTranslationResult(
                            pageIndex = pageIndex,
                            imageWidth = width,
                            imageHeight = height,
                            bubbles = bubbles,
                            providerUsed = providerUsed,
                            cached = true,
                        )
                    }
                }
            }.onFailure { e ->
                logger.warn(e) { "Failed to read translation cache for chapter=$chapterId page=$pageIndex" }
            }.getOrNull()
        }

    fun putPageCache(
        mangaId: Int,
        chapterId: Int,
        pageIndex: Int,
        targetLang: String,
        imageHash: String,
        imageWidth: Int,
        imageHeight: Int,
        providerUsed: String?,
        bubbles: List<TranslatedBubble>,
    ) {
        synchronized(dbLock) {
            runCatching {
                val conn = getConnection()
                val bubblesJson = json.encodeToString(bubbles)
                conn.prepareStatement(
                    """
                    MERGE INTO page_translation_cache (
                        manga_id, chapter_id, page_index, target_lang, image_hash,
                        image_width, image_height, provider_used, bubbles_json, created_at
                    ) KEY (chapter_id, page_index, target_lang)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setInt(1, mangaId)
                    ps.setInt(2, chapterId)
                    ps.setInt(3, pageIndex)
                    ps.setString(4, targetLang)
                    ps.setString(5, "$CACHE_VERSION_PREFIX$imageHash")
                    ps.setInt(6, imageWidth)
                    ps.setInt(7, imageHeight)
                    ps.setString(8, providerUsed)
                    ps.setString(9, bubblesJson)
                    ps.setLong(10, System.currentTimeMillis())
                    ps.executeUpdate()
                }
            }.onFailure { e ->
                logger.warn(e) { "Failed to write translation cache for chapter=$chapterId page=$pageIndex" }
            }
        }
    }

    fun patchBubbleTranslation(
        chapterId: Int,
        pageIndex: Int,
        bubbleId: Int,
        targetLang: String,
        newTranslatedText: String,
    ): PageTranslationResult? =
        synchronized(dbLock) {
            val existing = getPageCache(chapterId, pageIndex, targetLang) ?: return null
            val updatedBubbles =
                existing.bubbles.map { bubble ->
                    if (bubble.id == bubbleId) {
                        bubble.copy(translatedText = newTranslatedText, userEdited = true)
                    } else {
                        bubble
                    }
                }
            runCatching {
                val conn = getConnection()
                val bubblesJson = json.encodeToString(updatedBubbles)
                conn.prepareStatement(
                    """
                    UPDATE page_translation_cache
                    SET bubbles_json = ?, created_at = ?
                    WHERE chapter_id = ? AND page_index = ? AND target_lang = ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, bubblesJson)
                    ps.setLong(2, System.currentTimeMillis())
                    ps.setInt(3, chapterId)
                    ps.setInt(4, pageIndex)
                    ps.setString(5, targetLang)
                    ps.executeUpdate()
                }
            }.onFailure { e ->
                logger.warn(e) { "Failed to patch bubble=$bubbleId for chapter=$chapterId page=$pageIndex" }
            }
            existing.copy(bubbles = updatedBubbles)
        }

    fun deleteChapterCache(chapterId: Int): Int =
        synchronized(dbLock) {
            runCatching {
                val conn = getConnection()
                conn.prepareStatement("DELETE FROM page_translation_cache WHERE chapter_id = ?").use { ps ->
                    ps.setInt(1, chapterId)
                    ps.executeUpdate()
                }
            }.onFailure { e ->
                logger.warn(e) { "Failed to delete translation cache for chapter=$chapterId" }
            }.getOrDefault(0)
        }
}
