package org.example.fireflyvpn.data.local

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.example.fireflyvpn.data.model.Node
import org.example.fireflyvpn.data.model.NodeTypeConverter
import org.example.fireflyvpn.data.model.SubscriptionGroup
import org.example.fireflyvpn.data.model.SubscriptionLink
import org.example.fireflyvpn.util.DatabasePassphraseManager
import java.io.File
import java.io.RandomAccessFile

@Database(
    entities = [Node::class, SubscriptionGroup::class, SubscriptionLink::class],
    version = 7,
    exportSchema = false
)
@TypeConverters(NodeTypeConverter::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun nodeDao(): NodeDao
    abstract fun subscriptionDao(): SubscriptionDao
    
    companion object {
        private const val TAG = "AppDatabase"
        private const val DB_NAME = "firefly_vpn.db"
        private const val RECOVERY_PREFS = "app_database_recovery"
        private const val KEY_RECOVERY_NOTICE_PENDING = "recovery_notice_pending"
        private const val KEY_RECOVERY_BACKUP_NAME = "recovery_backup_name"
        private const val KEY_RECOVERY_REASON = "recovery_reason"
        private const val KEY_RECOVERY_AT = "recovery_at"
        private val SQLITE_PLAIN_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
        @Volatile
        private var sqlCipherLibLoaded = false

        @Volatile
        private var INSTANCE: AppDatabase? = null
        
        /**
         * 打开（或复用）加密数据库。注意：首次调用会同步加载 SQLCipher 并打开
         * 数据库，调用方应避免在主线程首次调用（VpnApplication 已在 IO 线程预热）。
         *
         * 打开失败（含无迁移路径、降级、口令/文件损坏）时绝不直接删库：先把原
         * 数据库及 -wal/-shm/-journal 整体重命名隔离备份，再重建空库，并写入
         * 待提示标志（见 [consumeRecoveryNotice]），供 UI 告知用户数据已重置、
         * 旧库备份保留在何处。隔离备份失败则抛错中止，宁可打不开也不销毁数据。
         */
        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE?.let { return@synchronized it }
                val appContext = context.applicationContext
                ensureSqlCipherLoaded()
                quarantineLegacyPlaintextDatabaseIfNeeded(appContext)
                var instance = buildEncryptedDatabase(appContext)
                runCatching {
                    // Force open once to validate passphrase/file format, but do not close it here.
                    instance.openHelper.writableDatabase
                }.onFailure { error ->
                    Log.w(TAG, "Failed to open encrypted database, quarantining and recreating.", error)
                    runCatching { instance.close() }
                    quarantineDatabaseFiles(appContext, "open_failed: ${error.javaClass.simpleName}")
                    instance = buildEncryptedDatabase(appContext)
                    runCatching { instance.openHelper.writableDatabase }
                        .onFailure { rebuildError ->
                            // 重建后仍打不开：同样隔离保留现场再抛错，不删任何文件。
                            runCatching { instance.close() }
                            runCatching {
                                quarantineDatabaseFiles(
                                    appContext,
                                    "rebuild_failed: ${rebuildError.javaClass.simpleName}"
                                )
                            }.onFailure { Log.e(TAG, "Failed to quarantine rebuilt database", it) }
                        }
                        .getOrElse { throw it }
                }
                INSTANCE = instance
                instance
            }
        }

        /** 是否有尚未告知用户的数据库隔离重建事件。 */
        fun hasPendingRecoveryNotice(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(RECOVERY_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_RECOVERY_NOTICE_PENDING, false)

        /**
         * 取走并清除待提示标志。返回备份文件名（无待提示时返回 null），
         * UI 应据此提示用户：本地数据已重置，旧数据库已隔离备份未删除。
         */
        fun consumeRecoveryNotice(context: Context): String? {
            val prefs = context.applicationContext
                .getSharedPreferences(RECOVERY_PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean(KEY_RECOVERY_NOTICE_PENDING, false)) return null
            val backupName = prefs.getString(KEY_RECOVERY_BACKUP_NAME, null)
            prefs.edit().putBoolean(KEY_RECOVERY_NOTICE_PENDING, false).apply()
            // 有待提示但无文件可备份时返回空串，与“无待提示”的 null 区分。
            return backupName ?: ""
        }

        private fun buildEncryptedDatabase(context: Context): AppDatabase {
            val passphrase = DatabasePassphraseManager.getOrCreatePassphrase(context)
            val factory = SupportOpenHelperFactory(passphrase)
            return Room.databaseBuilder(
                context,
                AppDatabase::class.java,
                DB_NAME
            )
                .openHelperFactory(factory)
                .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                // 不使用 fallbackToDestructiveMigration：无迁移路径（含降级）时
                // 打开会抛错，走 getInstance 的“隔离备份后重建”流程，旧库不被销毁。
                .build()
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE nodes ADD COLUMN subscriptionGroupId TEXT")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS subscription_groups (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        autoUpdateEnabled INTEGER NOT NULL,
                        updateIntervalMinutes INTEGER NOT NULL,
                        deduplicateEnabled INTEGER NOT NULL,
                        lastUpdatedAt INTEGER NOT NULL,
                        lastError TEXT,
                        lastNodeCount INTEGER NOT NULL,
                        sortOrder INTEGER NOT NULL,
                        createdAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS subscription_links (
                        id TEXT NOT NULL PRIMARY KEY,
                        groupId TEXT NOT NULL,
                        url TEXT NOT NULL,
                        sortOrder INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_subscription_links_groupId ON subscription_links(groupId)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_subscription_links_groupId_url ON subscription_links(groupId, url)")
                db.execSQL("UPDATE nodes SET subscriptionGroupId = 'subscription_default' WHERE source = 'SUBSCRIPTION'")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE subscription_groups ADD COLUMN userAgent TEXT NOT NULL DEFAULT ''")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE nodes ADD COLUMN downloadTestStatus TEXT NOT NULL DEFAULT 'NOT_TESTED'"
                )
                db.execSQL(
                    "ALTER TABLE nodes ADD COLUMN uploadTestStatus TEXT NOT NULL DEFAULT 'NOT_TESTED'"
                )
                db.execSQL("ALTER TABLE nodes ADD COLUMN downloadTestMessage TEXT")
                db.execSQL("ALTER TABLE nodes ADD COLUMN uploadTestMessage TEXT")
                db.execSQL(
                    "UPDATE nodes SET downloadTestStatus = 'SUCCESS' WHERE downloadMbps > 0"
                )
                db.execSQL(
                    "UPDATE nodes SET uploadTestStatus = 'SUCCESS' WHERE uploadMbps > 0"
                )
            }
        }

        internal val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE subscription_groups ADD COLUMN type TEXT NOT NULL DEFAULT 'SUBSCRIPTION'")
            }
        }

        private fun ensureSqlCipherLoaded() {
            if (sqlCipherLibLoaded) return
            synchronized(this) {
                if (sqlCipherLibLoaded) return
                System.loadLibrary("sqlcipher")
                sqlCipherLibLoaded = true
            }
        }

        private fun quarantineLegacyPlaintextDatabaseIfNeeded(context: Context) {
            val dbFile = context.getDatabasePath(DB_NAME)
            if (!dbFile.exists()) return

            val header = readHeader(dbFile, SQLITE_PLAIN_HEADER.size) ?: return
            if (!header.contentEquals(SQLITE_PLAIN_HEADER)) {
                return
            }

            Log.w(TAG, "Detected legacy plaintext database. Quarantining and recreating encrypted database.")
            quarantineDatabaseFiles(context, "legacy_plaintext")
        }

        private fun readHeader(file: File, length: Int): ByteArray? {
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val buf = ByteArray(length)
                    if (raf.read(buf) == length) buf else null
                }
            }.getOrNull()
        }

        /**
         * 把数据库主文件及 sidecar 整体重命名为带时间戳的隔离备份，并记录
         * 待提示标志。任一文件移动失败都抛错中止重建，绝不退而删库。
         * 返回备份主文件名；无文件可备份时返回 null（仍记录提示标志）。
         */
        private fun quarantineDatabaseFiles(context: Context, reason: String): String? {
            val dbFile = context.getDatabasePath(DB_NAME)
            val parent = dbFile.parentFile
                ?: throw IllegalStateException("Database directory unavailable, refusing to recreate")
            val suffixes = listOf("", "-wal", "-shm", "-journal")
            val existing = suffixes.map { File(parent, DB_NAME + it) }.filter { it.exists() }
            var backupName: String? = null
            if (existing.isNotEmpty()) {
                val stamp = System.currentTimeMillis()
                var backupBase = "$DB_NAME.corrupt-$stamp"
                var attempt = 0
                while (File(parent, backupBase).exists()) {
                    attempt++
                    backupBase = "$DB_NAME.corrupt-$stamp-$attempt"
                }
                for (file in existing) {
                    val suffix = file.name.removePrefix(DB_NAME)
                    moveFileOrThrow(file, File(parent, backupBase + suffix))
                }
                backupName = backupBase
                Log.w(TAG, "Database quarantined as $backupBase (reason=$reason)")
            }
            runCatching {
                context.getSharedPreferences(RECOVERY_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_RECOVERY_NOTICE_PENDING, true)
                    .putString(KEY_RECOVERY_BACKUP_NAME, backupName)
                    .putString(KEY_RECOVERY_REASON, reason)
                    .putLong(KEY_RECOVERY_AT, System.currentTimeMillis())
                    .commit()
            }.onFailure { Log.w(TAG, "Failed to record database recovery notice", it) }
            return backupName
        }

        private fun moveFileOrThrow(source: File, target: File) {
            if (source.renameTo(target)) return
            // 跨文件系统等情况下 rename 可能失败：复制成功后才移除源文件。
            try {
                source.inputStream().use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            } catch (e: Exception) {
                runCatching { target.delete() }
                throw IllegalStateException(
                    "Failed to quarantine database file ${source.name}, refusing to delete it", e
                )
            }
            if (!source.delete()) {
                throw IllegalStateException(
                    "Quarantined copy made but original ${source.name} could not be moved aside"
                )
            }
        }
    }
}
