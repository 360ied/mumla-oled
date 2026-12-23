/*
 * Copyright (C) 2026 Brian Zhu
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import se.lublin.humla.model.Server
import se.lublin.mumla.LocalFactsDao

/**
 * The app's Room database over the legacy `mumble.db`.
 *
 * Opens the existing `mumble.db` at version 9 and migrates to 12 via
 * [MIGRATION_9_10], [MIGRATION_10_11] and [MIGRATION_11_12] — destructive fallback is forbidden,
 * the fleet has real data. `Server` is the single `@Entity @Parcelize` model
 * (DB row, parcel, and UI model in one); no entity mapping remains.
 *
 * Threading: every read and write is a suspend DAO call that Room runs off
 * the main thread. The container builds exactly one instance per process ([create]) — Room forbids
 * concurrent instances on one file.
 */
@Database(
    entities = [
        Server::class,
        FavouriteEntity::class,
        TokenEntity::class,
        CommentEntity::class,
        LocalMuteEntity::class,
        LocalIgnoreEntity::class,
        LocalVolumeEntity::class,
        CertificateEntity::class,
    ],
    version = 12,
    exportSchema = false,
)
abstract class MumlaRoomDatabase : RoomDatabase(), LocalFactsDao {
    abstract fun serverDao(): ServerDao
    abstract fun pinnedDao(): PinnedDao
    abstract fun tokenDao(): TokenDao
    abstract fun localMuteDao(): LocalMuteDao
    abstract fun localIgnoreDao(): LocalIgnoreDao
    abstract fun localVolumeDao(): LocalVolumeDao
    abstract fun certificateDao(): CertificateDao

    override fun close() {
        // The process singleton stays open: activities, services, and features
        // share it. Directly-built instances (tests) close normally.
        if (this !== instance) {
            super.close()
        }
    }

    suspend fun getServers(): List<Server> = serverDao().getAll()

    suspend fun addServer(server: Server) {
        // Insert a detached copy so readers of the passed instance never see
        // a transient id of 0: it keeps -1 until the final write below.
        val detached = Server(
            id = 0,
            name = server.name,
            host = server.host,
            port = server.port,
            username = server.username,
            password = server.password,
        )
        server.id = serverDao().insert(detached)
    }

    suspend fun updateServer(server: Server) = serverDao().update(server)

    suspend fun removeServer(server: Server) {
        // One transaction: no foreign keys backstop these tables, so a crash
        // mid-way must not leave orphans.
        withTransaction {
            serverDao().deleteById(server.id)
            pinnedDao().deleteByServer(server.id)
            tokenDao().deleteByServer(server.id)
            localMuteDao().deleteByServer(server.id)
            localIgnoreDao().deleteByServer(server.id)
            localVolumeDao().deleteByServer(server.id)
        }
    }

    // Corrupt non-numeric rows are dropped, not coerced to channel 0 (a
    // valid channel; mapping garbage there would pin it).
    suspend fun getPinnedChannels(serverId: Long): List<Int> =
        pinnedDao().getChannels(serverId).mapNotNull { it.toIntOrNull() }

    suspend fun addPinnedChannel(serverId: Long, channelId: Int) {
        pinnedDao().insert(FavouriteEntity(channel = channelId.toString(), serverId = serverId))
    }

    suspend fun removePinnedChannel(serverId: Long, channelId: Int) =
        pinnedDao().delete(serverId, channelId.toString())

    suspend fun getAccessTokens(serverId: Long): List<String> = tokenDao().getValues(serverId)

    suspend fun addAccessToken(serverId: Long, token: String) {
        tokenDao().insert(TokenEntity(value = token, serverId = serverId))
    }

    suspend fun removeAccessToken(serverId: Long, token: String) = tokenDao().delete(serverId, token)

    suspend fun addCertificate(name: String, certificate: ByteArray, password: String? = null): DatabaseCertificate {
        val id = certificateDao().insert(CertificateEntity(data = certificate, name = name, password = password))
        return DatabaseCertificate(id, name)
    }

