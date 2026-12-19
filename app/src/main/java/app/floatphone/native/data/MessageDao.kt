package app.floatphone.native.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

@Dao
interface MessageDao {

    @Insert
    suspend fun insert(message: Message): Long

    /** 取最近 limit 条（按 id 倒序），调用方自行反转成时间正序。 */
    @Query("SELECT * FROM messages ORDER BY id DESC LIMIT :limit")
    suspend fun latest(limit: Int): List<Message>

    @Query("SELECT * FROM messages WHERE id > :lastId ORDER BY id ASC LIMIT :limit")
    suspend fun after(lastId: Long, limit: Int): List<Message>

    @Query("SELECT * FROM messages ORDER BY id ASC")
    suspend fun all(): List<Message>

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteById(id: Long): Int

    @Query("DELETE FROM messages")
    suspend fun clear()

    @Query("SELECT COUNT(*) FROM messages")
    suspend fun count(): Int

    /** 判重：同 role + content + created_at 视为同一条消息。 */
    @Query("SELECT COUNT(*) FROM messages WHERE role = :role AND content = :content AND created_at = :createdAt")
    suspend fun countSame(role: String, content: String, createdAt: Long): Int
}
