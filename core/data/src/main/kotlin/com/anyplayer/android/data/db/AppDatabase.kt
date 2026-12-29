package com.anyplayer.android.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.anyplayer.android.data.db.dao.CustomPlaylistDao
import com.anyplayer.android.data.db.dao.CatalogCacheDao
import com.anyplayer.android.data.db.entity.AppCacheEntryEntity
import com.anyplayer.android.data.db.entity.CachedPlaylistEntity
import com.anyplayer.android.data.db.entity.CachedTrackEntity
import com.anyplayer.android.data.db.entity.CachedTrackOwnerEntity
import com.anyplayer.android.data.db.entity.ColumnPreferenceEntity
import com.anyplayer.android.data.db.entity.CustomPlaylistEntity
import com.anyplayer.android.data.db.entity.PlayOutboxEntity
import com.anyplayer.android.data.db.entity.PlaylistTrackEntity
import com.anyplayer.android.data.db.entity.ProviderPlaylistPreferenceEntity
import com.anyplayer.android.data.db.entity.QueueEntryEntity
import com.anyplayer.android.data.db.entity.QueueMetaEntity
import com.anyplayer.android.data.db.entity.UnionPlaylistSourceEntity
import com.anyplayer.android.data.db.entity.SongLinkEntity
import com.anyplayer.android.data.db.entity.PlaylistImportReceipt

@Database(
    entities = [
        CustomPlaylistEntity::class,
        PlaylistTrackEntity::class,
        UnionPlaylistSourceEntity::class,
        ColumnPreferenceEntity::class,
        AppCacheEntryEntity::class,
        ProviderPlaylistPreferenceEntity::class,
        QueueEntryEntity::class,
        QueueMetaEntity::class,
        CachedPlaylistEntity::class,
        CachedTrackEntity::class,
        CachedTrackOwnerEntity::class,
        PlayOutboxEntity::class,
        SongLinkEntity::class,
        PlaylistImportReceipt::class,
    ],
    version = 6,
    exportSchema = true,
)
@TypeConverters(RoomTypeConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun customPlaylistDao(): CustomPlaylistDao
    abstract fun unionCacheDao(): com.anyplayer.android.data.db.dao.UnionCacheDao
    abstract fun catalogCacheDao(): CatalogCacheDao
    abstract fun queueDao(): com.anyplayer.android.data.db.dao.QueueDao
    abstract fun playOutboxDao(): com.anyplayer.android.data.db.dao.PlayOutboxDao

    companion object {
        /** File name shared with the legacy app; existing installs upgrade in place. */
        const val NAME = "any_player.db"

        fun create(context: Context, name: String = NAME): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .build()

        /**
         * v1 → v2 (legacy, verbatim):
         *  1. Adds `isDistinct INTEGER NOT NULL DEFAULT 0` to `custom_playlists`.
         *  2. Creates the `provider_playlist_preferences` table keyed by (source, playlistId).
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `custom_playlists` ADD COLUMN `isDistinct` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `provider_playlist_preferences` (
                        `source` TEXT NOT NULL,
                        `playlistId` TEXT NOT NULL,
                        `isDistinct` INTEGER NOT NULL,
                        PRIMARY KEY(`source`, `playlistId`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `playlist_import_receipts` (`target` TEXT NOT NULL, `remote` TEXT NOT NULL, `local` TEXT NOT NULL, `pairs` INTEGER NOT NULL, `version` INTEGER, PRIMARY KEY(`target`))")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `playlist_song_links` (`playlistId` TEXT NOT NULL, `firstSource` TEXT NOT NULL, `firstTrackId` TEXT NOT NULL, `secondSource` TEXT NOT NULL, `secondTrackId` TEXT NOT NULL, PRIMARY KEY(`playlistId`, `firstSource`, `firstTrackId`), FOREIGN KEY(`playlistId`) REFERENCES `custom_playlists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_playlist_song_links_playlistId_secondSource_secondTrackId` ON `playlist_song_links` (`playlistId`, `secondSource`, `secondTrackId`)")
                db.execSQL("ALTER TABLE `queue_entries` ADD COLUMN `linkedToNext` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v3 → v4: only adds the listening-history outbox (`createSql` from schemas/…/4.json). */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `play_outbox` (`id` TEXT NOT NULL, `source` TEXT NOT NULL, " +
                        "`trackId` TEXT NOT NULL, `title` TEXT NOT NULL, `artist` TEXT NOT NULL, `album` TEXT, " +
                        "`durationMs` INTEGER, `imageUrl` TEXT, `startedAtMs` INTEGER NOT NULL, " +
                        "`endedAtMs` INTEGER NOT NULL, `utcOffsetMinutes` INTEGER NOT NULL, " +
                        "`listenedMs` INTEGER NOT NULL, `finished` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
            }
        }

        /**
         * v2 → v3: only adds tables (persisted queue + normalized provider caches). Legacy
         * tables, including `app_cache_entries` and `column_preferences`, are untouched.
         * Statements are the `createSql` Room exports in schemas/…/3.json.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `queue_entries` (`uid` INTEGER NOT NULL, `seq` INTEGER NOT NULL, " +
                        "`trackJson` TEXT NOT NULL, PRIMARY KEY(`uid`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `queue_meta` (`id` INTEGER NOT NULL, `orderUids` TEXT NOT NULL, " +
                        "`cursorUid` INTEGER, `contentVersion` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `cached_playlists` (`source` TEXT NOT NULL, `id` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, `owner` TEXT NOT NULL, `trackCount` INTEGER NOT NULL, " +
                        "`imageUrl` TEXT, `description` TEXT, `position` INTEGER NOT NULL, " +
                        "`updatedAtMs` INTEGER NOT NULL, PRIMARY KEY(`source`, `id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `cached_tracks` (`ownerKey` TEXT NOT NULL, `position` INTEGER NOT NULL, " +
                        "`trackJson` TEXT NOT NULL, PRIMARY KEY(`ownerKey`, `position`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `cached_track_owners` (`ownerKey` TEXT NOT NULL, " +
                        "`updatedAtMs` INTEGER NOT NULL, `trackCount` INTEGER NOT NULL, PRIMARY KEY(`ownerKey`))"
                )
            }
        }
    }
}