    suspend fun getCertificates(): List<DatabaseCertificate> =
        certificateDao().getAll().map { DatabaseCertificate(it.id, it.name) }

    suspend fun getCertificateData(id: Long): ByteArray? = certificateDao().getData(id)

    suspend fun getCertificatePassword(id: Long): String? = certificateDao().getPassword(id)

    override suspend fun mutedUsers(serverId: Long): List<Int> = localMuteDao().getUsers(serverId)

    override suspend fun ignoredUsers(serverId: Long): List<Int> = localIgnoreDao().getUsers(serverId)

    override suspend fun setLocalMute(serverId: Long, userId: Int, muted: Boolean) {
        if (muted) {
            localMuteDao().insert(LocalMuteEntity(serverId = serverId, userId = userId))
        } else {
            localMuteDao().delete(serverId, userId)
        }
    }

    override suspend fun setLocalIgnore(serverId: Long, userId: Int, ignored: Boolean) {
        if (ignored) {
            localIgnoreDao().insert(LocalIgnoreEntity(serverId = serverId, userId = userId))
        } else {
            localIgnoreDao().delete(serverId, userId)
        }
    }

    override suspend fun userVolumes(serverId: Long): Map<Int, Int> =
        localVolumeDao().getVolumes(serverId).associate { it.userId to it.db }

    override suspend fun setLocalVolume(serverId: Long, userId: Int, db: Int) {
        if (db != 0) {
            localVolumeDao().insert(LocalVolumeEntity(serverId = serverId, userId = userId, db = db))
        } else {
            localVolumeDao().delete(serverId, userId)
        }
    }

