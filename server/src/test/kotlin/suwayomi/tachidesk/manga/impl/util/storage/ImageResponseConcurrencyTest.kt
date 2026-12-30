package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImageResponseConcurrencyTest {
    @Test
    fun `getImageResponse deduplicates concurrent fetches for same page without Windows tmp collision`() {
        val tempDir = Files.createTempDirectory("bs-imageresponse-test").toFile()
        try {
            // Valid minimal JPEG header + body
            val jpegBytes = byteArrayOf(
                0xFF.toByte(),
                0xD8.toByte(),
                0xFF.toByte(),
                0xE0.toByte(),
                0x00,
                0x10,
                'J'.code.toByte(),
                'F'.code.toByte(),
                'I'.code.toByte(),
                'F'.code.toByte(),
                0x00,
                0x01,
                0x01,
                0x00,
                0x00,
                0x01,
                0x00,
                0x01,
                0x00,
                0x00,
                0xFF.toByte(),
                0xD9.toByte(),
            )
            val fetchCount = AtomicInteger(0)

            val results =
                runBlocking(Dispatchers.IO) {
                    (1..16).map {
                        async {
                            val (stream, mime) =
                                ImageResponse.getImageResponse(tempDir.absolutePath, "013") {
                                    fetchCount.incrementAndGet()
                                    delay(40)
                                    Response
                                        .Builder()
                                        .request(Request.Builder().url("https://example.test/013.jpg").build())
                                        .protocol(Protocol.HTTP_1_1)
                                        .code(200)
                                        .message("OK")
                                        .header("Content-Type", "image/jpeg")
                                        .body(jpegBytes.toResponseBody("image/jpeg".toMediaType()))
                                        .build()
                                }
                            stream.use { it.readBytes() } to mime
                        }
                    }.awaitAll()
                }

            assertEquals(1, fetchCount.get(), "Concurrent page requests must share a single upstream fetch")
            assertEquals(16, results.size)
            for ((bytes, mime) in results) {
                assertContentEquals(jpegBytes, bytes)
                assertTrue(mime == "image/jpeg" || mime == "image/jpg", "Unexpected mime: $mime")
            }
            val leftovers = tempDir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue(leftovers.isEmpty(), "No leftover .tmp files should remain, found: $leftovers")
        } finally {
            ImageResponse.invalidatePathCache()
            tempDir.deleteRecursively()
        }
    }
}
