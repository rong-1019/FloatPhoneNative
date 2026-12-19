package app.floatphone.native.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface SettingDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(setting: Setting)

    @Query("SELECT value FROM settings WHERE `key` = :key LIMIT 1")
    suspend fun get(key: String): String?

    @Query("SELECT * FROM settings ORDER BY `key` ASC")
    suspend fun all(): List<Setting>

    @Query("DELETE FROM settings WHERE `key` = :key")
    suspend fun remove(key: String)
}
