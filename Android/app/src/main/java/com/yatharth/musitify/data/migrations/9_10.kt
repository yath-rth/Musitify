package com.yatharth.musitify.data.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Removes duplicate song/playlist relations and makes (songId, playListId) unique.
 *
 * Re-downloading a playlist used to append every song again, so a playlist could hold the
 * same song many times. For each (songId, playListId) pair the row with the lowest id is
 * kept: it is the original add, so its position and addedOn are the real ones.
 *
 * Nothing is thrown away: every duplicate row is first copied, unchanged, into
 * `SongToPlaylist_duplicates_backup` (with the time it was moved). That table has no
 * foreign keys, so deleting a song or playlist never cascades into it, and Room ignores it
 * because it is not an entity. To restore a row, copy it back from there.
 */
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `SongToPlaylist_duplicates_backup` (
                `id` INTEGER NOT NULL,
                `songId` INTEGER NOT NULL,
                `playListId` INTEGER NOT NULL,
                `position` INTEGER NOT NULL,
                `addedOn` INTEGER NOT NULL,
                `song_uuid` TEXT,
                `playlist_uuid` TEXT,
                `keptId` INTEGER NOT NULL,
                `movedAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent()
        )

        // Copy every duplicate (any row that is not the lowest id of its pair), noting which
        // row was kept in its place.
        db.execSQL(
            """
            INSERT OR IGNORE INTO `SongToPlaylist_duplicates_backup`
                (`id`, `songId`, `playListId`, `position`, `addedOn`,
                 `song_uuid`, `playlist_uuid`, `keptId`, `movedAt`)
            SELECT sp.`id`, sp.`songId`, sp.`playListId`, sp.`position`, sp.`addedOn`,
                   sp.`song_uuid`, sp.`playlist_uuid`, k.`keptId`,
                   CAST(strftime('%s', 'now') AS INTEGER) * 1000
            FROM `SongToPlaylist` sp
            INNER JOIN (
                SELECT `songId`, `playListId`, MIN(`id`) AS `keptId`
                FROM `SongToPlaylist`
                GROUP BY `songId`, `playListId`
            ) k ON k.`songId` = sp.`songId` AND k.`playListId` = sp.`playListId`
            WHERE sp.`id` <> k.`keptId`
            """.trimIndent()
        )

        // Delete only rows that are safely in the backup table.
        db.execSQL(
            """
            DELETE FROM `SongToPlaylist`
            WHERE `id` IN (SELECT `id` FROM `SongToPlaylist_duplicates_backup`)
              AND `id` NOT IN (
                  SELECT MIN(`id`) FROM `SongToPlaylist` GROUP BY `songId`, `playListId`
              )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE UNIQUE INDEX IF NOT EXISTS `index_SongToPlaylist_songId_playListId`
            ON `SongToPlaylist` (`songId`, `playListId`)
            """.trimIndent()
        )
    }
}
