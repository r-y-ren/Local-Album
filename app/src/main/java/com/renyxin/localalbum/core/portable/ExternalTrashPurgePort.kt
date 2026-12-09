package com.renyxin.localalbum.core.portable

/**
 * M5A → M5B port for purging trashed `ext://` media items through the portable sync engine.
 *
 * Defaults to fail-closed when unwired so `AlbumRepository.permanentlyDelete` / `clearTrash`
 * never purge Room rows for external media without physical/delta confirmation.
 */
interface ExternalTrashPurgePort {
    sealed interface PurgeOutcome {
        data class Completed(
            val purgedPaths: List<String>,
            val failedPaths: List<String> = emptyList(),
        ) : PurgeOutcome

        data class ReadOnlyDenied(val deniedPaths: List<String>) : PurgeOutcome
    }

    suspend fun purgeExternalTrashItems(extPaths: List<String>): PurgeOutcome
}

object FailClosedExternalTrashPurgePort : ExternalTrashPurgePort {
    override suspend fun purgeExternalTrashItems(extPaths: List<String>): ExternalTrashPurgePort.PurgeOutcome =
        ExternalTrashPurgePort.PurgeOutcome.Completed(
            purgedPaths = emptyList(),
            failedPaths = extPaths,
        )
}
