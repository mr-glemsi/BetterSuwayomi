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
import eu.kanade.tachiyomi.network.jsonMime
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.reactivecircus.cache4k.Cache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import okhttp3.Response
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert
import suwayomi.tachidesk.graphql.queries.LibraryRatingSyncStatusType
import suwayomi.tachidesk.graphql.queries.MangaRatingType
import suwayomi.tachidesk.manga.impl.track.Track
import suwayomi.tachidesk.manga.impl.track.Track.htmlDecode
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.model.table.CategoryMangaTable
import suwayomi.tachidesk.manga.model.table.MangaRatingTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.manga.model.table.toMangaRatingTypeOrNull
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.hours

object MangaRating {
    private val logger = KotlinLogging.logger {}
    private val network: NetworkHelper by injectLazy()
    private val parserJson = Json { ignoreUnknownKeys = true }

    private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
    private const val JIKAN_API_URL = "https://api.jikan.moe/v4/manga"
    private const val MANGA_UPDATES_SERIES_URL = "https://api.mangaupdates.com/v1/series"
    private const val MATCH_THRESHOLD = 0.78
    private const val MEMORY_POSITIVE_TTL_MS = 12L * 60L * 60L * 1000L
    private const val NEGATIVE_CACHE_MS = 60L * 60L * 1000L
    private const val TRANSIENT_FALLBACK_TTL_MS = 5L * 60L * 1000L
    private const val DB_POSITIVE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
    private const val DB_NEGATIVE_TTL_MS = 6L * 60L * 60L * 1000L
    private const val LIBRARY_SYNC_DELAY_MS = 250L
    private const val INTERACTIVE_MAX_WAIT_MS = 3_000L
    private const val SYNC_MAX_WAIT_MS = 70_000L

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncRunning = AtomicBoolean(false)
    private val syncTotal = AtomicInteger(0)
    private val syncProcessed = AtomicInteger(0)
    private val syncUpdated = AtomicInteger(0)

