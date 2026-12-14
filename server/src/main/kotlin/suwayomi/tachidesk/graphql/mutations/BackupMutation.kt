@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

import com.expediagroup.graphql.generator.annotations.GraphQLDeprecated
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import eu.kanade.tachiyomi.source.local.LocalSource
import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.http.UploadedFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.server.TemporaryFileStorage
import suwayomi.tachidesk.graphql.types.BackupRestoreStatus
import suwayomi.tachidesk.graphql.types.ExtensionType
import suwayomi.tachidesk.graphql.types.PartialBackupFlags
import suwayomi.tachidesk.graphql.types.toStatus
import suwayomi.tachidesk.manga.impl.backup.BackupFlags
import suwayomi.tachidesk.manga.impl.backup.proto.ProtoBackupExport
import suwayomi.tachidesk.manga.impl.backup.proto.ProtoBackupImport
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.extension.Extension
import suwayomi.tachidesk.manga.impl.extension.ExtensionStoreService
import suwayomi.tachidesk.manga.impl.extension.ExtensionsList
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.user.ForbiddenException
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.hasPermission
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

class BackupMutation {
    data class RestoreBackupInput(
        val clientMutationId: String? = null,
        val backup: UploadedFile,
        val flags: PartialBackupFlags? = null,
    )

    data class RestoreBackupPayload(
        val clientMutationId: String?,
        val id: String,
        val status: BackupRestoreStatus?,
    )

    @RequireAuth
    fun restoreBackup(
        @GraphQLIgnore
        userId: Int,
        input: RestoreBackupInput,
    ): CompletableFuture<RestoreBackupPayload> {
        val (clientMutationId, backup, flags) = input

        return future {
            val restoreId =
                ProtoBackupImport.restore(
                    userId,
                    backup.content(),
                    BackupFlags.fromPartial(flags),
                )

            withTimeout(10.seconds) {
                ProtoBackupImport.notifyFlow
                    .onSubscription {
                        val state = ProtoBackupImport.getRestoreState(restoreId)
                        if (state != null && state != ProtoBackupImport.BackupRestoreState.Idle) {
                            emit(Unit)
                        }
                    }.first {
                        ProtoBackupImport.getRestoreState(restoreId) != null
                    }
            }

            RestoreBackupPayload(clientMutationId, restoreId, ProtoBackupImport.getRestoreState(restoreId)?.toStatus())
        }
    }

    data class CreateBackupInput(
        val clientMutationId: String? = null,
        val flags: PartialBackupFlags? = null,
        @GraphQLDeprecated("Will get removed", replaceWith = ReplaceWith("flags"))
        val includeChapters: Boolean? = null,
        @GraphQLDeprecated("Will get removed", replaceWith = ReplaceWith("flags"))
        val includeCategories: Boolean? = null,
        @GraphQLDeprecated("Will get removed", replaceWith = ReplaceWith("flags"))
        val includeTracking: Boolean? = null,
        @GraphQLDeprecated("Will get removed", replaceWith = ReplaceWith("flags"))
        val includeHistory: Boolean? = null,
        @GraphQLDeprecated("Will get removed", replaceWith = ReplaceWith("flags"))
        val includeClientData: Boolean? = null,
        @GraphQLDeprecated("Will get removed", replaceWith = ReplaceWith("flags"))
        val includeServerSettings: Boolean? = null,
    )

    data class CreateBackupPayload(
        val clientMutationId: String?,
        val url: String,
    )

    @RequireAuth
    fun createBackup(
        @GraphQLIgnore
        userId: Int,
        @GraphQLIgnore
        permissions: List<UserPermission>,
        input: CreateBackupInput? = null,
    ): CreateBackupPayload {
        val filename = Backup.getFilename()

        val backupFlags =
            if (input?.flags != null) {
                BackupFlags.fromPartial(input.flags)
            } else {
                BackupFlags(
                    includeManga = BackupFlags.DEFAULT.includeManga,
                    includeCategories = input?.includeCategories ?: BackupFlags.DEFAULT.includeCategories,
                    includeChapters = input?.includeChapters ?: BackupFlags.DEFAULT.includeChapters,
                    includeTracking = input?.includeTracking ?: BackupFlags.DEFAULT.includeTracking,
                    includeHistory = input?.includeHistory ?: BackupFlags.DEFAULT.includeHistory,
                    includeClientData = input?.includeClientData ?: BackupFlags.DEFAULT.includeClientData,
                    includeServerSettings = input?.includeServerSettings ?: BackupFlags.DEFAULT.includeServerSettings,
                    includeUserSettings = BackupFlags.DEFAULT.includeUserSettings,
                )
            }

        // users without the MANAGE_SETTINGS permission may not export the global server settings
        val effectiveFlags =
            if (permissions.hasPermission(UserPermission.MANAGE_SETTINGS)) {
                backupFlags
            } else {
                backupFlags.copy(includeServerSettings = false)
            }

        val backup = ProtoBackupExport.createBackup(userId, effectiveFlags)

        val token = TemporaryFileStorage.saveFile(filename, backup)

        return CreateBackupPayload(
            clientMutationId = input?.clientMutationId,
            url = "/api/graphql/files/backup/$token",
        )
    }

