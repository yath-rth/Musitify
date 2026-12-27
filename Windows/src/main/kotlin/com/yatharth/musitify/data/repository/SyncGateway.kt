package com.yatharth.musitify.data.repository

/**
 * What the sync layer needs from Android's `network.ActionController` (push the outbox / pull and
 * apply remote actions). Driven by `network.SyncManager`.
 *
 * Bound to `network.ActionController` by `network.syncModule`, which is loaded after
 * `repositoryModule` and overrides the [NoOpSyncGateway] default.
 *
 * Desktop: both calls return a count (Android returns Unit) and throw on failure, so the UI can
 * report the outcome.
 */
interface SyncGateway {
    /**
     * Pushes the outbox; returns how many actions the server accepted. [onProgress] gets
     * (pushed, total) after each accepted batch.
     */
    suspend fun pushActions(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int

    /**
     * Pulls and applies remote actions; returns how many new (non-echo) actions were received.
     * [onApplyProgress] gets (applied, total) while the new actions are applied.
     */
    suspend fun pullActions(onApplyProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int

    /**
     * Downloads the server's library snapshot and merges it into the local action log as
     * already-synced actions (never pushed); applies the new ones. Returns how many were new.
     * [onProgress] gets (applied, total). Default: nothing to merge.
     */
    suspend fun mergeSnapshot(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int = 0

    /** Pushes only new likes and playlists (see SyncManager). Default: nothing. */
    suspend fun pushCreates(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int = 0

    /** Forgets the outbox and the pull cursor: they belong to the previous account. */
    suspend fun resetForAccount() {}

    /** Queues actions for the local library the account lacks; returns how many. */
    suspend fun recordLocalLibraryMissing(): Int = 0
}

/** Default until sync is wired: does nothing. */
object NoOpSyncGateway : SyncGateway {
    override suspend fun pushActions(onProgress: (done: Int, total: Int) -> Unit) = 0
    override suspend fun pullActions(onApplyProgress: (done: Int, total: Int) -> Unit) = 0
}