    private val BRACKET_BLOCK_REGEX = Regex("""[\(\[\u3010]([^\(\)\[\]\u3010\u3011]+)[\)\]\u3011]""")
    private val TRAILING_BRACKET_REGEX = Regex("""\s*[\(\[\u3010]([^\(\)\[\]\u3010\u3011]+)[\)\]\u3011]\s*$""")
    private val PROTECTED_BRACKET_REGEX =
        Regex(
            """\b(?:(?:light|web)\s+novel|novel|doujin(?:shi)?|anthology|spin[\s-]*off|side[\s-]*stor(?:y|ies)|gaiden|part\s*\d+|season\s*\d+|arc\s*\d+|chapter\s*\d+|ch\.?\s*\d+|vol(?:ume)?\.?\s*\d+|one[\s-]*shot|oneshot|sequel|prequel|pilot|prologue)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val AUTHOR_PREFIX_REGEX = Regex("""^(?:(?:story|art|written|illustrated|drawn)\s+)?by\s+""", RegexOption.IGNORE_CASE)
    private val CONTRACTION_REGEX = Regex("""['’](s|re|ve|ll|d|m|t)\b""", RegexOption.IGNORE_CASE)
    private val DIACRITICS_REGEX = Regex("""\p{M}+""")
    private val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val TAG_TOKEN_SPLIT_REGEX = Regex("""[\s\-/,|·•~:&]+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val HTML_TAG_REGEX = Regex("<[^>]+>")

    private val PLACEHOLDER_AUTHORS = setOf("unknown", "n/a", "na", "none", "anonymous", "anon", "-")

    private val KNOWN_NOISE_PHRASES =
        listOf(
            "full color",
            "full colour",
            "all ages",
            "official release",
            "official translation",
            "official english",
            "official simulpub",
            "web comic",
            "long strip",
            "pocket comics",
            "seven seas",
            "yen press",
            "line webtoon",
            "k manga",
            "r-18",
            "r 18",
            "r-19",
            "r 19",
            "b&w",
            "b w",
        )

    private val KNOWN_NOISE_CORE_TOKENS =
        setOf(
            "official",
            "colored",
            "color",
            "colour",
            "coloured",
            "webtoon",
            "webcomic",
            "manhwa",
            "manhua",
            "manga",
            "comic",
            "comics",
            "toon",
            "uncensored",
            "censored",
            "remastered",
            "remaster",
            "raw",
            "raws",
            "digital",
            "hd",
            "hq",
            "complete",
            "completed",
            "vertical",
            "scroll",
            "serialized",
            "serialization",
            "simulpub",
            "scanlation",
            "scans",
            "scan",
            "tl",
            "mtl",
            "promo",
            "promotional",
            "mature",
            "adult",
            "nsfw",
            "sfw",
            "18+",
            "r18",
            "19+",
            "r19",
            "15+",
            "tr",
            "tur",
            "turkish",
            "turkce",
            "en",
            "eng",
            "english",
            "jp",
            "jpn",
            "japanese",
            "kr",
            "kor",
            "korean",
            "cn",
            "chn",
            "ch",
            "chinese",
            "es",
            "esp",
            "spanish",
            "fr",
            "fre",
            "french",
            "de",
            "ger",
            "german",
            "pt",
            "br",
            "portuguese",
            "ru",
            "rus",
            "russian",
            "id",
            "ind",
            "indonesian",
            "vi",
            "vie",
            "vietnamese",
            "ar",
            "ara",
            "arabic",
            "it",
            "ita",
            "italian",
            "pl",
            "pol",
            "polish",
            "th",
            "tha",
            "thai",
            "tapas",
            "tappytoon",
            "lezhin",
            "toomics",
            "manta",
            "comikey",
            "mangaplus",
            "viz",
            "kodansha",
            "bilibili",
            "kakaopage",
            "kakao",
            "naver",
            "bomtoon",
            "ridibooks",
            "ridi",
            "toptoon",
            "inkr",
            "mangamo",
            "azuki",
            "kmanga",
            "asura",
            "flame",
            "reaper",
            "rizz",
            "luminous",
            "vortex",
            "bato",
            "batoto",
            "mangadex",
        )

    private val KNOWN_NOISE_MODIFIER_TOKENS =
        setOf(
            "full",
            "web",
            "release",
            "edition",
            "ed",
            "version",
            "ver",
            "translation",
            "translated",
            "fan",
            "preview",
            "and",
            "by",
            "x",
            "team",
            "group",
            "studio",
            "studios",
            "ages",
            "r",
            "18",
            "19",
            "15",
            "only",
            "edit",
            "edited",
            "clean",
            "fixed",
            "revised",
            "bw",
            "monochrome",
            "strip",
        )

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
          Page(page: 1, perPage: 10) {
            media(search: ${'$'}search, type: MANGA, format_not_in: [NOVEL]) {
              id
              format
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

    internal sealed class ProviderLookupResult {
        data class Found(
            val rating: MangaRatingType,
        ) : ProviderLookupResult()

        data object NotFound : ProviderLookupResult()

        data class TransientFailure(
            val retryAfterMs: Long? = null,
        ) : ProviderLookupResult()
    }

    internal data class ResolvedRatingResult(
        val rating: MangaRatingType?,
        val degradedByTransientFailure: Boolean,
    )

    private data class CachedRating(
        val value: MangaRatingType?,
        val cachedAtMs: Long = System.currentTimeMillis(),
        val ttlMs: Long = if (value != null) MEMORY_POSITIVE_TTL_MS else NEGATIVE_CACHE_MS,
        val degraded: Boolean = false,
    )

    private class SlidingWindowPacer(
        private val maxRequests: Int,
        private val windowMs: Long,
        private val minIntervalMs: Long = 0L,
    ) {
        private val mutex = Mutex()
        private val timestamps = ArrayDeque<Long>()

        @Volatile
        private var blockedUntilMs: Long = 0L

        fun markBlocked(retryAfterMs: Long) {
            val until = System.currentTimeMillis() + retryAfterMs.coerceIn(1_000L, 65_000L)
            if (until > blockedUntilMs) {
                blockedUntilMs = until
            }
        }

        suspend fun acquire(maxWaitMs: Long): Boolean {
            while (true) {
                var sleepMs = 0L
                mutex.withLock {
                    val now = System.currentTimeMillis()
                    while (timestamps.isNotEmpty() && now - timestamps.first() >= windowMs) {
                        timestamps.removeFirst()
                    }
                    val blockWait = (blockedUntilMs - now).coerceAtLeast(0L)
                    val windowWait =
                        if (timestamps.size >= maxRequests) {
                            (windowMs - (now - timestamps.first())).coerceAtLeast(1L)
                        } else {
                            0L
                        }
                    val spacingWait =
                        if (minIntervalMs > 0L && timestamps.isNotEmpty()) {
                            (minIntervalMs - (now - timestamps.last())).coerceAtLeast(0L)
                        } else {
                            0L
                        }
                    sleepMs = maxOf(blockWait, windowWait, spacingWait)
                    if (sleepMs == 0L) {
                        timestamps.addLast(now)
                        return true
                    }
                    if (sleepMs > maxWaitMs) {
                        return false
                    }
                }
                delay(sleepMs)
            }
        }
    }

    private val aniListPacer = SlidingWindowPacer(maxRequests = 24, windowMs = 60_000L, minIntervalMs = 0L)
    private val jikanPacer = SlidingWindowPacer(maxRequests = 45, windowMs = 60_000L, minIntervalMs = 450L)
    private val mangaUpdatesPacer = SlidingWindowPacer(maxRequests = 90, windowMs = 60_000L, minIntervalMs = 400L)

    private val cache =
        Cache
            .Builder<String, CachedRating>()
            .maximumCacheSize(2000)
            .expireAfterWrite(12.hours)
            .build()

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<ResolvedRatingResult>>()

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

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content.trim().takeIf { it.isNotEmpty() }
    }

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull

    private fun JsonObject.doubleOrNull(key: String): Double? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull

    private fun getCachedIfFresh(key: String): Pair<Boolean, ResolvedRatingResult?> {
        val entry = cache.get(key) ?: return false to null
        if ((System.currentTimeMillis() - entry.cachedAtMs) >= entry.ttlMs) {
            return false to null
        }
        return true to ResolvedRatingResult(entry.value, entry.degraded)
    }

    private suspend fun loadCachedOrCoalesced(
        key: String,
        forceRefresh: Boolean = false,
        loader: suspend () -> ResolvedRatingResult,
    ): ResolvedRatingResult {
        if (!forceRefresh) {
            val (hit, cached) = getCachedIfFresh(key)
            if (hit && cached != null) return cached
        }

        val created = CompletableDeferred<ResolvedRatingResult>()
        val existing = inFlight.putIfAbsent(key, created)
        if (existing != null) {
            return existing.await()
        }

        return try {
            val result = loader()
            val ttl =
                when {
                    result.degradedByTransientFailure -> TRANSIENT_FALLBACK_TTL_MS
                    result.rating != null -> MEMORY_POSITIVE_TTL_MS
                    else -> NEGATIVE_CACHE_MS
                }
            cache.put(
                key,
                CachedRating(
                    value = result.rating,
                    ttlMs = ttl,
                    degraded = result.degradedByTransientFailure,
                ),
            )
            created.complete(result)
            result
        } catch (e: CancellationException) {
            created.cancel(e)
            throw e
        } catch (e: Throwable) {
            val fallback = ResolvedRatingResult(null, degradedByTransientFailure = true)
            created.complete(fallback)
            fallback
        } finally {
            inFlight.remove(key, created)
        }
    }

    private fun foldAsciiDiacritics(raw: String): String =
        DIACRITICS_REGEX
            .replace(Normalizer.normalize(raw, Normalizer.Form.NFKD), "")
            .replace('ı', 'i')
            .replace('İ', 'I')
            .lowercase(Locale.ROOT)

    private fun extractCreatorTokens(
        author: String?,
        artist: String?,
    ): Pair<Set<String>, List<String>> {
        val tokens = mutableSetOf<String>()
        val fullNames = mutableListOf<String>()
        for (raw in listOfNotNull(author, artist)) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val folded = foldAsciiDiacritics(trimmed)
            if (folded in PLACEHOLDER_AUTHORS) continue
            val cleanedFull = NON_ALNUM_REGEX.replace(folded, " ").replace(WHITESPACE_REGEX, " ").trim()
            if (cleanedFull.length >= 2 && cleanedFull !in PLACEHOLDER_AUTHORS) {
                fullNames.add(cleanedFull)
            }
            cleanedFull
                .split(' ')
                .filter { it.length >= 2 && it !in PLACEHOLDER_AUTHORS }
                .forEach(tokens::add)
        }
        return tokens to fullNames
    }

    private fun isKnownNoiseOrAuthorTag(
        rawContent: String,
        creatorTokens: Set<String>,
        creatorNames: List<String>,
    ): Boolean {
        val trimmed = rawContent.trim()
        if (trimmed.isEmpty()) return false
        if (PROTECTED_BRACKET_REGEX.containsMatchIn(trimmed)) return false

        val folded = foldAsciiDiacritics(trimmed)
        val withoutAuthorPrefix = AUTHOR_PREFIX_REGEX.replace(folded, "").trim()

        var remaining = withoutAuthorPrefix
        var matchedCoreNoise = false
        for (phrase in KNOWN_NOISE_PHRASES) {
            val phraseRegex = Regex("""(?<![\p{L}\p{N}])${Regex.escape(phrase)}(?![\p{L}\p{N}])""")
            if (phraseRegex.containsMatchIn(remaining)) {
                matchedCoreNoise = true
                remaining = phraseRegex.replace(remaining, " ")
            }
        }

        val tokens =
            TAG_TOKEN_SPLIT_REGEX
                .split(remaining.trim())
                .map { it.trim('.', '!', '?') }
                .filter { it.isNotEmpty() }

        if (tokens.isEmpty()) {
            return matchedCoreNoise
        }

        var matchedAuthor = false
        val normalizedContent = NON_ALNUM_REGEX.replace(withoutAuthorPrefix, " ").replace(WHITESPACE_REGEX, " ").trim()
        if (normalizedContent.length >= 3 && creatorNames.any { it == normalizedContent || it.contains(normalizedContent) }) {
            return true
        }

        for (token in tokens) {
            when {
                token in KNOWN_NOISE_CORE_TOKENS -> matchedCoreNoise = true
                token in creatorTokens -> matchedAuthor = true
                token in KNOWN_NOISE_MODIFIER_TOKENS -> Unit
                else -> return false
            }
        }

        return matchedCoreNoise || matchedAuthor
    }

    internal fun cleanSearchTitle(
        raw: String,
        author: String? = null,
        artist: String? = null,
    ): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""

        val (creatorTokens, creatorNames) = extractCreatorTokens(author, artist)
        val sb = StringBuilder(trimmed)
        for (match in BRACKET_BLOCK_REGEX.findAll(trimmed).toList().asReversed()) {
            val inner = match.groupValues[1]
            if (!isKnownNoiseOrAuthorTag(inner, creatorTokens, creatorNames)) continue
            val candidate = sb.substring(0, match.range.first) + " " + sb.substring(match.range.last + 1)
            if (NON_ALNUM_REGEX.replace(candidate, "").length >= 2) {
                sb.replace(match.range.first, match.range.last + 1, " ")
            }
        }
        return sb.toString().replace(WHITESPACE_REGEX, " ").trim().ifEmpty { trimmed }
    }

    internal fun stripFallbackTrailingBrackets(cleanedTitle: String): String? {
        var current = cleanedTitle.trim()
        var changed = false
        while (true) {
            val match = TRAILING_BRACKET_REGEX.find(current) ?: break
            val inner = match.groupValues[1].trim()
            if (inner.isEmpty() || PROTECTED_BRACKET_REGEX.containsMatchIn(inner)) break
            val wordCount = inner.split(WHITESPACE_REGEX).count { it.isNotEmpty() }
            if (wordCount > 5 || inner.length > 45) break

            val candidate = current.substring(0, match.range.first).trim()
            val normalizedCandidate = normalizeTitleForCompare(candidate)
            val candidateTokens = tokenizeTitle(normalizedCandidate)
            if (normalizedCandidate.length < 4 && candidateTokens.size < 2) break

            current = candidate
            changed = true
        }
        return if (changed && current != cleanedTitle.trim()) current else null
    }

    internal fun normalizeTitleForCompare(raw: String): String =
        CONTRACTION_REGEX
            .replace(cleanSearchTitle(raw), "$1")
            .let(::foldAsciiDiacritics)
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

    private fun scoreTitleCandidates(
        cleanedTitle: String,
        fallbackTitle: String?,
        candidates: List<String>,
    ): Double {
        val primary = titleMatchScore(cleanedTitle, candidates)
        val fallback = fallbackTitle?.let { titleMatchScore(it, candidates) * 0.99 } ?: 0.0
        return max(primary, fallback)
    }

    internal fun parseAniListSearchResponse(
        queryTitle: String,
        jsonBody: String,
        fallbackTitle: String? = stripFallbackTrailingBrackets(queryTitle),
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
            val format = mediaObj.stringOrNull("format")
            if (format.equals("NOVEL", ignoreCase = true)) continue
            val rating = parseAniListMedia(mediaObj) ?: continue
            val matchScore = scoreTitleCandidates(queryTitle, fallbackTitle, extractAniListTitles(mediaObj))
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
        fallbackTitle: String? = stripFallbackTrailingBrackets(queryTitle),
    ): MangaRatingType? {
        val root = runCatching { parserJson.parseToJsonElement(jsonBody).jsonObject }.getOrNull() ?: return null
        val items = root["data"] as? JsonArray ?: return null

        var bestRating: MangaRatingType? = null
        var bestMatchScore = 0.0
        var bestVotes = -1

        for (element in items) {
            val mangaObj = element as? JsonObject ?: continue
            val entryType = mangaObj.stringOrNull("type")
            if (entryType.equals("Light Novel", ignoreCase = true) || entryType.equals("Novel", ignoreCase = true)) {
                continue
            }
            val rating = parseJikanManga(mangaObj) ?: continue
            val matchScore = scoreTitleCandidates(queryTitle, fallbackTitle, extractJikanTitles(mangaObj))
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
        fallbackTitle: String? = stripFallbackTrailingBrackets(queryTitle),
    ): MangaRatingType? {
        val root = runCatching { parserJson.parseToJsonElement(jsonBody).jsonObject }.getOrNull() ?: return null
        val results = root["results"] as? JsonArray ?: return null

        var bestRating: MangaRatingType? = null
        var bestMatchScore = 0.0
        var bestVotes = -1

        for (element in results) {
            val resultObj = element as? JsonObject ?: continue
            val recordObj = resultObj["record"] as? JsonObject ?: continue
            if (recordObj.stringOrNull("type").equals("Novel", ignoreCase = true)) continue
            val rating = parseMangaUpdatesSeries(recordObj) ?: continue
            val matchScore = scoreTitleCandidates(queryTitle, fallbackTitle, extractMangaUpdatesTitles(resultObj, recordObj))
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

    private fun parseRetryAfterMs(
        response: Response,
        defaultMs: Long,
    ): Long {
        val retryAfterSec = response.header("Retry-After")?.trim()?.toLongOrNull()
        if (retryAfterSec != null && retryAfterSec > 0) {
            return (retryAfterSec * 1000L).coerceIn(1_000L, 65_000L)
        }
        val resetEpochSec = response.header("X-RateLimit-Reset")?.trim()?.toLongOrNull()
        if (resetEpochSec != null) {
            val delta = resetEpochSec * 1000L - System.currentTimeMillis()
            if (delta > 0) {
                return (delta + 1_000L).coerceIn(1_000L, 65_000L)
            }
        }
        return defaultMs
    }

    private fun updateAniListPacerFromHeaders(response: Response) {
        val remaining = response.header("X-RateLimit-Remaining")?.trim()?.toIntOrNull()
        if (remaining != null && remaining <= 1) {
            aniListPacer.markBlocked(parseRetryAfterMs(response, defaultMs = 15_000L))
        }
    }

    private suspend fun executeWithPacer(
        pacer: SlidingWindowPacer,
        allowRateLimitWait: Boolean,
        block: suspend () -> ProviderLookupResult,
    ): ProviderLookupResult {
        val maxWaitMs = if (allowRateLimitWait) SYNC_MAX_WAIT_MS else INTERACTIVE_MAX_WAIT_MS
        if (!pacer.acquire(maxWaitMs)) {
            return ProviderLookupResult.TransientFailure()
        }
        val first = block()
        if (allowRateLimitWait && first is ProviderLookupResult.TransientFailure && first.retryAfterMs != null) {
            if (!pacer.acquire(maxWaitMs)) {
                return first
            }
            return block()
        }
        return first
    }

    private suspend fun fetchAniListById(
        remoteId: Long,
        forceRefresh: Boolean = false,
        allowRateLimitWait: Boolean = false,
    ): ResolvedRatingResult =
        loadCachedOrCoalesced("al:$remoteId", forceRefresh) {
            val payload =
                buildJsonObject {
                    put("query", ANILIST_MEDIA_BY_ID_QUERY)
                    putJsonObject("variables") {
                        put("id", remoteId)
                    }
                }
            val outcome =
                executeWithPacer(aniListPacer, allowRateLimitWait) {
                    try {
                        client
                            .newCall(POST(ANILIST_GRAPHQL_URL, body = payload.toString().toRequestBody(jsonMime)))
                            .await()
                            .use { response ->
                                if (response.code == 429) {
                                    val retryMs = parseRetryAfterMs(response, defaultMs = 60_000L)
                                    aniListPacer.markBlocked(retryMs)
                                    return@use ProviderLookupResult.TransientFailure(retryMs)
                                }
                                if (response.code >= 500) {
                                    return@use ProviderLookupResult.TransientFailure()
                                }
                                updateAniListPacerFromHeaders(response)
                                if (!response.isSuccessful) {
                                    return@use ProviderLookupResult.NotFound
                                }
                                val root = parserJson.parseToJsonElement(response.body.string()).jsonObject
                                val media =
                                    root["data"]?.let { it as? JsonObject }?.get("Media") as? JsonObject
                                        ?: return@use ProviderLookupResult.NotFound
                                parseAniListMedia(media)?.let(ProviderLookupResult::Found)
                                    ?: ProviderLookupResult.NotFound
                            }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.debug(e) { "Failed to fetch AniList rating for media $remoteId" }
                        ProviderLookupResult.TransientFailure()
                    }
                }
            when (outcome) {
                is ProviderLookupResult.Found -> ResolvedRatingResult(outcome.rating, degradedByTransientFailure = false)
                ProviderLookupResult.NotFound -> ResolvedRatingResult(null, degradedByTransientFailure = false)
                is ProviderLookupResult.TransientFailure -> ResolvedRatingResult(null, degradedByTransientFailure = true)
            }
        }

    private suspend fun fetchJikanById(
        remoteId: Long,
        forceRefresh: Boolean = false,
        allowRateLimitWait: Boolean = false,
    ): ResolvedRatingResult =
        loadCachedOrCoalesced("mal:$remoteId", forceRefresh) {
            val outcome =
                executeWithPacer(jikanPacer, allowRateLimitWait) {
                    try {
                        client
                            .newCall(GET("$JIKAN_API_URL/$remoteId"))
                            .await()
                            .use { response ->
                                if (response.code == 429) {
                                    val retryMs = parseRetryAfterMs(response, defaultMs = 15_000L)
                                    jikanPacer.markBlocked(retryMs)
                                    return@use ProviderLookupResult.TransientFailure(retryMs)
                                }
                                if (response.code >= 500) {
                                    return@use ProviderLookupResult.TransientFailure()
                                }
                                if (!response.isSuccessful) {
                                    return@use ProviderLookupResult.NotFound
                                }
                                val root = parserJson.parseToJsonElement(response.body.string()).jsonObject
                                val data = root["data"] as? JsonObject ?: return@use ProviderLookupResult.NotFound
                                parseJikanManga(data)?.let(ProviderLookupResult::Found)
                                    ?: ProviderLookupResult.NotFound
                            }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.debug(e) { "Failed to fetch Jikan rating for manga $remoteId" }
                        ProviderLookupResult.TransientFailure()
                    }
                }
            when (outcome) {
                is ProviderLookupResult.Found -> ResolvedRatingResult(outcome.rating, degradedByTransientFailure = false)
                ProviderLookupResult.NotFound -> ResolvedRatingResult(null, degradedByTransientFailure = false)
                is ProviderLookupResult.TransientFailure -> ResolvedRatingResult(null, degradedByTransientFailure = true)
            }
        }

    private suspend fun fetchMangaUpdatesById(
        remoteId: Long,
        forceRefresh: Boolean = false,
        allowRateLimitWait: Boolean = false,
    ): ResolvedRatingResult =
        loadCachedOrCoalesced("mu:$remoteId", forceRefresh) {
            val outcome =
                executeWithPacer(mangaUpdatesPacer, allowRateLimitWait) {
                    try {
                        client
                            .newCall(GET("$MANGA_UPDATES_SERIES_URL/$remoteId"))
                            .await()
                            .use { response ->
                                if (response.code == 429) {
                                    val retryMs = parseRetryAfterMs(response, defaultMs = 15_000L)
                                    mangaUpdatesPacer.markBlocked(retryMs)
                                    return@use ProviderLookupResult.TransientFailure(retryMs)
                                }
                                if (response.code >= 500) {
                                    return@use ProviderLookupResult.TransientFailure()
                                }
                                if (!response.isSuccessful) {
                                    return@use ProviderLookupResult.NotFound
                                }
                                val root = parserJson.parseToJsonElement(response.body.string()).jsonObject
                                parseMangaUpdatesSeries(root)?.let(ProviderLookupResult::Found)
                                    ?: ProviderLookupResult.NotFound
                            }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        logger.debug(e) { "Failed to fetch MangaUpdates rating for series $remoteId" }
                        ProviderLookupResult.TransientFailure()
                    }
                }
            when (outcome) {
                is ProviderLookupResult.Found -> ResolvedRatingResult(outcome.rating, degradedByTransientFailure = false)
                ProviderLookupResult.NotFound -> ResolvedRatingResult(null, degradedByTransientFailure = false)
                is ProviderLookupResult.TransientFailure -> ResolvedRatingResult(null, degradedByTransientFailure = true)
            }
        }

    private suspend fun searchAniListByTitle(
        cleanedTitle: String,
        fallbackTitle: String?,
        allowRateLimitWait: Boolean,
    ): ProviderLookupResult {
        val searchQuery = fallbackTitle ?: cleanedTitle
        val payload =
            buildJsonObject {
                put("query", ANILIST_SEARCH_QUERY)
                putJsonObject("variables") {
                    put("search", searchQuery)
                }
            }
        return executeWithPacer(aniListPacer, allowRateLimitWait) {
            try {
                client
                    .newCall(POST(ANILIST_GRAPHQL_URL, body = payload.toString().toRequestBody(jsonMime)))
                    .await()
                    .use { response ->
                        if (response.code == 429) {
                            val retryMs = parseRetryAfterMs(response, defaultMs = 60_000L)
                            aniListPacer.markBlocked(retryMs)
                            return@use ProviderLookupResult.TransientFailure(retryMs)
                        }
                        if (response.code >= 500) {
                            return@use ProviderLookupResult.TransientFailure()
                        }
                        updateAniListPacerFromHeaders(response)
                        if (!response.isSuccessful) {
                            return@use ProviderLookupResult.NotFound
                        }
                        parseAniListSearchResponse(cleanedTitle, response.body.string(), fallbackTitle)
                            ?.let(ProviderLookupResult::Found)
                            ?: ProviderLookupResult.NotFound
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.debug(e) { "AniList title rating search failed for '$searchQuery'" }
                ProviderLookupResult.TransientFailure()
            }
        }
    }

    private suspend fun searchJikanByTitle(
        cleanedTitle: String,
        fallbackTitle: String?,
        allowRateLimitWait: Boolean,
    ): ProviderLookupResult {
        val searchQuery = fallbackTitle ?: cleanedTitle
        val encoded = URLEncoder.encode(searchQuery, StandardCharsets.UTF_8)
        return executeWithPacer(jikanPacer, allowRateLimitWait) {
            try {
                client
                    .newCall(GET("$JIKAN_API_URL?q=$encoded&limit=10&sfw=false"))
                    .await()
                    .use { response ->
                        if (response.code == 429) {
                            val retryMs = parseRetryAfterMs(response, defaultMs = 15_000L)
                            jikanPacer.markBlocked(retryMs)
                            return@use ProviderLookupResult.TransientFailure(retryMs)
                        }
                        if (response.code >= 500) {
                            return@use ProviderLookupResult.TransientFailure()
                        }
                        if (!response.isSuccessful) {
                            return@use ProviderLookupResult.NotFound
                        }
                        parseJikanSearchResponse(cleanedTitle, response.body.string(), fallbackTitle)
                            ?.let(ProviderLookupResult::Found)
                            ?: ProviderLookupResult.NotFound
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.debug(e) { "Jikan title rating search failed for '$searchQuery'" }
                ProviderLookupResult.TransientFailure()
            }
        }
    }

    private suspend fun searchMangaUpdatesByTitle(
        cleanedTitle: String,
        fallbackTitle: String?,
        allowRateLimitWait: Boolean,
    ): ProviderLookupResult {
        val searchQuery = fallbackTitle ?: cleanedTitle
        val payload =
            buildJsonObject {
                put("search", searchQuery)
                put("perpage", 10)
            }
        return executeWithPacer(mangaUpdatesPacer, allowRateLimitWait) {
            try {
                client
                    .newCall(POST("$MANGA_UPDATES_SERIES_URL/search", body = payload.toString().toRequestBody(jsonMime)))
                    .await()
                    .use { response ->
                        if (response.code == 429) {
                            val retryMs = parseRetryAfterMs(response, defaultMs = 15_000L)
                            mangaUpdatesPacer.markBlocked(retryMs)
                            return@use ProviderLookupResult.TransientFailure(retryMs)
                        }
                        if (response.code >= 500) {
                            return@use ProviderLookupResult.TransientFailure()
                        }
                        if (!response.isSuccessful) {
                            return@use ProviderLookupResult.NotFound
                        }
                        parseMangaUpdatesSearchResponse(cleanedTitle, response.body.string(), fallbackTitle)
                            ?.let(ProviderLookupResult::Found)
                            ?: ProviderLookupResult.NotFound
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.debug(e) { "MangaUpdates title rating search failed for '$searchQuery'" }
                ProviderLookupResult.TransientFailure()
            }
        }
    }

    internal suspend fun resolveTitleCascade(
        aniListLookup: suspend () -> ProviderLookupResult,
        jikanLookup: suspend () -> ProviderLookupResult,
        mangaUpdatesLookup: suspend () -> ProviderLookupResult,
    ): ResolvedRatingResult {
        var hadHigherPriorityTransientFailure = false

        when (val aniList = aniListLookup()) {
            is ProviderLookupResult.Found -> return ResolvedRatingResult(aniList.rating, degradedByTransientFailure = false)
            is ProviderLookupResult.TransientFailure -> hadHigherPriorityTransientFailure = true
            ProviderLookupResult.NotFound -> Unit
        }

        when (val jikan = jikanLookup()) {
            is ProviderLookupResult.Found -> return ResolvedRatingResult(jikan.rating, degradedByTransientFailure = hadHigherPriorityTransientFailure)
            is ProviderLookupResult.TransientFailure -> hadHigherPriorityTransientFailure = true
            ProviderLookupResult.NotFound -> Unit
        }

        return when (val mu = mangaUpdatesLookup()) {
            is ProviderLookupResult.Found -> ResolvedRatingResult(mu.rating, degradedByTransientFailure = hadHigherPriorityTransientFailure)
            is ProviderLookupResult.TransientFailure -> ResolvedRatingResult(null, degradedByTransientFailure = true)
            ProviderLookupResult.NotFound -> ResolvedRatingResult(null, degradedByTransientFailure = hadHigherPriorityTransientFailure)
        }
    }

    private fun isDbCacheFresh(
        fetchedAtMs: Long,
        hasValue: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val ttl = if (hasValue) DB_POSITIVE_TTL_MS else DB_NEGATIVE_TTL_MS
        return (nowMs - fetchedAtMs) < ttl
    }

    fun getCachedRatingsByMangaIds(mangaIds: List<Int>): Map<Int, MangaRatingType?> {
        if (mangaIds.isEmpty()) return emptyMap()
        return transaction {
            MangaRatingTable
                .selectAll()
                .where { MangaRatingTable.manga inList mangaIds }
                .associate { row -> row[MangaRatingTable.manga].value to row.toMangaRatingTypeOrNull() }
        }
    }

    internal fun persistRating(
        mangaId: Int,
        rating: MangaRatingType?,
        fetchedAtMs: Long = System.currentTimeMillis(),
        degradedByTransientFailure: Boolean = false,
    ) {
        val effectiveFetchedAt =
            if (degradedByTransientFailure) {
                val baseTtl = if (rating != null) DB_POSITIVE_TTL_MS else DB_NEGATIVE_TTL_MS
                fetchedAtMs - (baseTtl - TRANSIENT_FALLBACK_TTL_MS).coerceAtLeast(0L)
            } else {
                fetchedAtMs
            }
        transaction {
            MangaRatingTable.upsert(MangaRatingTable.manga) {
                it[MangaRatingTable.manga] = mangaId
                it[MangaRatingTable.provider] = rating?.provider
                it[MangaRatingTable.iconUrl] = rating?.iconUrl
                it[MangaRatingTable.score] = rating?.score
                it[MangaRatingTable.maxScore] = rating?.maxScore
                it[MangaRatingTable.normalizedScore] = rating?.normalizedScore
                it[MangaRatingTable.displayScore] = rating?.displayScore
                it[MangaRatingTable.voteCount] = rating?.voteCount
                it[MangaRatingTable.url] = rating?.url
                it[MangaRatingTable.matchedTitle] = rating?.matchedTitle
                it[MangaRatingTable.fetchedAt] = effectiveFetchedAt
            }
        }
    }

    fun invalidateMangaRating(mangaId: Int) {
        val titleMeta =
            transaction {
                MangaRatingTable.deleteWhere { MangaRatingTable.manga eq mangaId }
                MangaTable
                    .select(MangaTable.title, MangaTable.author, MangaTable.artist)
                    .where { MangaTable.id eq mangaId }
                    .firstOrNull()
                    ?.let { Triple(it[MangaTable.title], it[MangaTable.author], it[MangaTable.artist]) }
            }
        if (titleMeta != null) {
            val (rawTitle, author, artist) = titleMeta
            val cleaned = cleanSearchTitle(rawTitle, author, artist)
            val normalized = normalizeTitleForCompare(cleaned)
            if (normalized.isNotEmpty()) {
                cache.invalidate("title:$normalized")
            }
            stripFallbackTrailingBrackets(cleaned)?.let { fallback ->
                val fallbackNorm = normalizeTitleForCompare(fallback)
                if (fallbackNorm.isNotEmpty()) {
                    cache.invalidate("title:$fallbackNorm")
                }
            }
        }
    }

    private fun readFreshDbCache(mangaId: Int): Pair<Boolean, MangaRatingType?> =
        transaction {
            val row =
                MangaRatingTable
                    .selectAll()
                    .where { MangaRatingTable.manga eq mangaId }
                    .firstOrNull()
                    ?: return@transaction false to null

            val rating = row.toMangaRatingTypeOrNull()
            if (!isDbCacheFresh(row[MangaRatingTable.fetchedAt], rating != null)) {
                return@transaction false to null
            }
            true to rating
        }

    fun getLibraryRatingSyncStatus(): LibraryRatingSyncStatusType =
        LibraryRatingSyncStatusType(
            running = syncRunning.get(),
            total = syncTotal.get(),
            processed = syncProcessed.get(),
            updated = syncUpdated.get(),
        )

    fun startLibraryRatingSync(
        userId: Int,
        categoryId: Int? = null,
        forceRefresh: Boolean = false,
    ): LibraryRatingSyncStatusType {
        if (!syncRunning.compareAndSet(false, true)) {
            return getLibraryRatingSyncStatus()
        }

        val targetIds =
            try {
                val defaultCategoryId = Category.getDefaultCategoryId(userId)
                val libraryIds =
                    transaction {
                        when {
                            categoryId == null ->
                                MangaTable
                                    .getWithUserData(userId)
                                    .select(MangaTable.id)
                                    .where { MangaUserTable.inLibrary eq true }
                                    .map { it[MangaTable.id].value }

                            categoryId == defaultCategoryId || categoryId == 0 ->
                                MangaTable
                                    .getWithUserData(userId)
                                    .leftJoin(
                                        CategoryMangaTable,
                                        onColumn = { MangaTable.id },
                                        otherColumn = { CategoryMangaTable.manga },
                                        additionalConstraint = { CategoryMangaTable.user eq userId },
                                    ).select(MangaTable.id)
                                    .where { MangaUserTable.inLibrary eq true }
                                    .andWhere { CategoryMangaTable.manga.isNull() }
                                    .map { it[MangaTable.id].value }

                            else ->
                                CategoryMangaTable
                                    .innerJoin(MangaTable.getWithUserData(userId))
                                    .select(MangaTable.id)
                                    .where {
                                        (CategoryMangaTable.category eq categoryId) and
                                            (CategoryMangaTable.user eq userId) and
                                            (MangaUserTable.inLibrary eq true)
                                    }.map { it[MangaTable.id].value }
                        }.distinct()
                    }

                if (libraryIds.isEmpty()) {
                    emptyList()
                } else if (forceRefresh) {
                    libraryIds
                } else {
                    val now = System.currentTimeMillis()
                    val freshIds =
                        transaction {
                            MangaRatingTable
                                .select(MangaRatingTable.manga, MangaRatingTable.provider, MangaRatingTable.fetchedAt)
                                .where { MangaRatingTable.manga inList libraryIds }
                                .mapNotNull { row ->
                                    val fresh =
                                        isDbCacheFresh(
                                            row[MangaRatingTable.fetchedAt],
                                            row[MangaRatingTable.provider] != null,
                                            now,
                                        )
                                    if (fresh) row[MangaRatingTable.manga].value else null
                                }.toHashSet()
                        }
                    libraryIds.filterNot { it in freshIds }
                }
            } catch (e: Throwable) {
                syncRunning.set(false)
                throw e
            }

        if (targetIds.isEmpty()) {
            syncTotal.set(0)
            syncProcessed.set(0)
            syncUpdated.set(0)
            syncRunning.set(false)
            return getLibraryRatingSyncStatus()
        }

        syncTotal.set(targetIds.size)
        syncProcessed.set(0)
        syncUpdated.set(0)

        syncScope.launch {
            try {
                for ((index, id) in targetIds.withIndex()) {
                    val result =
                        runCatching {
                            getRating(id, forceRefresh = forceRefresh, allowRateLimitWait = true)
                        }.getOrNull()
                    syncProcessed.incrementAndGet()
                    if (result != null) {
                        syncUpdated.incrementAndGet()
                    }
                    if (index < targetIds.lastIndex) {
                        delay(LIBRARY_SYNC_DELAY_MS)
                    }
                }
            } finally {
                syncRunning.set(false)
            }
        }

        return getLibraryRatingSyncStatus()
    }

    private fun isCachedRatingStaleForBoundTrackers(
        cachedRating: MangaRatingType?,
        boundRemoteIds: Map<Int, Long>,
    ): Boolean {
        val cachedProvider = cachedRating?.provider
        val alId = boundRemoteIds[TrackerManager.ANILIST]
        if (alId != null && cachedProvider != "AniList") {
            val (alHit, alCached) = getCachedIfFresh("al:$alId")
            if (!alHit || alCached?.rating != null || alCached?.degradedByTransientFailure == true) {
                return true
            }
        }
        val malId = boundRemoteIds[TrackerManager.MYANIMELIST]
        if (malId != null && alId == null && cachedProvider != "MyAnimeList") {
            val (malHit, malCached) = getCachedIfFresh("mal:$malId")
            if (!malHit || malCached?.rating != null || malCached?.degradedByTransientFailure == true) {
                return true
            }
        }
        val muId = boundRemoteIds[TrackerManager.MANGA_UPDATES]
        if (muId != null && cachedRating == null) {
            val (muHit, muCached) = getCachedIfFresh("mu:$muId")
            if (!muHit || muCached?.rating != null || muCached?.degradedByTransientFailure == true) {
                return true
            }
        }
        return false
    }

    private data class MangaLookupContext(
        val title: String,
        val author: String?,
        val artist: String?,
        val boundRemoteIds: Map<Int, Long>,
    )

    suspend fun getRating(
        mangaId: Int,
        forceRefresh: Boolean = false,
        allowRateLimitWait: Boolean = false,
    ): MangaRatingType? {
        val lookup =
            transaction {
                val mangaRow =
                    MangaTable
                        .select(MangaTable.title, MangaTable.author, MangaTable.artist)
                        .where { MangaTable.id eq mangaId }
                        .firstOrNull()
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

                MangaLookupContext(
                    title = mangaRow[MangaTable.title],
                    author = mangaRow[MangaTable.author],
                    artist = mangaRow[MangaTable.artist],
                    boundRemoteIds = boundRemoteIds,
                )
            } ?: return null

        if (!forceRefresh) {
            val (dbHit, dbRating) = readFreshDbCache(mangaId)
            if (dbHit && !isCachedRatingStaleForBoundTrackers(dbRating, lookup.boundRemoteIds)) {
                return dbRating
            }
        }

        val boundRemoteIds = lookup.boundRemoteIds
        var hadTransientFailure = false

        var resolvedRating: MangaRatingType? = null
        boundRemoteIds[TrackerManager.ANILIST]?.let { remoteId ->
            val res = fetchAniListById(remoteId, forceRefresh, allowRateLimitWait)
            if (res.rating != null) {
                resolvedRating = res.rating
            } else if (res.degradedByTransientFailure) {
                hadTransientFailure = true
            }
        }
        if (resolvedRating == null) {
            boundRemoteIds[TrackerManager.MYANIMELIST]?.let { remoteId ->
                val res = fetchJikanById(remoteId, forceRefresh, allowRateLimitWait)
                if (res.rating != null) {
                    resolvedRating = res.rating
                } else if (res.degradedByTransientFailure) {
                    hadTransientFailure = true
                }
            }
        }
        if (resolvedRating == null) {
            boundRemoteIds[TrackerManager.MANGA_UPDATES]?.let { remoteId ->
                val res = fetchMangaUpdatesById(remoteId, forceRefresh, allowRateLimitWait)
                if (res.rating != null) {
                    resolvedRating = res.rating
                } else if (res.degradedByTransientFailure) {
                    hadTransientFailure = true
                }
            }
        }

        val finalResult =
            if (resolvedRating != null) {
                ResolvedRatingResult(resolvedRating, degradedByTransientFailure = hadTransientFailure)
            } else {
                val cleanedTitle = cleanSearchTitle(lookup.title, lookup.author, lookup.artist)
                val fallbackTitle = stripFallbackTrailingBrackets(cleanedTitle)
                val normalized = normalizeTitleForCompare(fallbackTitle ?: cleanedTitle)
                if (normalized.length < 2) {
                    ResolvedRatingResult(null, degradedByTransientFailure = hadTransientFailure)
                } else {
                    val titleKey = "title:$normalized"
                    val titleResult =
                        loadCachedOrCoalesced(titleKey, forceRefresh) {
                            resolveTitleCascade(
                                aniListLookup = { searchAniListByTitle(cleanedTitle, fallbackTitle, allowRateLimitWait) },
                                jikanLookup = { searchJikanByTitle(cleanedTitle, fallbackTitle, allowRateLimitWait) },
                                mangaUpdatesLookup = { searchMangaUpdatesByTitle(cleanedTitle, fallbackTitle, allowRateLimitWait) },
                            )
                        }
                    ResolvedRatingResult(
                        rating = titleResult.rating,
                        degradedByTransientFailure = hadTransientFailure || titleResult.degradedByTransientFailure,
                    )
                }
            }

        runCatching {
            persistRating(
                mangaId = mangaId,
                rating = finalResult.rating,
                degradedByTransientFailure = finalResult.degradedByTransientFailure,
            )
        }.onFailure { e ->
            logger.debug(e) { "Failed to persist manga rating for manga $mangaId" }
        }
        return finalResult.rating
    }
}
