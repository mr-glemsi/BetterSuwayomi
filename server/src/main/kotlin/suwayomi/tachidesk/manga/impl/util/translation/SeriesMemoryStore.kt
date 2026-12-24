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
 * Living Series Memory backed by the isolated translation H2 DB (`<dataRoot>/translation/translation`).
 * Stores:
 * - `series_glossary`: recurring terms/names/skills/locations/honorifics with `is_locked` user override protection
 * - `series_character_voices`: gender, speech style, and relationship address rules
 * - `chapter_summaries`: per-chapter summaries + automatic 10-chapter Arc Compression
 */
class SeriesMemoryStore(
    private val jdbcUrlProvider: () -> String = { defaultJdbcUrl() },
) {
    private val logger = KotlinLogging.logger {}
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val dbLock = Any()

    @Volatile
    private var connection: Connection? = null

    private fun getConnection(): Connection {
        connection?.let { if (!it.isClosed) return it }
        synchronized(dbLock) {
            connection?.let { if (!it.isClosed) return it }
            val conn = DriverManager.getConnection(jdbcUrlProvider(), "sa", "")
            initSchema(conn)
            connection = conn
            return conn
        }
    }

    private fun initSchema(conn: Connection) {
        conn.createStatement().use { st ->
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS series_glossary (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    manga_id INT NOT NULL,
                    target_lang VARCHAR(16) NOT NULL,
                    source_term VARCHAR(256) NOT NULL,
                    translated_term VARCHAR(256) NOT NULL,
                    term_type VARCHAR(32) NOT NULL DEFAULT 'TERM',
                    notes VARCHAR(512) NOT NULL DEFAULT '',
                    is_locked BOOLEAN NOT NULL DEFAULT FALSE,
                    usage_count INT NOT NULL DEFAULT 1,
                    last_chapter_num DOUBLE NOT NULL DEFAULT 0,
                    UNIQUE (manga_id, target_lang, source_term)
                )
                """.trimIndent(),
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS series_character_voices (
                    manga_id INT NOT NULL,
                    target_lang VARCHAR(16) NOT NULL,
                    speaker_name VARCHAR(128) NOT NULL,
                    gender VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN',
                    speech_style VARCHAR(256) NOT NULL DEFAULT '',
                    relations_json CLOB NOT NULL DEFAULT '{}',
                    is_locked BOOLEAN NOT NULL DEFAULT FALSE,
                    PRIMARY KEY (manga_id, target_lang, speaker_name)
                )
                """.trimIndent(),
            )
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS chapter_summaries (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    manga_id INT NOT NULL,
                    chapter_id INT NOT NULL,
                    chapter_number DOUBLE NOT NULL,
                    summary_text CLOB NOT NULL,
                    is_arc_compressed BOOLEAN NOT NULL DEFAULT FALSE,
                    updated_at BIGINT NOT NULL
                )
                """.trimIndent(),
            )
            st.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_glossary_manga_lang
                ON series_glossary (manga_id, target_lang)
                """.trimIndent(),
            )
            st.execute(
                """
                CREATE INDEX IF NOT EXISTS idx_summaries_manga
                ON chapter_summaries (manga_id, is_arc_compressed, chapter_number)
                """.trimIndent(),
            )
        }
    }

    fun getMemory(
        mangaId: Int,
        targetLang: String,
    ): SeriesMemoryPayload =
        synchronized(dbLock) {
            SeriesMemoryPayload(
                mangaId = mangaId,
                targetLang = targetLang,
                glossary = listGlossaryUnlocked(mangaId, targetLang),
                characters = listCharactersUnlocked(mangaId, targetLang),
                summaries = listSummariesUnlocked(mangaId),
            )
        }

    /**
     * Builds a token-budgeted context bundle for prompt injection:
     * - All locked glossary entries + most frequently used recent terms (capped at [maxGlossaryTerms] = 40)
     * - Up to 12 character voice rules
     * - Latest compressed Arc Summary + last 2 individual chapter summaries
     */
    fun buildPromptContext(
        mangaId: Int,
        targetLang: String,
        maxGlossaryTerms: Int = 40,
    ): SeriesPromptContext =
        synchronized(dbLock) {
            val allGlossary = listGlossaryUnlocked(mangaId, targetLang)
            val locked = allGlossary.filter { it.isLocked }
            val unlocked =
                allGlossary
                    .filter { !it.isLocked }
                    .sortedWith(compareByDescending<GlossaryEntry> { it.lastChapterNum }.thenByDescending { it.usageCount })
            val selectedGlossary = (locked + unlocked).take(maxGlossaryTerms)

            val characters =
                listCharactersUnlocked(mangaId, targetLang)
                    .sortedByDescending { it.isLocked }
                    .take(12)

            val allSummaries = listSummariesUnlocked(mangaId)
            val latestArc = allSummaries.lastOrNull { it.isArcCompressed }
            val recentChapters = allSummaries.filter { !it.isArcCompressed }.takeLast(2)

            SeriesPromptContext(
                glossary = selectedGlossary,
                characters = characters,
                arcSummary = latestArc?.summaryText,
                recentChapterSummaries = recentChapters.map { "Ch.${formatChapNum(it.chapterNumber)}: ${it.summaryText}" },
            )
        }

    /**
     * Upserts a glossary entry.
     * - If [fromUser] is false (LLM auto-extraction) and an existing row has `is_locked = true`,
     *   only `usage_count` and `last_chapter_num` are bumped; the locked translation is NEVER overwritten.
     */
    fun upsertGlossaryEntry(
        mangaId: Int,
        targetLang: String,
        sourceTerm: String,
        translatedTerm: String,
        termType: String = "TERM",
        notes: String = "",
        isLocked: Boolean = false,
        chapterNumber: Double = 0.0,
        fromUser: Boolean = true,
    ): GlossaryEntry? =
        synchronized(dbLock) {
            val src = sourceTerm.trim()
            val tr = translatedTerm.trim()
            if (src.isEmpty() || tr.isEmpty()) return@synchronized null
            val normType = normalizeTermType(termType)

            runCatching {
                val conn = getConnection()
                val existing =
                    conn.prepareStatement(
                        """
                        SELECT id, translated_term, term_type, notes, is_locked, usage_count, last_chapter_num
                        FROM series_glossary
                        WHERE manga_id = ? AND target_lang = ? AND source_term = ?
                        """.trimIndent(),
                    ).use { ps ->
                        ps.setInt(1, mangaId)
                        ps.setString(2, targetLang)
                        ps.setString(3, src)
                        ps.executeQuery().use { rs ->
                            if (rs.next()) {
                                GlossaryEntry(
                                    id = rs.getLong("id"),
                                    mangaId = mangaId,
                                    targetLang = targetLang,
                                    sourceTerm = src,
                                    translatedTerm = rs.getString("translated_term"),
                                    termType = rs.getString("term_type"),
                                    notes = rs.getString("notes"),
                                    isLocked = rs.getBoolean("is_locked"),
                                    usageCount = rs.getInt("usage_count"),
                                    lastChapterNum = rs.getDouble("last_chapter_num"),
                                )
                            } else {
                                null
                            }
                        }
                    }

                if (existing != null) {
                    val nextUsage = existing.usageCount + 1
                    val nextChap = maxOf(existing.lastChapterNum, chapterNumber)
                    if (!fromUser && existing.isLocked) {
                        conn.prepareStatement(
                            "UPDATE series_glossary SET usage_count = ?, last_chapter_num = ? WHERE id = ?",
                        ).use { ps ->
                            ps.setInt(1, nextUsage)
                            ps.setDouble(2, nextChap)
                            ps.setLong(3, existing.id)
                            ps.executeUpdate()
                        }
                        return@runCatching existing.copy(usageCount = nextUsage, lastChapterNum = nextChap)
                    } else {
                        val finalLocked = if (fromUser) isLocked else existing.isLocked
                        val finalNotes = if (fromUser) notes.trim() else existing.notes.ifBlank { notes.trim() }
                        conn.prepareStatement(
                            """
                            UPDATE series_glossary
                            SET translated_term = ?, term_type = ?, notes = ?, is_locked = ?, usage_count = ?, last_chapter_num = ?
                            WHERE id = ?
                            """.trimIndent(),
                        ).use { ps ->
                            ps.setString(1, tr)
                            ps.setString(2, normType)
                            ps.setString(3, finalNotes)
                            ps.setBoolean(4, finalLocked)
                            ps.setInt(5, nextUsage)
                            ps.setDouble(6, nextChap)
                            ps.setLong(7, existing.id)
                            ps.executeUpdate()
                        }
                        return@runCatching existing.copy(
                            translatedTerm = tr,
                            termType = normType,
                            notes = finalNotes,
                            isLocked = finalLocked,
                            usageCount = nextUsage,
                            lastChapterNum = nextChap,
                        )
                    }
                } else {
                    conn.prepareStatement(
                        """
                        INSERT INTO series_glossary (
                            manga_id, target_lang, source_term, translated_term, term_type, notes, is_locked, usage_count, last_chapter_num
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?)
                        """.trimIndent(),
                        java.sql.Statement.RETURN_GENERATED_KEYS,
                    ).use { ps ->
                        ps.setInt(1, mangaId)
                        ps.setString(2, targetLang)
                        ps.setString(3, src)
                        ps.setString(4, tr)
                        ps.setString(5, normType)
                        ps.setString(6, notes.trim())
                        ps.setBoolean(7, isLocked)
                        ps.setDouble(8, chapterNumber)
                        ps.executeUpdate()
                        val genId =
                            ps.generatedKeys.use { keys ->
                                if (keys.next()) keys.getLong(1) else 0L
                            }
                        GlossaryEntry(
                            id = genId,
                            mangaId = mangaId,
                            targetLang = targetLang,
                            sourceTerm = src,
                            translatedTerm = tr,
                            termType = normType,
                            notes = notes.trim(),
                            isLocked = isLocked,
                            usageCount = 1,
                            lastChapterNum = chapterNumber,
                        )
                    }
                }
            }.onFailure { e ->
                logger.warn(e) { "Failed to upsert glossary entry '$src' for manga=$mangaId" }
            }.getOrNull()
        }

    fun deleteGlossaryEntry(
        mangaId: Int,
        entryId: Long,
    ): Boolean =
        synchronized(dbLock) {
            runCatching {
                val conn = getConnection()
                conn.prepareStatement("DELETE FROM series_glossary WHERE id = ? AND manga_id = ?").use { ps ->
                    ps.setLong(1, entryId)
                    ps.setInt(2, mangaId)
                    ps.executeUpdate() > 0
                }
            }.getOrDefault(false)
        }

    fun upsertCharacterVoice(
        mangaId: Int,
        targetLang: String,
        speakerName: String,
        gender: String = "UNKNOWN",
        speechStyle: String = "",
        relations: Map<String, String> = emptyMap(),
        isLocked: Boolean = false,
        fromUser: Boolean = false,
    ) {
        val name = speakerName.trim()
        if (name.isEmpty()) return
        synchronized(dbLock) {
            runCatching {
                val conn = getConnection()
                val existing =
                    conn.prepareStatement(
                        """
                        SELECT gender, speech_style, relations_json, is_locked
                        FROM series_character_voices
                        WHERE manga_id = ? AND target_lang = ? AND speaker_name = ?
                        """.trimIndent(),
                    ).use { ps ->
                        ps.setInt(1, mangaId)
                        ps.setString(2, targetLang)
                        ps.setString(3, name)
                        ps.executeQuery().use { rs ->
                            if (rs.next()) {
                                CharacterVoiceEntry(
                                    mangaId = mangaId,
                                    targetLang = targetLang,
                                    speakerName = name,
                                    gender = rs.getString("gender"),
                                    speechStyle = rs.getString("speech_style"),
                                    relations =
                                        runCatching {
                                            json.decodeFromString<Map<String, String>>(rs.getString("relations_json"))
                                        }.getOrDefault(emptyMap()),
                                    isLocked = rs.getBoolean("is_locked"),
                                )
                            } else {
                                null
                            }
                        }
                    }

                if (existing != null && existing.isLocked && !fromUser) {
                    return@runCatching
                }

                val mergedRelations = (existing?.relations.orEmpty() + relations).filterKeys { it.isNotBlank() }
                val finalGender = gender.trim().ifEmpty { existing?.gender ?: "UNKNOWN" }
                val finalStyle = speechStyle.trim().ifEmpty { existing?.speechStyle.orEmpty() }
                val finalLocked = if (fromUser) isLocked else (existing?.isLocked ?: false)

                conn.prepareStatement(
                    """
                    MERGE INTO series_character_voices (
                        manga_id, target_lang, speaker_name, gender, speech_style, relations_json, is_locked
                    ) KEY (manga_id, target_lang, speaker_name)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setInt(1, mangaId)
                    ps.setString(2, targetLang)
                    ps.setString(3, name)
                    ps.setString(4, finalGender)
                    ps.setString(5, finalStyle)
                    ps.setString(6, json.encodeToString(mergedRelations))
                    ps.setBoolean(7, finalLocked)
                    ps.executeUpdate()
                }
            }.onFailure { e ->
                logger.warn(e) { "Failed to upsert character voice '$name' for manga=$mangaId" }
            }
        }
    }

    fun upsertChapterSummary(
        mangaId: Int,
        chapterId: Int,
        chapterNumber: Double,
        summaryText: String,
        isArcCompressed: Boolean = false,
    ) {
        val cleaned = summaryText.trim()
        if (cleaned.isEmpty()) return
        synchronized(dbLock) {
            runCatching {
                val conn = getConnection()
                if (!isArcCompressed) {
                    conn.prepareStatement(
                        "DELETE FROM chapter_summaries WHERE manga_id = ? AND chapter_id = ? AND is_arc_compressed = FALSE",
                    ).use { ps ->
                        ps.setInt(1, mangaId)
                        ps.setInt(2, chapterId)
                        ps.executeUpdate()
                    }
                }
                conn.prepareStatement(
                    """
                    INSERT INTO chapter_summaries (
                        manga_id, chapter_id, chapter_number, summary_text, is_arc_compressed, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setInt(1, mangaId)
                    ps.setInt(2, chapterId)
                    ps.setDouble(3, chapterNumber)
                    ps.setString(4, cleaned)
                    ps.setBoolean(5, isArcCompressed)
                    ps.setLong(6, System.currentTimeMillis())
                    ps.executeUpdate()
                }
            }.onFailure { e ->
                logger.warn(e) { "Failed to save chapter summary for manga=$mangaId chapter=$chapterId" }
            }
        }
    }

    /**
     * If uncompressed chapter summaries for [mangaId] exceed [threshold] (default 10),
     * compresses the oldest [compressCount] (default 8) summaries using [compressor] into a single
     * `is_arc_compressed = true` Arc Summary so prompt token usage remains bounded at chapter 200+.
     */
    suspend fun compressArcIfNeeded(
        mangaId: Int,
        threshold: Int = 10,
        compressCount: Int = 8,
        compressor: suspend (existingArc: String?, summariesToMerge: List<ChapterSummaryEntry>) -> String,
    ): Boolean {
        val snapshot =
            synchronized(dbLock) {
                val all = listSummariesUnlocked(mangaId)
                val uncompressed = all.filter { !it.isArcCompressed }
                if (uncompressed.size <= threshold) return false
                val existingArc = all.lastOrNull { it.isArcCompressed }
                val toCompress = uncompressed.take(compressCount)
                Triple(existingArc, toCompress, toCompress.last().chapterNumber)
            }

        val (existingArc, toCompress, lastChapNum) = snapshot
        val compressedText = compressor(existingArc?.summaryText, toCompress).trim()
        if (compressedText.isEmpty()) return false

        synchronized(dbLock) {
            runCatching {
                val conn = getConnection()
                // Remove old arc summary and the compressed individual summaries
                if (existingArc != null) {
                    conn.prepareStatement("DELETE FROM chapter_summaries WHERE id = ?").use { ps ->
                        ps.setLong(1, existingArc.id)
                        ps.executeUpdate()
                    }
                }
                for (entry in toCompress) {
                    conn.prepareStatement("DELETE FROM chapter_summaries WHERE id = ?").use { ps ->
                        ps.setLong(1, entry.id)
                        ps.executeUpdate()
                    }
                }
                conn.prepareStatement(
                    """
                    INSERT INTO chapter_summaries (
                        manga_id, chapter_id, chapter_number, summary_text, is_arc_compressed, updated_at
                    ) VALUES (?, 0, ?, ?, TRUE, ?)
                    """.trimIndent(),
                ).use { ps ->
                    ps.setInt(1, mangaId)
                    ps.setDouble(2, lastChapNum)
                    ps.setString(3, compressedText)
                    ps.setLong(4, System.currentTimeMillis())
                    ps.executeUpdate()
                }
            }.onFailure { e ->
                logger.warn(e) { "Failed to persist compressed arc summary for manga=$mangaId" }
                return false
            }
        }
        return true
    }

    fun importMemory(
        mangaId: Int,
        targetLang: String,
        payload: ImportSeriesMemoryRequest,
    ): SeriesMemoryPayload {
        for (g in payload.glossary) {
            upsertGlossaryEntry(
                mangaId = mangaId,
                targetLang = targetLang,
                sourceTerm = g.sourceTerm,
                translatedTerm = g.translatedTerm,
                termType = g.termType,
                notes = g.notes,
                isLocked = g.isLocked,
                fromUser = true,
            )
        }
        for (c in payload.characters) {
            upsertCharacterVoice(
                mangaId = mangaId,
                targetLang = targetLang,
                speakerName = c.speakerName,
                gender = c.gender,
                speechStyle = c.speechStyle,
                relations = c.relations,
                isLocked = c.isLocked,
                fromUser = true,
            )
        }
        return getMemory(mangaId, targetLang)
    }

    private fun listGlossaryUnlocked(
        mangaId: Int,
        targetLang: String,
    ): List<GlossaryEntry> =
        runCatching {
            val conn = getConnection()
            conn.prepareStatement(
                """
                SELECT id, source_term, translated_term, term_type, notes, is_locked, usage_count, last_chapter_num
                FROM series_glossary
                WHERE manga_id = ? AND target_lang = ?
                ORDER BY is_locked DESC, usage_count DESC, source_term ASC
                """.trimIndent(),
            ).use { ps ->
                ps.setInt(1, mangaId)
                ps.setString(2, targetLang)
                ps.executeQuery().use { rs ->
                    val list = ArrayList<GlossaryEntry>()
                    while (rs.next()) {
                        list.add(
                            GlossaryEntry(
                                id = rs.getLong("id"),
                                mangaId = mangaId,
                                targetLang = targetLang,
                                sourceTerm = rs.getString("source_term"),
                                translatedTerm = rs.getString("translated_term"),
                                termType = rs.getString("term_type"),
                                notes = rs.getString("notes"),
                                isLocked = rs.getBoolean("is_locked"),
                                usageCount = rs.getInt("usage_count"),
                                lastChapterNum = rs.getDouble("last_chapter_num"),
                            ),
                        )
                    }
                    list
                }
            }
        }.getOrDefault(emptyList())

    private fun listCharactersUnlocked(
        mangaId: Int,
        targetLang: String,
    ): List<CharacterVoiceEntry> =
        runCatching {
            val conn = getConnection()
            conn.prepareStatement(
                """
                SELECT speaker_name, gender, speech_style, relations_json, is_locked
                FROM series_character_voices
                WHERE manga_id = ? AND target_lang = ?
                ORDER BY is_locked DESC, speaker_name ASC
                """.trimIndent(),
            ).use { ps ->
                ps.setInt(1, mangaId)
                ps.setString(2, targetLang)
                ps.executeQuery().use { rs ->
                    val list = ArrayList<CharacterVoiceEntry>()
                    while (rs.next()) {
                        list.add(
                            CharacterVoiceEntry(
                                mangaId = mangaId,
                                targetLang = targetLang,
                                speakerName = rs.getString("speaker_name"),
                                gender = rs.getString("gender"),
                                speechStyle = rs.getString("speech_style"),
                                relations =
                                    runCatching {
                                        json.decodeFromString<Map<String, String>>(rs.getString("relations_json"))
                                    }.getOrDefault(emptyMap()),
                                isLocked = rs.getBoolean("is_locked"),
                            ),
                        )
                    }
                    list
                }
            }
        }.getOrDefault(emptyList())

    private fun listSummariesUnlocked(mangaId: Int): List<ChapterSummaryEntry> =
        runCatching {
            val conn = getConnection()
            conn.prepareStatement(
                """
                SELECT id, chapter_id, chapter_number, summary_text, is_arc_compressed, updated_at
                FROM chapter_summaries
                WHERE manga_id = ?
                ORDER BY is_arc_compressed DESC, chapter_number ASC, id ASC
                """.trimIndent(),
            ).use { ps ->
                ps.setInt(1, mangaId)
                ps.executeQuery().use { rs ->
                    val list = ArrayList<ChapterSummaryEntry>()
                    while (rs.next()) {
                        list.add(
                            ChapterSummaryEntry(
                                id = rs.getLong("id"),
                                mangaId = mangaId,
                                chapterId = rs.getInt("chapter_id"),
                                chapterNumber = rs.getDouble("chapter_number"),
                                summaryText = rs.getString("summary_text"),
                                isArcCompressed = rs.getBoolean("is_arc_compressed"),
                                updatedAt = rs.getLong("updated_at"),
                            ),
                        )
                    }
                    list
                }
            }
        }.getOrDefault(emptyList())

    private fun normalizeTermType(raw: String): String =
        when (raw.trim().uppercase()) {
            "CHARACTER", "SKILL", "LOCATION", "HONORIFIC", "TERM" -> raw.trim().uppercase()
            else -> "TERM"
        }

    private fun formatChapNum(num: Double): String =
        if (num == num.toLong().toDouble()) num.toLong().toString() else num.toString()

    companion object {
        private val applicationDirs: ApplicationDirs by lazy { Injekt.get() }

        private fun defaultJdbcUrl(): String {
            val dir = File(applicationDirs.dataRoot, "translation")
            dir.mkdirs()
            val dbPath = File(dir, "translation").absolutePath.replace('\\', '/')
            return "jdbc:h2:file:$dbPath;AUTO_SERVER=FALSE"
        }

        val default = SeriesMemoryStore()
    }
}
