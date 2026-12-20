package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import suwayomi.tachidesk.manga.impl.LibraryHealthService
import java.io.File
import java.nio.file.Path

class StorageAndHealthTest {
    @Test
    fun `bounded memory page cache evicts least recently used entries within byte budget`() {
        val cache = StorageManager.BoundedMemoryPageCache(maxBytes = 100, maxSingleEntryBytes = 60)

        assertTrue(cache.put("1:1:0", ByteArray(40), "image/jpeg"))
        assertTrue(cache.put("1:1:1", ByteArray(40), "image/jpeg"))
        // Touch 1:1:0 so 1:1:1 becomes LRU
        assertNotNull(cache.get("1:1:0"))
        // Adding 40 bytes should evict 1:1:1, keeping 1:1:0 and 1:1:2 (80 bytes total)
        assertTrue(cache.put("1:1:2", ByteArray(40), "image/png"))

        assertNotNull(cache.get("1:1:0"))
        assertNull(cache.get("1:1:1"))
        assertNotNull(cache.get("1:1:2"))
        assertEquals(80L to 2, cache.stats())

        // Oversized single entry is skipped safely
        assertFalse(cache.put("1:1:3", ByteArray(70), "image/png"))

        cache.invalidatePrefix("1:1:")
        assertEquals(0L to 0, cache.stats())
    }

    @Test
    fun `disk LRU cleanup respects protected download folders, recent writes, age, and size limits`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val now = 1_750_000_000_000L

        fun createChapterDir(
            rel: String,
            bytes: Int,
            ageMs: Long,
        ): File {
            val dir = File(root, rel).apply { mkdirs() }
            val file = File(dir, "001.jpg").apply { writeBytes(ByteArray(bytes)) }
            file.setLastModified(now - ageMs)
            dir.setLastModified(now - ageMs)
            return dir
        }

        val expiredDir = createChapterDir("src/mangaA/ch1", bytes = 50, ageMs = 10L * 24 * 60 * 60 * 1000)
        val oldestActiveDir = createChapterDir("src/mangaA/ch2", bytes = 50, ageMs = 3L * 24 * 60 * 60 * 1000)
        val protectedDir = createChapterDir("src/mangaA/ch3", bytes = 50, ageMs = 20L * 24 * 60 * 60 * 1000)
        val recentDir = createChapterDir("src/mangaB/ch1", bytes = 50, ageMs = 60_000L)
        val keepDir = createChapterDir("src/mangaB/ch2", bytes = 50, ageMs = 2L * 24 * 60 * 60 * 1000)

        val result =
            StorageManager.cleanupDirectoryLru(
                rootDir = root,
                maxSizeBytes = 160L,
                maxAgeMs = 7L * 24 * 60 * 60 * 1000,
                protectedCanonicalPaths = setOf(protectedDir.canonicalPath),
                recentProtectMs = 10L * 60 * 1000,
                nowMs = now,
            )

        // expiredDir (age > 7d) + oldestActiveDir (evicted to bring remaining 200B down to 150B <= 160B)
        assertFalse(expiredDir.exists())
        assertFalse(oldestActiveDir.exists())
        assertTrue(protectedDir.exists())
        assertTrue(recentDir.exists())
        assertTrue(keepDir.exists())
        assertEquals(100L, result.freedBytes)
        assertEquals(2, result.deletedFiles)
        assertEquals(2, result.deletedDirectories)
    }

    @Test
    fun `library health title normalization groups matching titles across punctuation and tags`() {
        assertEquals(
            LibraryHealthService.normalizeTitleForGrouping("Solo Leveling (Official)"),
            LibraryHealthService.normalizeTitleForGrouping("The Solo-Leveling! [Color]"),
        )
        assertEquals(
            LibraryHealthService.normalizeTitleForGrouping("Omniscient Reader's Viewpoint"),
            LibraryHealthService.normalizeTitleForGrouping("Omniscient Readers Viewpoint"),
        )
    }
}
