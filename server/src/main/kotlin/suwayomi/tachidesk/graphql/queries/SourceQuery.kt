/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

package suwayomi.tachidesk.graphql.queries

import com.expediagroup.graphql.generator.annotations.GraphQLDeprecated
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import com.expediagroup.graphql.server.extensions.getValueFromDataLoader
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.source.online.HttpSource
import graphql.schema.DataFetchingEnvironment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.internal.http2.StreamResetException
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import suwayomi.tachidesk.global.impl.KcefCloudflareSolver
import suwayomi.tachidesk.global.impl.WebView
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.queries.filter.BooleanFilter
import suwayomi.tachidesk.graphql.queries.filter.ContentWarningFilter
import suwayomi.tachidesk.graphql.queries.filter.Filter
import suwayomi.tachidesk.graphql.queries.filter.HasGetOp
import suwayomi.tachidesk.graphql.queries.filter.LongFilter
import suwayomi.tachidesk.graphql.queries.filter.OpAnd
import suwayomi.tachidesk.graphql.queries.filter.StringFilter
import suwayomi.tachidesk.graphql.queries.filter.andFilterWithCompareEntity
import suwayomi.tachidesk.graphql.queries.filter.andFilterWithCompareEnum
import suwayomi.tachidesk.graphql.queries.filter.andFilterWithCompareString
import suwayomi.tachidesk.graphql.queries.filter.applyOps
import suwayomi.tachidesk.graphql.server.primitives.Cursor
import suwayomi.tachidesk.graphql.server.primitives.Order
import suwayomi.tachidesk.graphql.server.primitives.OrderBy
import suwayomi.tachidesk.graphql.server.primitives.PageInfo
import suwayomi.tachidesk.graphql.server.primitives.PaginationNeeds
import suwayomi.tachidesk.graphql.server.primitives.QueryResults
import suwayomi.tachidesk.graphql.server.primitives.applyBeforeAfter
import suwayomi.tachidesk.graphql.server.primitives.applySortAndGetPaginationInfo
import suwayomi.tachidesk.graphql.server.primitives.greaterNotUnique
import suwayomi.tachidesk.graphql.server.primitives.lessNotUnique
import suwayomi.tachidesk.graphql.types.SourceNodeList
import suwayomi.tachidesk.graphql.types.SourceType
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.model.dataclass.ContentWarning
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.user.UserPermission
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

enum class SourceCloudflareStatus {
    OK,
    CLOUDFLARE_REQUIRED,
    ERROR,
    UNSUPPORTED,
}

data class SourceCloudflareCheckType(
    val sourceId: Long,
    val url: String?,
    val status: SourceCloudflareStatus,
    val httpCode: Int? = null,
    val hasClearanceCookie: Boolean = false,
    val message: String? = null,
)

class SourceQuery {
    internal companion object {
        private const val PROBE_CONNECT_TIMEOUT_MS = 8_000L
        private const val PROBE_READ_TIMEOUT_MS = 10_000L
        private const val PROBE_CALL_TIMEOUT_MS = 12_000L
        private const val PROBE_MAX_ATTEMPTS = 4
        private const val PROBE_RETRY_BUDGET_MS = 25_000L
        private val PROBE_RETRY_DELAYS_MS = longArrayOf(350L, 800L, 1_500L)

        internal fun isTransientProbeException(throwable: Throwable): Boolean {
            var current: Throwable? = throwable
            var sawTransient = false
            var depth = 0
            while (current != null && depth < 8) {
                when (current) {
                    is SSLPeerUnverifiedException,
                    is CertificateException,
                    is CertPathValidatorException,
                    is UnknownHostException,
                    -> return false

                    is SocketException,
                    is SocketTimeoutException,
                    is InterruptedIOException,
                    is EOFException,
                    is ConnectException,
                    is ProtocolException,
                    is StreamResetException,
                    is SSLException,
                    -> sawTransient = true
                }
                current = current.cause
                depth += 1
            }
            if (sawTransient) return true
            if (throwable !is IOException) return false
            val msg = throwable.message?.lowercase().orEmpty()
            return msg.contains("connection reset") ||
                msg.contains("timeout") ||
                msg.contains("timed out") ||
                msg.contains("unexpected end of stream") ||
                msg.contains("broken pipe") ||
                msg.contains("reset by peer")
        }
    }

