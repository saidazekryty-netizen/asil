package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ChannelEntity::class,
        VideoEntity::class,
        SeenVideoEntity::class,
        UploadReportEntity::class,
        BreakoutAlertEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun channelDao(): ChannelDao
    abstract fun videoDao(): VideoDao
    abstract fun seenVideoDao(): SeenVideoDao
    abstract fun uploadReportDao(): UploadReportDao
    abstract fun breakoutAlertDao(): BreakoutAlertDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `breakout_alerts` (
                        `videoId` TEXT NOT NULL,
                        `channelId` TEXT NOT NULL,
                        `channelName` TEXT NOT NULL,
                        `channelSubs` INTEGER,
                        `channelCountry` TEXT,
                        `title` TEXT NOT NULL,
                        `thumbnailUrl` TEXT NOT NULL,
                        `publishedAt` INTEGER NOT NULL,
                        `alertedAt` INTEGER NOT NULL,
                        `views` INTEGER NOT NULL,
                        `viewsPerHour` REAL NOT NULL,
                        PRIMARY KEY(`videoId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_breakout_alerts_alertedAt` ON `breakout_alerts` (`alertedAt`)"
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `breakout_alerts` ADD COLUMN `tiktokProbability` INTEGER")
                db.execSQL("ALTER TABLE `breakout_alerts` ADD COLUMN `tiktokMatchUrl` TEXT")
                db.execSQL("ALTER TABLE `breakout_alerts` ADD COLUMN `tiktokMatchTitle` TEXT")
                db.execSQL("ALTER TABLE `breakout_alerts` ADD COLUMN `tiktokReason` TEXT")
                db.execSQL("ALTER TABLE `breakout_alerts` ADD COLUMN `tiktokCheckedAt` INTEGER")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `channels` ADD COLUMN `tier` INTEGER NOT NULL DEFAULT 3")
                db.execSQL("ALTER TABLE `channels` ADD COLUMN `etag` TEXT")
                db.execSQL("ALTER TABLE `channels` ADD COLUMN `lastModified` TEXT")
                db.execSQL("ALTER TABLE `channels` ADD COLUMN `uploadsLast30Days` INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_channels_isPaused_tier_nextCheckAt` ON `channels` (`isPaused`, `tier`, `nextCheckAt`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_videos_videoId` ON `videos` (`videoId`)"
                )
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "yt_monitor.db"
                )
                    .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                    .addCallback(object : Callback() {
                        override fun onOpen(db: SupportSQLiteDatabase) {
                            super.onOpen(db)
                            db.execSQL("PRAGMA synchronous = NORMAL")
                            db.execSQL("PRAGMA cache_size = -16000")
                            db.execSQL("PRAGMA temp_store = MEMORY")
                        }
                    })
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
