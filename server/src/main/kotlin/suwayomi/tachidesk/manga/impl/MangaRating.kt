package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import eu.kanade.tachiyomi.network.jsonMime
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.reactivecircus.cache4k.Cache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.RequestBody.Companion.toRequestBody
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.queries.MangaRatingType
import suwayomi.tachidesk.manga.impl.track.Track
import suwayomi.tachidesk.manga.impl.track.Track.htmlDecode
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

object MangaRating {
    private val logger = KotlinLogging.logger {}
    private val network: NetworkHelper by injectLazy()
    private val parserJson = Json { ignoreUnknownKeys = true }

    private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
    private const val JIKAN_API_URL = "https://api.jikan.moe/v4/manga"
    private const val MANGA_UPDATES_SERIES_URL = "https://api.mangaupdates.com/v1/series"
    private const val MATCH_THRESHOLD = 0.78
    private const val NEGATIVE_CACHE_MS = 60L * 60L * 1000L

    private val EDITION_TAG_REGEX =
        Regex(
            """\s*[\(\[](?:official|colored|full\s*color|webtoon|manhwa|manhua|manga|uncensored|remastered|raw|tr|en|eng|jp|jpn|kr|kor|cn|ch|hd|digital|türkçe|turkce|scan(?:s)?|tl)[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
    private val POSSESSIVE_S_REGEX = Regex("""['’]s\b""", RegexOption.IGNORE_CASE)
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val HTML_TAG_REGEX = Regex("<[^>]+>")

    private const val ANILIST_MEDIA_BY_ID_QUERY =
        """
        query (${'$'}id: Int) {
          Media(id: ${'$'}id, type: MANGA) {
            id
            siteUrl
            averageScore
            meanScore
            title {
              romaji
              english
              native
            }
            stats {
              scoreDistribution {
                amount
              }
            }
          }
        }
        """

    private const val ANILIST_SEARCH_QUERY =
        """
        query (${'$'}search: String) {
          Page(page: 1, perPage: 5) {
            media(search: ${'$'}search, type: MANGA) {
              id
              siteUrl
              averageScore
              meanScore
              title {
                romaji
                english
                native
              }
              synonyms
              stats {
                scoreDistribution {
                  amount
                }
              }
            }
          }
        }
        """

    private data class CachedRating(
        val value: MangaRatingType?,
        val cachedAtMs: Long = System.currentTimeMillis(),
    )

    private val cache =
        Cache
            .Builder<String, CachedRating>()
            .maximumCacheSize(2000)
            .expireAfterWrite(12.hours)
            .build()

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<MangaRatingType?>>()

    private val client by lazy {
        network.client
            .newBuilder()
            .apply {
                interceptors().removeAll { it is CloudflareInterceptor }
            }.connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    private val jikanClient by lazy {
        client
            .newBuilder()
            .rateLimit(permits = 2, period = 1.seconds)
            .build()
    }

    private val mangaUpdatesClient by lazy {
        client
            .newBuilder()
            .rateLimit(permits = 2, period = 1.seconds)
            .build()
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content.trim().takeIf { it.isNotEmpty() }
    }

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull

    private fun JsonObject.doubleOrNull(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull

    private fun getCachedIfFresh(key: String): Pair<Boolean, MangaRatingType?> {
        val entry = cache.get(key) ?: return false to null
        if (entry.value == null && (System.currentTimeMillis() - entry.cachedAtMs) >= NEGATIVE_CACHE_MS) {
            return false to null
        }
        return true to entry.value
    }

    private suspend fun loadCachedOrCoalesced(
        key: String,
        loader: suspend () -> MangaRatingType?,
    ): MangaRatingType? {
        val (hit, cached) = getCachedIfFresh(key)
        if (hit) return cached

        val created = CompletableDeferred<MangaRatingType?>()
        val existing = inFlight.putIfAbsent(key, created)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val result = loader()
            cache.put(key, CachedRating(result))
            created.complete(result)
            result
        } catch (e: CancellationException) {
            created.cancel(e)
            throw e
        } catch (e: Throwable) {
            created.complete(null)
            null
        } finally {
            inFlight.remove(key, created)
        }
    }

    internal fun cleanSearchTitle(raw: String): String {
        val stripped = EDITION_TAG_REGEX.replace(raw, " ").replace(WHITESPACE_REGEX, " ").trim()
        return stripped.ifEmpty { raw.trim() }
    }

    internal fun normalizeTitleForCompare(raw: String): String =
        POSSESSIVE_S_REGEX
            .replace(cleanSearchTitle(raw), "s")
            .lowercase(Locale.ROOT)
            .let { NON_ALNUM_REGEX.replace(it, " ") }
            .replace(WHITESPACE_REGEX, " ")
            .trim()

    private fun tokenizeTitle(normalized: String): Set<String> {
        val parts = normalized.split(' ').filter { it.isNotEmpty() }
        val filtered = parts.filter { it.length >= 2 || it.all(Char::isDigit) }
        return (filtered.ifEmpty { parts }).toSet()
    }

    internal fun titleMatchScore(
        query: String,
        candidates: List<String>,
    ): Double {
        val normalizedQuery = normalizeTitleForCompare(query)
        if (normalizedQuery.isEmpty()) return 0.0
        val queryTokens = tokenizeTitle(normalizedQuery)
        if (queryTokens.isEmpty()) return 0.0

        var best = 0.0
        for (candidate in candidates) {
            val normalizedCand = normalizeTitleForCompare(candidate)
            if (normalizedCand.isEmpty()) continue
            if (normalizedCand == normalizedQuery) return 1.0

            val candTokens = tokenizeTitle(normalizedCand)
            if (candTokens.isEmpty()) continue

            val intersection = queryTokens.intersect(candTokens).size
            if (intersection == 0) continue

            val union = queryTokens.union(candTokens).size
            var score = intersection.toDouble() / union.toDouble()

            val minSize = min(queryTokens.size, candTokens.size)
            val maxSize = max(queryTokens.size, candTokens.size)
            if (minSize >= 2 &&
                (queryTokens.containsAll(candTokens) || candTokens.containsAll(queryTokens)) &&
                minSize.toDouble() / maxSize.toDouble() >= 0.75
            ) {
                score = max(score, 0.82)
            }

            if (score > best) {
                best = score
            }
        }
        return best
    }

    internal fun parseAniListMedia(mediaObj: JsonObject): MangaRatingType? {
        val rawScore =
            mediaObj.intOrNull("averageScore")?.takeIf { it > 0 }
                ?: mediaObj.intOrNull("meanScore")?.takeIf { it > 0 }
                ?: return null

        val votes =
            (mediaObj["stats"] as? JsonObject)
                ?.get("scoreDistribution")
                ?.let { it as? JsonArray }
                ?.sumOf { entry -> (entry as? JsonObject)?.intOrNull("amount") ?: 0 }
                ?.takeIf { it > 0 }

        val titleObj = mediaObj["title"] as? JsonObject
        val matchedTitle =
            titleObj?.stringOrNull("english")
                ?: titleObj?.stringOrNull("romaji")
                ?: titleObj?.stringOrNull("native")

        return MangaRatingType(
            provider = "AniList",
            iconUrl = Track.proxyThumbnailUrl(TrackerManager.ANILIST),
            score = rawScore.toDouble(),
            maxScore = 100,
            displayScore = "$rawScore%",
            voteCount = votes,
            url = mediaObj.stringOrNull("siteUrl"),
            matchedTitle = matchedTitle,
        )
    }

    private fun extractAniListTitles(mediaObj: JsonObject): List<String> {
        val result = mutableListOf<String>()
        val titleObj = mediaObj["title"] as? JsonObject
        titleObj?.stringOrNull("romaji")?.let(result::add)
        titleObj?.stringOrNull("english")?.let(result::add)
        titleObj?.stringOrNull("native")?.let(result::add)
        (mediaObj["synonyms"] as? JsonArray)?.forEach { item ->
            (item as? JsonPrimitive)
                ?.takeIf { it !is JsonNull && it.isString }
                ?.content
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(result::add)
        }
        return result
    }

    internal fun parseAniListSearchResponse(
        queryTitle: String,
        jsonBody: String,
    ): MangaRatingType? {
        val root = runCatching { parserJson.parseToJsonElement(jsonBody).jsonObject }.getOrNull() ?: return null
        val mediaList =
            root["data"]
                ?.let { it as? JsonObject }
                ?.get("Page")
                ?.let { it as? JsonObject }
                ?.get("media")
                ?.let { it as? JsonArray }
                ?: return null

        var bestRating: MangaRatingType? = null
        var bestMatchScore = 0.0
        var bestVotes = -1

        for (element in mediaList) {
            val mediaObj = element as? JsonObject ?: continue
            val rating = parseAniListMedia(mediaObj) ?: continue
            val matchScore = titleMatchScore(queryTitle, extractAniListTitles(mediaObj))
            if (matchScore < MATCH_THRESHOLD) continue

            val votes = rating.voteCount ?: 0
            if (matchScore > bestMatchScore || (matchScore == bestMatchScore && votes > bestVotes)) {
                bestRating = rating
                bestMatchScore = matchScore
                bestVotes = votes
            }
        }
        return bestRating
    }

    internal fun parseJikanManga(mangaObj: JsonObject): MangaRatingType? {
        val score = mangaObj.doubleOrNull("score")?.takeIf { it > 0.0 } ?: return null
        val votes = mangaObj.intOrNull("scored_by")?.takeIf { it > 0 }
        val matchedTitle = mangaObj.stringOrNull("title_english") ?: mangaObj.stringOrNull("title")

        return MangaRatingType(
            provider = "MyAnimeList",
            iconUrl = Track.proxyThumbnailUrl(TrackerManager.MYANIMELIST),
            score = score,
            maxScore = 10,
            displayScore = String.format(Locale.US, "%.2f", score),
            voteCount = votes,
            url = mangaObj.stringOrNull("url"),
            matchedTitle = matchedTitle,
        )
    }

    private fun extractJikanTitles(mangaObj: JsonObject): List<String> {
        val result = mutableListOf<String>()
        mangaObj.stringOrNull("title")?.let(result::add)
        mangaObj.stringOrNull("title_english")?.let(result::add)
        mangaObj.stringOrNull("title_japanese")?.let(result::add)
        (mangaObj["title_synonyms"] as? JsonArray)?.forEach { item ->
            (item as? JsonPrimitive)
                ?.takeIf { it !is JsonNull && it.isString }
                ?.content
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(result::add)
        }
        (mangaObj["titles"] as? JsonArray)?.forEach { entry ->
            (entry as? JsonObject)?.stringOrNull("title")?.let(result::add)
        }
        return result
    }

    internal fun parseJikanSearchResponse(
        queryTitle: String,
        jsonBody: String,
    ): MangaRatingType? {
        val root = runCatching { parserJson.parseToJsonElement(jsonBody).jsonObject }.getOrNull() ?: return null
        val items = root["data"] as? JsonArray ?: return null

        var bestRating: MangaRatingType? = null
        var bestMatchScore = 0.0
        var bestVotes = -1

        for (element in items) {
            val mangaObj = element as? JsonObject ?: continue
            val rating = parseJikanManga(mangaObj) ?: continue
            val matchScore = titleMatchScore(queryTitle, extractJikanTitles(mangaObj))
            if (matchScore < MATCH_THRESHOLD) continue

            val votes = rating.voteCount ?: 0
            if (matchScore > bestMatchScore || (matchScore == bestMatchScore && votes > bestVotes)) {
                bestRating = rating
                bestMatchScore = matchScore
                bestVotes = votes
            }
        }
        return bestRating
    }

    private fun String.decodeMangaUpdatesTitle(): String? =
        replace(HTML_TAG_REGEX, "")
            .htmlDecode()
            .trim()
            .takeIf { it.isNotEmpty() }

    internal fun parseMangaUpdatesSeries(recordObj: JsonObject): MangaRatingType? {
        val score = recordObj.doubleOrNull("bayesian_rating")?.takeIf { it > 0.0 } ?: return null
        val votes = recordObj.intOrNull("rating_votes")?.takeIf { it > 0 }
        val matchedTitle = recordObj.stringOrNull("title")?.decodeMangaUpdatesTitle()

        return MangaRatingType(
            provider = "MangaUpdates",
            iconUrl = Track.proxyThumbnailUrl(TrackerManager.MANGA_UPDATES),
            score = score,
            maxScore = 10,
            displayScore = String.format(Locale.US, "%.2f", score),
            voteCount = votes,
            url = recordObj.stringOrNull("url"),
            matchedTitle = matchedTitle,
        )
    }

    private fun extractMangaUpdatesTitles(
        resultObj: JsonObject,
        recordObj: JsonObject,
    ): List<String> {
        val result = mutableListOf<String>()
        recordObj.stringOrNull("title")?.decodeMangaUpdatesTitle()?.let(result::add)
        resultObj.stringOrNull("hit_title")?.decodeMangaUpdatesTitle()?.let(result::add)
        (recordObj["associated"] as? JsonArray)?.forEach { entry ->
            (entry as? JsonObject)?.stringOrNull("title")?.decodeMangaUpdatesTitle()?.let(result::add)
        }
        return result
    }

    internal fun parseMangaUpdatesSearchResponse(
        queryTitle: String,
        jsonBody: String,
    ): MangaRatingType? {
        val root = runCatching { parserJson.parseToJsonElement(jsonBody).jsonObject }.getOrNull() ?: return null
        val results = root["results"] as? JsonArray ?: return null

        var bestRating: MangaRatingType? = null
        var bestMatchScore = 0.0
        var bestVotes = -1

        for (element in results) {
            val resultObj = element as? JsonObject ?: continue
            val recordObj = resultObj["record"] as? JsonObject ?: continue
            val rating = parseMangaUpdatesSeries(recordObj) ?: continue
            val matchScore = titleMatchScore(queryTitle, extractMangaUpdatesTitles(resultObj, recordObj))
            if (matchScore < MATCH_THRESHOLD) continue

            val votes = rating.voteCount ?: 0
            if (matchScore > bestMatchScore || (matchScore == bestMatchScore && votes > bestVotes)) {
                bestRating = rating
                bestMatchScore = matchScore
                bestVotes = votes
            }
        }
        return bestRating
    }

    private suspend fun fetchAniListById(remoteId: Long): MangaRatingType? =
        loadCachedOrCoalesced("al:$remoteId") {
            val payload =
                buildJsonObject {
                    put("query", ANILIST_MEDIA_BY_ID_QUERY)
                    putJsonObject("variables") {
                        put("id", remoteId)
                    }
                }
            runCatching {
                client
                    .newCall(POST(ANILIST_GRAPHQL_URL, body = payload.toString().toRequestBody(jsonMime)))
                    .await()
                    .use { response ->
                        if (!response.isSuccessful) return@use null
                        val root = parserJson.parseToJsonElement(response.body.string()).jsonObject
                        val media = root["data"]?.let { it as? JsonObject }?.get("Media") as? JsonObject ?: return@use null
                        parseAniListMedia(media)
                    }
            }.onFailure { e ->
                logger.debug(e) { "Failed to fetch AniList rating for media $remoteId" }
            }.getOrNull()
        }

    private suspend fun fetchJikanById(remoteId: Long): MangaRatingType? =
        loadCachedOrCoalesced("mal:$remoteId") {
            runCatching {
                jikanClient
                    .newCall(GET("$JIKAN_API_URL/$remoteId"))
                    .await()
                    .use { response ->
                        if (!response.isSuccessful) return@use null
                        val root = parserJson.parseToJsonElement(response.body.string()).jsonObject
                        val data = root["data"] as? JsonObject ?: return@use null
                        parseJikanManga(data)
                    }
            }.onFailure { e ->
                logger.debug(e) { "Failed to fetch Jikan rating for manga $remoteId" }
            }.getOrNull()
        }

    private suspend fun fetchMangaUpdatesById(remoteId: Long): MangaRatingType? =
        loadCachedOrCoalesced("mu:$remoteId") {
            runCatching {
                mangaUpdatesClient
                    .newCall(GET("$MANGA_UPDATES_SERIES_URL/$remoteId"))
                    .await()
                    .use { response ->
                        if (!response.isSuccessful) return@use null
                        val root = parserJson.parseToJsonElement(response.body.string()).jsonObject
                        parseMangaUpdatesSeries(root)
                    }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                logger.debug(e) { "Failed to fetch MangaUpdates rating for series $remoteId" }
            }.getOrNull()
        }

    private suspend fun searchAniListByTitle(cleanedTitle: String): MangaRatingType? {
        val payload =
            buildJsonObject {
                put("query", ANILIST_SEARCH_QUERY)
                putJsonObject("variables") {
                    put("search", cleanedTitle)
                }
            }
        return runCatching {
            client
                .newCall(POST(ANILIST_GRAPHQL_URL, body = payload.toString().toRequestBody(jsonMime)))
                .await()
                .use { response ->
                    if (!response.isSuccessful) return@use null
                    parseAniListSearchResponse(cleanedTitle, response.body.string())
                }
        }.onFailure { e ->
            logger.debug(e) { "AniList title rating search failed for '$cleanedTitle'" }
        }.getOrNull()
    }

    private suspend fun searchJikanByTitle(cleanedTitle: String): MangaRatingType? {
        val encoded = URLEncoder.encode(cleanedTitle, StandardCharsets.UTF_8)
        return runCatching {
            jikanClient
                .newCall(GET("$JIKAN_API_URL?q=$encoded&limit=5&sfw=false"))
                .await()
                .use { response ->
                    if (!response.isSuccessful) return@use null
                    parseJikanSearchResponse(cleanedTitle, response.body.string())
                }
        }.onFailure { e ->
            logger.debug(e) { "Jikan title rating search failed for '$cleanedTitle'" }
        }.getOrNull()
    }

    private suspend fun searchMangaUpdatesByTitle(cleanedTitle: String): MangaRatingType? {
        val payload =
            buildJsonObject {
                put("search", cleanedTitle)
                put("perpage", 5)
            }
        return runCatching {
            mangaUpdatesClient
                .newCall(POST("$MANGA_UPDATES_SERIES_URL/search", body = payload.toString().toRequestBody(jsonMime)))
                .await()
                .use { response ->
                    if (!response.isSuccessful) return@use null
                    parseMangaUpdatesSearchResponse(cleanedTitle, response.body.string())
                }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            logger.debug(e) { "MangaUpdates title rating search failed for '$cleanedTitle'" }
        }.getOrNull()
    }

    suspend fun getRating(mangaId: Int): MangaRatingType? {
        val lookup =
            transaction {
                val title =
                    MangaTable
                        .select(MangaTable.title)
                        .where { MangaTable.id eq mangaId }
                        .firstOrNull()
                        ?.get(MangaTable.title)
                        ?: return@transaction null

                val boundRemoteIds =
                    TrackRecordTable
                        .select(TrackRecordTable.trackerId, TrackRecordTable.remoteId)
                        .where {
                            (TrackRecordTable.mangaId eq mangaId) and
                                (
                                    TrackRecordTable.trackerId inList
                                        listOf(
                                            TrackerManager.ANILIST,
                                            TrackerManager.MYANIMELIST,
                                            TrackerManager.MANGA_UPDATES,
                                        )
                                ) and
                                (TrackRecordTable.remoteId greater 0L)
                        }.associate { it[TrackRecordTable.trackerId] to it[TrackRecordTable.remoteId] }

                title to boundRemoteIds
            } ?: return null

        val (rawTitle, boundRemoteIds) = lookup

        boundRemoteIds[TrackerManager.ANILIST]?.let { remoteId ->
            fetchAniListById(remoteId)?.let { return it }
        }
        boundRemoteIds[TrackerManager.MYANIMELIST]?.let { remoteId ->
            fetchJikanById(remoteId)?.let { return it }
        }
        boundRemoteIds[TrackerManager.MANGA_UPDATES]?.let { remoteId ->
            fetchMangaUpdatesById(remoteId)?.let { return it }
        }

        val cleanedTitle = cleanSearchTitle(rawTitle)
        val normalized = normalizeTitleForCompare(cleanedTitle)
        if (normalized.length < 2) return null

        val titleKey = "title:$normalized"
        return loadCachedOrCoalesced(titleKey) {
            searchAniListByTitle(cleanedTitle)
                ?: searchJikanByTitle(cleanedTitle)
                ?: searchMangaUpdatesByTitle(cleanedTitle)
        }
    }
}