    private suspend fun <T> executeProbeWithRetry(
        baseClient: OkHttpClient,
        request: Request,
        maxAttempts: Int = PROBE_MAX_ATTEMPTS,
        retryBudgetMs: Long = PROBE_RETRY_BUDGET_MS,
        retryDelaysMs: LongArray = PROBE_RETRY_DELAYS_MS,
        block: (Response) -> T,
    ): T {
        val startedAt = System.currentTimeMillis()
        var attempt = 1
        while (true) {
            var retryPool: ConnectionPool? = null
            val attemptClient =
                if (attempt == 1) {
                    baseClient
                } else {
                    ConnectionPool(0, 1, TimeUnit.MILLISECONDS).let { pool ->
                        retryPool = pool
                        baseClient
                            .newBuilder()
                            .connectionPool(pool)
                            .apply {
                                if (attempt >= 3) {
                                    protocols(listOf(Protocol.HTTP_1_1))
                                }
                            }.build()
                    }
                }
            try {
                return attemptClient.newCall(request).execute().use(block)
            } catch (e: IOException) {
                val delayMs = retryDelaysMs.getOrElse(attempt - 1) { retryDelaysMs.last() }
                val elapsedMs = System.currentTimeMillis() - startedAt
                if (attempt >= maxAttempts || !isTransientProbeException(e) || elapsedMs + delayMs >= retryBudgetMs) {
                    throw e
                }
                delay(delayMs)
                attempt += 1
            } finally {
                retryPool?.evictAll()
            }
        }
    }

    private fun classifyProbeResponse(
        sourceId: Long,
        targetUrl: String,
        response: Response,
        hasClearance: Boolean,
    ): SourceCloudflareCheckType =
        when {
            CloudflareInterceptor.isCloudflareChallenge(
                response.code,
                response.header("Server"),
                response.header("cf-mitigated"),
            ) -> {
                SourceCloudflareCheckType(
                    sourceId = sourceId,
                    url = targetUrl,
                    status = SourceCloudflareStatus.CLOUDFLARE_REQUIRED,
                    httpCode = response.code,
                    hasClearanceCookie = hasClearance,
                    message = "Cloudflare verification required (HTTP ${response.code})",
                )
            }

            response.isSuccessful -> {
                SourceCloudflareCheckType(
                    sourceId = sourceId,
                    url = targetUrl,
                    status = SourceCloudflareStatus.OK,
                    httpCode = response.code,
                    hasClearanceCookie = hasClearance,
                )
            }

            else -> {
                SourceCloudflareCheckType(
                    sourceId = sourceId,
                    url = targetUrl,
                    status = SourceCloudflareStatus.ERROR,
                    httpCode = response.code,
                    hasClearanceCookie = hasClearance,
                    message = "HTTP ${response.code} ${response.message}".trim(),
                )
            }
        }

