package com.kayloh20.kyliemail.data.db

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.AutoMigrationSpec
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [FolderEntity::class, MessageEntity::class, PendingAction::class, FilingExampleEntity::class, TrainedFolder::class, DraftEntity::class, AttachmentEntity::class, DraftAttachmentEntity::class, MessageSearchEntity::class],
    version = 11,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7, spec = MailDatabase.ReloadBodies::class),
        AutoMigration(from = 7, to = 8, spec = MailDatabase.BuildSearchIndex::class),
        AutoMigration(from = 8, to = 9),
    ],
)
abstract class MailDatabase : RoomDatabase() {
    abstract fun folders(): FolderDao
    abstract fun messages(): MessageDao
    abstract fun actions(): ActionDao
    abstract fun filing(): FilingDao
    abstract fun drafts(): DraftDao
    abstract fun attachments(): AttachmentDao

    /** Version 8 adds full-text search: index everything already cached. */
    class BuildSearchIndex : AutoMigrationSpec {
        override fun onPostMigrate(db: SupportSQLiteDatabase) {
            SearchIndex.createTriggers(db)
            SearchIndex.rebuild(db)
        }
    }

    /** Bodies cached before version 7 dropped text after Apple Mail's in-body attachments; read them again. */
    class ReloadBodies : AutoMigrationSpec {
        override fun onPostMigrate(db: SupportSQLiteDatabase) {
            db.execSQL("UPDATE messages SET bodyLoaded = 0, bodyText = NULL, bodyHtml = NULL")
        }
    }

    companion object {
        fun create(context: Context): MailDatabase =
            Room.databaseBuilder(context, MailDatabase::class.java, "mail.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_9_10, MIGRATION_10_11)
                .addCallback(searchTriggers)
                .build()

        /** Makes sure the search triggers exist, including on brand-new databases. */
        val searchTriggers = object : Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                SearchIndex.createTriggers(db)
            }
        }

        /** Bodies cached before version 2 were saved without their inline images, so fetch them again. */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE messages SET bodyLoaded = 0, bodyText = NULL, bodyHtml = NULL")
            }
        }

        /**
         * Photos sent with no text used to open as an empty message. Read those again so the photos
         * show; the text stays meanwhile, so search still finds them.
         */
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE messages SET bodyLoaded = 0 " +
                        "WHERE bodyLoaded = 1 AND hasAttachments = 1 AND (bodyHtml IS NULL OR bodyText IS NULL)",
                )
            }
        }

        /**
         * Text labelled with a character set or encoding the mail library didn't know was dropped,
         * so the message opened empty and search couldn't find it. Read those again.
         */
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE messages SET bodyLoaded = 0 WHERE bodyLoaded = 1 AND bodyText IS NULL AND bodyHtml IS NULL")
                db.execSQL("UPDATE messages SET textIndexed = 0 WHERE bodyLoaded = 0 AND textIndexed = 1 AND bodyText IS NULL")
            }
        }
    }
}
