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

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import se.lublin.humla.model.Server

/**
 * Suspend DAOs; Room runs them off the main thread. Mute and ignore inserts
 * use IGNORE so a repeat is a no-op; other inserts never conflict
 * (autoincrement keys, no UNIQUE columns).
 */
@Dao
interface ServerDao {
    @Query("SELECT * FROM `server`")
    suspend fun getAll(): List<Server>

    @Insert
    suspend fun insert(server: Server): Long

    @Update
    suspend fun update(server: Server)

    @Query("DELETE FROM `server` WHERE `_id` = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface PinnedDao {
    @Query("SELECT `channel` FROM `favourites` WHERE `server` = :serverId")
    suspend fun getChannels(serverId: Long): List<String>

    @Insert
    suspend fun insert(favourite: FavouriteEntity): Long

    @Query("DELETE FROM `favourites` WHERE `server` = :serverId AND `channel` = :channel")
    suspend fun delete(serverId: Long, channel: String)

    @Query("DELETE FROM `favourites` WHERE `server` = :serverId")
    suspend fun deleteByServer(serverId: Long)
}

@Dao
interface TokenDao {
    @Query("SELECT `value` FROM `tokens` WHERE `server` = :serverId")
    suspend fun getValues(serverId: Long): List<String>

    @Insert
    suspend fun insert(token: TokenEntity): Long

    @Query("DELETE FROM `tokens` WHERE `server` = :serverId AND `value` = :value")
    suspend fun delete(serverId: Long, value: String)

    @Query("DELETE FROM `tokens` WHERE `server` = :serverId")
    suspend fun deleteByServer(serverId: Long)
}

@Dao
interface LocalMuteDao {
    @Query("SELECT `user` FROM `local_mute` WHERE `server` = :serverId")
    suspend fun getUsers(serverId: Long): List<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entry: LocalMuteEntity): Long

    @Query("DELETE FROM `local_mute` WHERE `server` = :serverId AND `user` = :userId")
    suspend fun delete(serverId: Long, userId: Int)

    @Query("DELETE FROM `local_mute` WHERE `server` = :serverId")
    suspend fun deleteByServer(serverId: Long)
}

@Dao
interface LocalIgnoreDao {
    @Query("SELECT `user` FROM `local_ignore` WHERE `server` = :serverId")
    suspend fun getUsers(serverId: Long): List<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entry: LocalIgnoreEntity): Long

    @Query("DELETE FROM `local_ignore` WHERE `server` = :serverId AND `user` = :userId")
    suspend fun delete(serverId: Long, userId: Int)

    @Query("DELETE FROM `local_ignore` WHERE `server` = :serverId")
    suspend fun deleteByServer(serverId: Long)
}

@Dao
interface LocalVolumeDao {
    @Query("SELECT * FROM `local_volume` WHERE `server` = :serverId")
    suspend fun getVolumes(serverId: Long): List<LocalVolumeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: LocalVolumeEntity)

    @Query("DELETE FROM `local_volume` WHERE `server` = :serverId AND `user` = :userId")
    suspend fun delete(serverId: Long, userId: Int)

    @Query("DELETE FROM `local_volume` WHERE `server` = :serverId")
    suspend fun deleteByServer(serverId: Long)
}

@Dao
interface CertificateDao {
    @Query("SELECT * FROM `certificates`")
    suspend fun getAll(): List<CertificateEntity>

    @Insert
    suspend fun insert(certificate: CertificateEntity): Long

    @Query("SELECT `data` FROM `certificates` WHERE `_id` = :id")
    suspend fun getData(id: Long): ByteArray?

    @Query("SELECT `password` FROM `certificates` WHERE `_id` = :id")
    suspend fun getPassword(id: Long): String?
}