    @RequireAuth
    fun checkSourceCloudflareStatus(sourceId: Long): CompletableFuture<SourceCloudflareCheckType> =
        future {
            withContext(Dispatchers.IO) {
                WebView.awaitPendingFlush()

                val source =
                    GetSource.getSourceOrNull(sourceId) as? HttpSource
                        ?: return@withContext SourceCloudflareCheckType(
                            sourceId = sourceId,
                            url = null,
                            status = SourceCloudflareStatus.UNSUPPORTED,
                            message = "Not an HTTP source",
                        )

                val targetUrl =
                    runCatching { source.getHomeUrl() }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: runCatching { source.baseUrl }.getOrNull()
                val httpUrl =
                    targetUrl?.toHttpUrlOrNull()
                        ?: return@withContext SourceCloudflareCheckType(
                            sourceId = sourceId,
                            url = targetUrl,
                            status = SourceCloudflareStatus.UNSUPPORTED,
                            message = "Invalid source URL",
                        )

                val network = Injekt.get<NetworkHelper>()
                val hasClearanceBefore =
                    network.cookieStore.get(httpUrl).any { it.name in CloudflareInterceptor.COOKIE_NAMES }

                val probeClient =
                    source.client
                        .newBuilder()
                        .apply {
                            interceptors().removeAll { it is CloudflareInterceptor }
                        }.connectTimeout(PROBE_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .readTimeout(PROBE_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .callTimeout(PROBE_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        .build()

                val request =
                    Request
                        .Builder()
                        .url(httpUrl)
                        .headers(source.headers)
                        .get()
                        .build()

                try {
                    val syncedUa =
                        network.clearanceAgents.find(httpUrl.host)
                            ?: network.defaultUserAgentProvider()
                    val firstResult =
                        executeProbeWithRetry(probeClient, request) { response ->
                            val hasClearanceAfter =
                                (network.cookieStore.get(response.request.url) + network.cookieStore.get(httpUrl))
                                    .any { it.name in CloudflareInterceptor.COOKIE_NAMES }
                            val sentUa = response.request.header("User-Agent")
                            val shouldRetryWithSyncedUa =
                                (
                                    CloudflareInterceptor.isCloudflareChallenge(
                                        response.code,
                                        response.header("Server"),
                                        response.header("cf-mitigated"),
                                    ) ||
                                        response.code == 403
                                ) &&
                                    hasClearanceAfter &&
                                    syncedUa.isNotBlank() &&
                                    sentUa != syncedUa
                            if (shouldRetryWithSyncedUa) {
                                null
                            } else {
                                classifyProbeResponse(sourceId, targetUrl, response, hasClearanceAfter)
                            }
                        }

                    val probeResult =
                        firstResult
                            ?: executeProbeWithRetry(
                                probeClient,
                                request.newBuilder().header("User-Agent", syncedUa).build(),
                            ) { retryResponse ->
                                val hasClearanceAfter =
                                    (network.cookieStore.get(retryResponse.request.url) + network.cookieStore.get(httpUrl))
                                        .any { it.name in CloudflareInterceptor.COOKIE_NAMES }
                                classifyProbeResponse(sourceId, targetUrl, retryResponse, hasClearanceAfter)
                            }

                    if (probeResult.status == SourceCloudflareStatus.CLOUDFLARE_REQUIRED &&
                        KcefCloudflareSolver.isAvailable() &&
                        !WebView.isInteractiveSessionActive()
                    ) {
                        val solveResult = KcefCloudflareSolver.solveForRequest(httpUrl)
                        if (solveResult is KcefCloudflareSolver.SolveResult.Success) {
                            return@withContext executeProbeWithRetry(
                                probeClient,
                                request.newBuilder().header("User-Agent", solveResult.userAgent).build(),
                            ) { postSolveResponse ->
                                val hasClearanceAfter =
                                    (network.cookieStore.get(postSolveResponse.request.url) + network.cookieStore.get(httpUrl))
                                        .any { it.name in CloudflareInterceptor.COOKIE_NAMES }
                                val classified =
                                    classifyProbeResponse(sourceId, targetUrl, postSolveResponse, hasClearanceAfter)
                                if (classified.status == SourceCloudflareStatus.OK) {
                                    classified.copy(message = "Auto-cleared in background")
                                } else {
                                    classified
                                }
                            }
                        }
                    }

                    probeResult
                } catch (e: Exception) {
                    SourceCloudflareCheckType(
                        sourceId = sourceId,
                        url = targetUrl,
                        status = SourceCloudflareStatus.ERROR,
                        hasClearanceCookie = hasClearanceBefore,
                        message = e.message ?: e::class.simpleName,
                    )
                }
            }
        }
    @RequireAuth
    fun source(
        dataFetchingEnvironment: DataFetchingEnvironment,
        id: Long,
        @GraphQLIgnore
        permissions: List<UserPermission>,
    ): CompletableFuture<SourceType> =
        dataFetchingEnvironment.getValueFromDataLoader<Long, SourceType>("SourceDataLoader", id).thenApply { source ->
            // if (source != null && source.contentWarning >= ContentWarning.MIXED && !permissions.hasPermission(UserPermission.ACCESS_NSFW)) {
            //     throw ForbiddenException()
            // }
            source
        }

    enum class SourceOrderBy(
        override val column: Column<*>,
    ) : OrderBy<SourceType> {
        ID(SourceTable.id),
        NAME(SourceTable.name),
        LANG(SourceTable.lang),
        ;

        override fun greater(cursor: Cursor): Op<Boolean> =
            when (this) {
                ID -> SourceTable.id greater cursor.value.toLong()
                NAME -> greaterNotUnique(SourceTable.name, SourceTable.id, cursor, String::toString)
                LANG -> greaterNotUnique(SourceTable.lang, SourceTable.id, cursor, String::toString)
            }

        override fun less(cursor: Cursor): Op<Boolean> =
            when (this) {
                ID -> SourceTable.id less cursor.value.toLong()
                NAME -> lessNotUnique(SourceTable.name, SourceTable.id, cursor, String::toString)
                LANG -> lessNotUnique(SourceTable.lang, SourceTable.id, cursor, String::toString)
            }

        override fun asCursor(type: SourceType): Cursor {
            val value =
                when (this) {
                    ID -> type.id.toString()
                    NAME -> type.id.toString() + "-" + type.name
                    LANG -> type.id.toString() + "-" + type.lang
                }
            return Cursor(value)
        }
    }

    data class SourceOrder(
        override val by: SourceOrderBy,
        override val byType: SortOrder? = null,
    ) : Order<SourceOrderBy>

    data class SourceCondition(
        val id: Long? = null,
        val name: String? = null,
        val lang: String? = null,
        @GraphQLDeprecated("replace with contentWarning == ContentRating.MIXED", ReplaceWith("contentWarning"))
        val isNsfw: Boolean? = null,
        val contentWarning: ContentWarning? = null,
    ) : HasGetOp<Any?> {
        override fun getOp(value: Any?): Op<Boolean>? {
            val opAnd = OpAnd()
            opAnd.eq(id, SourceTable.id)
            opAnd.eq(name, SourceTable.name)
            opAnd.eq(lang, SourceTable.lang)
            opAnd.andWhere(isNsfw) {
                if (it) {
                    SourceTable.contentWarning greaterEq ContentWarning.MIXED.ordinal
                } else {
                    SourceTable.contentWarning less ContentWarning.MIXED.ordinal
                }
            }
            opAnd.andWhere(contentWarning) { SourceTable.contentWarning eq it.ordinal }

            return opAnd.op
        }
    }

    data class SourceFilter(
        val id: LongFilter? = null,
        val name: StringFilter? = null,
        val lang: StringFilter? = null,
        @GraphQLDeprecated("replace with contentWarning", ReplaceWith("contentWarning"))
        val isNsfw: BooleanFilter? = null,
        val contentWarning: ContentWarningFilter? = null,
        override val and: List<SourceFilter>? = null,
        override val or: List<SourceFilter>? = null,
        override val not: SourceFilter? = null,
    ) : Filter<SourceFilter, Any?> {
        override fun getOpList(value: Any?): List<Op<Boolean>> =
            listOfNotNull(
                andFilterWithCompareEntity(SourceTable.id, id),
                andFilterWithCompareString(SourceTable.name, name),
                andFilterWithCompareString(SourceTable.lang, lang),
                andFilterWithCompareEnum(SourceTable.contentWarning, contentWarning),
            )
    }

    @RequireAuth
    fun sources(
        @GraphQLIgnore
        permissions: List<UserPermission>,
        dataFetchingEnvironment: DataFetchingEnvironment,
        condition: SourceCondition? = null,
        filter: SourceFilter? = null,
        @GraphQLDeprecated(
            "Replaced with order",
            replaceWith = ReplaceWith("order"),
        )
        orderBy: SourceOrderBy? = null,
        @GraphQLDeprecated(
            "Replaced with order",
            replaceWith = ReplaceWith("order"),
        )
        orderByType: SortOrder? = null,
        order: List<SourceOrder>? = null,
        before: Cursor? = null,
        after: Cursor? = null,
        first: Int? = null,
        last: Int? = null,
        offset: Int? = null,
    ): CompletableFuture<SourceNodeList> =
        future {
            val (queryResults, resultsAsType) =
                suspendTransaction {
                    val res = SourceTable.selectAll()

                    res.applyOps(null, condition, filter)

                    // hide NSFW sources from users without the NSFW permission
                    // if (!permissions.hasPermission(UserPermission.ACCESS_NSFW)) {
                    //     res.andWhere { SourceTable.contentWarning less ContentWarning.MIXED.ordinal }
                    // }

                    val baseSort = listOf(SourceOrder(SourceOrderBy.ID, SortOrder.ASC))
                    val deprecatedSort = listOfNotNull(orderBy?.let { SourceOrder(orderBy, orderByType) })
                    val actualSort = (order.orEmpty() + deprecatedSort + baseSort)

                    val (total, firstResult, lastResult) =
                        res.applySortAndGetPaginationInfo(
                            actualSort,
                            before,
                            last,
                            SourceTable.id,
                            PaginationNeeds.of(dataFetchingEnvironment),
                        )

                    res.applyBeforeAfter(
                        before = before,
                        after = after,
                        orderBy = order?.firstOrNull()?.by ?: SourceOrderBy.ID,
                        orderByType = order?.firstOrNull()?.byType,
                    )

                    if (first != null) {
                        res.limit(first).offset(offset?.toLong() ?: 0)
                    } else if (last != null) {
                        res.limit(last)
                    }

                    QueryResults(total, firstResult, lastResult, res.toList()).let {
                        it to it.results.mapNotNull { SourceType(it) }
                    }
                }

            val getAsCursor: (SourceType) -> Cursor = (order?.firstOrNull()?.by ?: SourceOrderBy.ID)::asCursor

            SourceNodeList(
                resultsAsType,
                if (resultsAsType.isEmpty()) {
                    emptyList()
                } else {
                    listOfNotNull(
                        resultsAsType.firstOrNull()?.let {
                            SourceNodeList.SourceEdge(
                                getAsCursor(it),
                                it,
                            )
                        },
                        resultsAsType.lastOrNull()?.let {
                            SourceNodeList.SourceEdge(
                                getAsCursor(it),
                                it,
                            )
                        },
                    )
                },
                pageInfo =
                    PageInfo(
                        hasNextPage = queryResults.lastKey != resultsAsType.lastOrNull()?.id,
                        hasPreviousPage = queryResults.firstKey != resultsAsType.firstOrNull()?.id,
                        startCursor = resultsAsType.firstOrNull()?.let { getAsCursor(it) },
                        endCursor = resultsAsType.lastOrNull()?.let { getAsCursor(it) },
                    ),
                totalCount = queryResults.total.toInt(),
            )
        }
}