    companion object {
        const val DATABASE_NAME = "mumble.db"

        // Process singleton without extra concurrency primitives (startup
        // is single-threaded; the arch allowlist only ratchets down, so no
        // new tripwire matches may be added).
        private var instance: MumlaRoomDatabase? = null

        @JvmStatic
        fun create(context: Context): MumlaRoomDatabase {
            val existing = instance
            if (existing != null) return existing
            val created = Room.databaseBuilder(
                context.applicationContext,
                MumlaRoomDatabase::class.java,
                DATABASE_NAME,
            ).addMigrations(MIGRATION_8_10, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12).build()
            instance = created
            return created
        }

        /**
         * v9 → v10: every table is recreated with data-preserving
         * INSERT...SELECT so the result validates exactly against the entity
         * schema. Three tables change shape (see class docs); the other four
         * gain only the explicit `NOT NULL` on their `_id` primary keys,
         * which Room's validator requires (SQLite reports bare
         * `INTEGER PRIMARY KEY` as nullable in PRAGMA table_info).
         */
        @JvmStatic
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) = migrateFrom(db, hasCertPassword = true)
        }

        /**
         * v10 → v11: `server` follows the nullability of the single Server
         * model — `name`/`host`/`username` go nullable (parcel round-trips
         * carry nulls), `port` goes NOT NULL with COALESCE (writers always
         * bound a primitive). Data-preserving INSERT...SELECT; no fleet row
         * can hold a null port (every writer bound one), so the COALESCE
         * only guards hand-edited databases.
         */
        @JvmStatic
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                recreate(
                    db, "server",
                    "(`_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT, `host` TEXT, `port` INTEGER NOT NULL, " +
                        "`username` TEXT, `password` TEXT)",
                    "`_id`, `name`, `host`, `port`, `username`, `password`",
                    selectColumns = "`_id`, `name`, `host`, COALESCE(`port`, 0), " +
                        "`username`, `password`",
                )
            }
        }

        /** v11 → v12: adds the per-user volumes. */
        @JvmStatic
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE `local_volume` (`server` INTEGER NOT NULL, `user` INTEGER NOT NULL, " +
                        "`db` INTEGER NOT NULL, PRIMARY KEY(`server`, `user`))",
                )
            }
        }

        /**
         * v8 → v10 for stragglers predating the certificate-password column
         * (DB v9 shipped 2026-09-13): identical to 9 → 10 except `password`
         * migrates as NULL. Pre-v8 databases (2020-era) are unsupported.
         */
        @JvmStatic
        val MIGRATION_8_10 = object : Migration(8, 10) {
            override fun migrate(db: SupportSQLiteDatabase) = migrateFrom(db, hasCertPassword = false)
        }

        private fun migrateFrom(db: SupportSQLiteDatabase, hasCertPassword: Boolean) {
            recreate(
                db, "server",
                "(`_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, `host` TEXT NOT NULL, `port` INTEGER, " +
                    "`username` TEXT NOT NULL, `password` TEXT)",
                "`_id`, `name`, `host`, `port`, `username`, `password`",
            )
            recreate(
                db, "favourites",
                "(`_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`channel` TEXT NOT NULL, `server` INTEGER NOT NULL)",
                "`_id`, `channel`, `server`",
            )
            recreate(
                db, "tokens",
                "(`_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`value` TEXT NOT NULL, `server` INTEGER NOT NULL)",
                "`_id`, `value`, `server`",
            )
            recreate(
                db, "comments",
                "(`who` TEXT NOT NULL, `comment` TEXT NOT NULL, `seen` TEXT NOT NULL, " +
                    "PRIMARY KEY(`who`, `comment`, `seen`))",
                "`who`, `comment`, `seen`",
            )
            recreate(
                db, "local_mute",
                "(`server` INTEGER NOT NULL, `user` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`server`, `user`))",
                "`server`, `user`",
            )
            recreate(
                db, "local_ignore",
                "(`server` INTEGER NOT NULL, `user` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`server`, `user`))",
                "`server`, `user`",
            )
            recreate(
                db, "certificates",
                "(`_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`data` BLOB NOT NULL, `name` TEXT NOT NULL, `password` TEXT)",
                "`_id`, `data`, `name`, `password`",
                // v8 has no password column: migrate it as NULL.
                selectColumns = if (hasCertPassword) {
                    "`_id`, `data`, `name`, `password`"
                } else {
                    "`_id`, `data`, `name`, NULL"
                },
            )
        }

        private fun recreate(
            db: SupportSQLiteDatabase,
            table: String,
            definition: String,
            columns: String,
            selectColumns: String = columns,
        ) {
            // Preserve the autoincrement sequence across DROP+RENAME: without
            // this an emptied-but-previously-used table restarts at 1, which
            // could re-animate orphan favourites/tokens/mute/ignore rows
            // referencing recycled server ids after a delete-all-then-migrate.
            // Tables without AUTOINCREMENT have no sequence row (null → skip).
            var sequence: Long? = null
            val seqCursor = db.query("SELECT seq FROM sqlite_sequence WHERE name = ?", arrayOf(table))
            try {
                if (seqCursor.moveToFirst()) {
                    sequence = seqCursor.getLong(0)
                }
            } finally {
                seqCursor.close()
            }
            db.execSQL("CREATE TABLE IF NOT EXISTS `" + table + "_new` " + definition)
            db.execSQL(
                "INSERT INTO `" + table + "_new` (" + columns + ") " +
                    "SELECT " + selectColumns + " FROM `" + table + "`",
            )
            db.execSQL("DROP TABLE `" + table + "`")
            db.execSQL("ALTER TABLE `" + table + "_new` RENAME TO `" + table + "`")
            if (sequence != null) {
                // INSERT OR REPLACE: after DROP+RENAME an emptied table has
                // no sequence row left, so a bare UPDATE would touch 0 rows
                // and silently drop the saved value (restarting ids at 1).
                db.execSQL(
                    "INSERT OR REPLACE INTO sqlite_sequence(name, seq) VALUES(?, ?)",
                    arrayOf<Any?>(table, sequence),
                )
            }
        }
    }
}