    data class MissingLibrarySource(
        val id: Long,
        val name: String,
    )

    data class InstallMissingExtensionsFromLibraryInput(
        val clientMutationId: String? = null,
        val sourceIds: List<Long>? = null,
    )

    data class InstallMissingExtensionsFromLibraryPayload(
        val clientMutationId: String?,
        val requestedSources: List<MissingLibrarySource>,
        val unmatchedSources: List<MissingLibrarySource>,
        val installedExtensions: List<ExtensionType>,
        val matchedExtensionPkgNames: List<String>,
    )

    @RequireAuth
    fun installMissingExtensionsFromLibrary(
        @GraphQLIgnore
        userId: Int,
        @GraphQLIgnore
        permissions: List<UserPermission>,
        input: InstallMissingExtensionsFromLibraryInput? = null,
    ): CompletableFuture<InstallMissingExtensionsFromLibraryPayload> {
        if (!permissions.hasPermission(UserPermission.INSTALL_EXTENSIONS)) {
            throw ForbiddenException()
        }

        val clientMutationId = input?.clientMutationId
        val requestedSourceIds = input?.sourceIds?.takeIf { it.isNotEmpty() }?.distinct()

        return future {
            val missingSources =
                transaction {
                    val installedSourceIds =
                        SourceTable
                            .select(SourceTable.id)
                            .mapTo(HashSet()) { it[SourceTable.id].value }

                    val candidateIds =
                        requestedSourceIds
                            ?: MangaTable
                                .getWithUserData(userId)
                                .select(MangaTable.sourceReference)
                                .where { MangaUserTable.inLibrary eq true }
                                .withDistinct()
                                .map { it[MangaTable.sourceReference] }

                    candidateIds
                        .asSequence()
                        .distinct()
                        .filter { it !in installedSourceIds && it != LocalSource.ID }
                        .map { MissingLibrarySource(it, it.toString()) }
                        .toList()
                }

            if (missingSources.isEmpty()) {
                return@future InstallMissingExtensionsFromLibraryPayload(
                    clientMutationId = clientMutationId,
                    requestedSources = emptyList(),
                    unmatchedSources = emptyList(),
                    installedExtensions = emptyList(),
                    matchedExtensionPkgNames = emptyList(),
                )
            }

            ExtensionsList.fetchExtensions()

            val missingSourceIds = missingSources.mapTo(HashSet()) { it.id }
            val onlineExtensions =
                ExtensionStoreService.getAndRefresh().flatMap { store ->
                    runCatching { ExtensionStoreService.getExtensions(store) }
                        .onFailure { logger.warn(it) { "Failed to fetch extensions for store: ${store.indexUrl}" } }
                        .getOrDefault(emptyList())
                }

            val matchedByPkgName =
                onlineExtensions
                    .asSequence()
                    .filter { onlineExtension ->
                        onlineExtension.sources.any { source -> source.id in missingSourceIds }
                    }.groupBy { it.pkgName }
                    .mapValues { (_, extensionsForPkg) ->
                        extensionsForPkg.maxBy { it.versionCode }
                    }

            val matchedPkgNames = matchedByPkgName.keys.sorted()
            matchedPkgNames.forEach { pkgName ->
                runCatching {
                    Extension.installExtension(pkgName)
                }.onFailure {
                    logger.warn(it) { "Failed to install missing extension $pkgName from library" }
                }
            }

            val installedExtensions =
                if (matchedPkgNames.isEmpty()) {
                    emptyList()
                } else {
                    transaction {
                        ExtensionTable
                            .selectAll()
                            .where {
                                (ExtensionTable.pkgName inList matchedPkgNames) and
                                    (ExtensionTable.isInstalled eq true)
                            }.map { ExtensionType(it) }
                    }
                }

            val installedPkgNames = installedExtensions.mapTo(HashSet()) { it.pkgName }
            val matchedSourceIds =
                installedPkgNames
                    .asSequence()
                    .flatMap { pkgName -> matchedByPkgName[pkgName]?.sources.orEmpty().asSequence() }
                    .mapTo(HashSet()) { it.id }

            val unmatchedSources = missingSources.filterNot { it.id in matchedSourceIds }

            InstallMissingExtensionsFromLibraryPayload(
                clientMutationId = clientMutationId,
                requestedSources = missingSources,
                unmatchedSources = unmatchedSources,
                installedExtensions = installedExtensions,
                matchedExtensionPkgNames = matchedPkgNames,
            )
        }
    }
}
